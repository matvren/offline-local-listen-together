// finding a room on the same wi-fi by its code or by listing nearby rooms: the host announces it over nsd and answers udp beacons, and a guest checks the hotspot gateway too

package com.mochyy.mochymusic.together.local

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.mochyy.mochymusic.utils.LanHttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/** A local room seen from another phone on the same Wi-Fi or hotspot. */
data class NearbyRoom(
    val code: String,
    val host: String,
    val port: Int,
    val hostName: String = "",
    val songs: Int = 0,
    val listening: Int = 0,
    val size: Int = 2,
    val roomBased: Boolean = false,
)

class LocalDiscovery(context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val appContext = context.applicationContext

    /** Announces the room and answers the hotspot beacon; call the returned function to stop both. */
    fun advertise(code: String, port: Int, info: () -> RoomAdvert): () -> Unit {
        val beacon = LocalBeacon.Host(code, port, info).also { it.start() }
        val service = NsdServiceInfo().apply {
            serviceName = "$NamePrefix$code"
            serviceType = ServiceType
            setPort(port)
            setAttribute("code", code)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        runCatching { nsd?.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener) }
        return {
            beacon.stop()
            runCatching { nsd?.unregisterService(listener) }
        }
    }

    /** The host phone's address and port for [code], or null when no phone on this wi-fi has it within a few seconds. */
    suspend fun find(code: String, timeoutMs: Long = 6_000): Pair<String, Int>? {
        return withTimeoutOrNull(timeoutMs) {
            val answer = CompletableDeferred<Pair<String, Int>>()
            val beacon = launch(Dispatchers.IO) {
                LocalBeacon.find(appContext, code)?.let { answer.complete(it) }
            }
            val nsdFind = launch {
                findByNsd(code)?.let { answer.complete(it) }
            }
            try {
                answer.await()
            } finally {
                beacon.cancel()
                nsdFind.cancel()
            }
        }
    }

    /**
     * Every room on this Wi-Fi or hotspot. Uses three paths at once so a hotspot still works when one is blocked:
     * UDP broadcast, NSD/mDNS, and the hotspot gateway phone's own HTTP room list.
     */
    suspend fun nearby(timeoutMs: Long = 3_200L): List<NearbyRoom> = coroutineScope {
        val found = ConcurrentHashMap<String, NearbyRoom>()
        fun merge(rooms: List<NearbyRoom>) {
            for (room in rooms) {
                found.merge(room.code, room) { old, new ->
                    if (new.hostName.isNotBlank() || old.hostName.isBlank()) new else old
                }
            }
        }
        val beacon = async(Dispatchers.IO) { runCatching { LocalBeacon.discover(appContext, timeoutMs) }.getOrDefault(emptyList()) }
        val nsdRooms = async { runCatching { browseByNsd(timeoutMs) }.getOrDefault(emptyList()) }
        val gateway = async(Dispatchers.IO) { runCatching { probeGateways() }.getOrDefault(emptyList()) }
        merge(gateway.await())
        merge(beacon.await())
        val fromNsd = nsdRooms.await()
        if (fromNsd.isNotEmpty()) {
            val enriched = withContext(Dispatchers.IO) { fromNsd.map { enrich(it) } }
            merge(enriched)
        }
        found.values.sortedWith(compareBy({ it.hostName.lowercase() }, { it.code }))
    }

    // asks each gateway phone on the Wi-Fi subnet for its room list, covering a hotspot with no working broadcast
    private fun probeGateways(): List<NearbyRoom> {
        val out = mutableListOf<NearbyRoom>()
        for (host in RoomSongs.gateways(appContext)) {
            val body = runCatching {
                LanHttpClient.execute(
                    "GET",
                    "http://$host:${RoomSongs.Port}/l2g/rooms",
                    connectTimeoutMs = 700,
                    readTimeoutMs = 1_200,
                ).use { if (it.isSuccessful) it.body.string(64 * 1024) else null }
            }.getOrNull() ?: continue
            val array = runCatching { JSONObject(body).optJSONArray("rooms") }.getOrNull() ?: continue
            for (i in 0 until array.length()) {
                val room = parseRoom(array.optJSONObject(i), host, RoomSongs.Port) ?: continue
                out += room
            }
        }
        return out
    }

    private fun enrich(room: NearbyRoom): NearbyRoom {
        val body = runCatching {
            LanHttpClient.execute(
                "GET",
                "http://${bracket(room.host)}:${room.port}/l2g/rooms/${room.code}",
                connectTimeoutMs = 700,
                readTimeoutMs = 1_200,
            ).use { if (it.isSuccessful) it.body.string(64 * 1024) else null }
        }.getOrNull() ?: return room
        return parseRoom(runCatching { JSONObject(body) }.getOrNull(), room.host, room.port) ?: room
    }

    private fun parseRoom(obj: JSONObject?, host: String, port: Int): NearbyRoom? {
        if (obj == null) return null
        val code = obj.optString("code").takeIf { it.length == 6 && it.all(Char::isDigit) } ?: return null
        return NearbyRoom(
            code = code,
            host = host,
            port = port,
            hostName = obj.optString("hostName").take(64),
            songs = obj.optInt("songs", 0).coerceAtLeast(0),
            listening = obj.optInt("listening", 0).coerceAtLeast(0),
            size = obj.optInt("size", 2).coerceIn(2, 6),
            roomBased = obj.optBoolean("roomBased", false),
        )
    }

    private fun bracket(host: String): String = if (':' in host) "[$host]" else host

    private fun codeOf(info: NsdServiceInfo): String? {
        val attr = runCatching { info.getAttribute("code") }.getOrNull()?.toString(Charsets.UTF_8)?.trim()
        if (attr != null && CodePattern.matches(attr)) return attr
        val fromName = info.serviceName?.removePrefix(NamePrefix)?.trimEnd('.').orEmpty()
        return fromName.takeIf { CodePattern.matches(it) }
    }

    private suspend fun browseByNsd(timeoutMs: Long): List<NearbyRoom> {
        val manager = nsd ?: return emptyList()
        val results = ConcurrentHashMap<String, NearbyRoom>()
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                var running = true
                lateinit var discovery: NsdManager.DiscoveryListener
                fun stop() {
                    if (!running) return
                    running = false
                    runCatching { manager.stopServiceDiscovery(discovery) }
                    if (continuation.isActive) continuation.resume(Unit)
                }
                discovery = object : NsdManager.DiscoveryListener {
                    override fun onDiscoveryStarted(serviceType: String) = Unit
                    override fun onDiscoveryStopped(serviceType: String) = Unit
                    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = stop()
                    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                    override fun onServiceLost(info: NsdServiceInfo) = Unit
                    override fun onServiceFound(info: NsdServiceInfo) {
                        val code = codeOf(info) ?: return
                        manager.resolveService(info, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                val host = resolved.host?.hostAddress ?: return
                                results[code] = NearbyRoom(code = code, host = host, port = resolved.port)
                            }
                        })
                    }
                }
                runCatching { manager.discoverServices(ServiceType, NsdManager.PROTOCOL_DNS_SD, discovery) }
                    .onFailure { stop() }
                continuation.invokeOnCancellation { stop() }
            }
        }
        return results.values.toList()
    }

    private suspend fun findByNsd(code: String): Pair<String, Int>? {
        val manager = nsd ?: return null
        return suspendCancellableCoroutine { continuation ->
            var resolving = false
            lateinit var discovery: NsdManager.DiscoveryListener
            discovery = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) = Unit
                override fun onDiscoveryStopped(serviceType: String) = Unit
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    if (continuation.isActive) continuation.resume(null)
                }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onServiceLost(info: NsdServiceInfo) = Unit
                override fun onServiceFound(info: NsdServiceInfo) {
                    if (resolving || info.serviceName != "$NamePrefix$code") return
                    resolving = true
                    manager.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                            resolving = false
                        }

                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val host = info.host?.hostAddress ?: return
                            runCatching { manager.stopServiceDiscovery(discovery) }
                            if (continuation.isActive) continuation.resume(host to info.port)
                        }
                    })
                }
            }
            runCatching { manager.discoverServices(ServiceType, NsdManager.PROTOCOL_DNS_SD, discovery) }
            continuation.invokeOnCancellation { runCatching { manager.stopServiceDiscovery(discovery) } }
        }
    }

    private companion object {
        const val ServiceType = "_mochyl2g._tcp"
        const val NamePrefix = "Mochy room "
        val CodePattern = Regex("^\\d{6}$")
    }
}
