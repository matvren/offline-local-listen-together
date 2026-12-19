// offline mode state shared across playback, lyrics, and any installed catalog backend

package com.mochyy.mochymusic.utils

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.mochyy.mochymusic.backend.CatalogBackend
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object OfflineMode {
    private val effective = MutableStateFlow(false)

    /** the current state, including when the phone has no working internet */
    val isOnFlow: StateFlow<Boolean> = effective.asStateFlow()

    @Volatile
    private var manual: Boolean = false

    @Volatile
    private var networkUp: Boolean = true

    val isOn: Boolean
        get() = effective.value

    /** the offline mode switch in settings */
    fun set(on: Boolean) {
        manual = on
        apply()
    }

    /** true while the phone has a working internet connection */
    fun setNetworkAvailable(up: Boolean) {
        networkUp = up
        apply()
    }

    private fun apply() {
        val on = manual || !networkUp
        if (effective.value != on) {
            effective.value = on
            CatalogBackend.offline = on
        }
    }

    // watches the phone's connection so the app turns offline mode on by itself when there is no internet
    fun watchNetwork(context: Context) {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return

        fun connected(): Boolean = runCatching {
            val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.getOrDefault(false)

        setNetworkAvailable(connected())

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                setNetworkAvailable(connected())
            }

            override fun onLost(network: Network) {
                setNetworkAvailable(connected())
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                setNetworkAvailable(
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                )
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .build()
        runCatching { manager.registerNetworkCallback(request, callback) }
    }
}
