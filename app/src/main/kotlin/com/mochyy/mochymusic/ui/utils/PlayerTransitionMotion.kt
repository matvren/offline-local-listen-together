// PlayerTransitionMotion.kt

package com.mochyy.mochymusic.ui.utils

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation.NavBackStackEntry
import com.mochyy.mochymusic.constants.ArtistAlbumAnimation
import com.mochyy.mochymusic.constants.PlayerCloseAnimation

// the player's open and close slide and the artist and album page transitions, both picked in customisation
object PlayerTransitionMotion {
    var closeStyle by mutableStateOf(PlayerCloseAnimation.SOFT)
    var pageStyle by mutableStateOf(ArtistAlbumAnimation.SLIDE)

    // the spring the open player uses to slide to the mini player and back
    fun closeSpec(): AnimationSpec<Dp> = when (closeStyle) {
        PlayerCloseAnimation.SOFT -> spring(dampingRatio = 0.98f, stiffness = 240f, visibilityThreshold = 0.05.dp)
        PlayerCloseAnimation.QUICK -> spring(dampingRatio = 1f, stiffness = 520f, visibilityThreshold = 0.05.dp)
        PlayerCloseAnimation.BOUNCY -> spring(dampingRatio = 0.72f, stiffness = 260f, visibilityThreshold = 0.05.dp)
        PlayerCloseAnimation.INSTANT -> tween(durationMillis = 0)
    }

    private const val PageMillis = 300

    fun pageEnter(scope: AnimatedContentTransitionScope<NavBackStackEntry>): EnterTransition = when (pageStyle) {
        ArtistAlbumAnimation.SLIDE -> with(scope) { slideInHorizontally(tween(PageMillis)) { it / 4 } } + fadeIn(tween(PageMillis))
        ArtistAlbumAnimation.FADE -> fadeIn(tween(PageMillis))
        ArtistAlbumAnimation.ZOOM -> scaleIn(tween(PageMillis), initialScale = 0.92f) + fadeIn(tween(PageMillis))
        ArtistAlbumAnimation.NONE -> EnterTransition.None
    }

    fun pageExit(scope: AnimatedContentTransitionScope<NavBackStackEntry>): ExitTransition = when (pageStyle) {
        ArtistAlbumAnimation.SLIDE -> with(scope) { slideOutHorizontally(tween(PageMillis)) { -it / 4 } } + fadeOut(tween(PageMillis / 2))
        ArtistAlbumAnimation.FADE -> fadeOut(tween(PageMillis))
        ArtistAlbumAnimation.ZOOM -> scaleOut(tween(PageMillis), targetScale = 0.96f) + fadeOut(tween(PageMillis))
        ArtistAlbumAnimation.NONE -> ExitTransition.None
    }

    fun pagePopEnter(scope: AnimatedContentTransitionScope<NavBackStackEntry>): EnterTransition = when (pageStyle) {
        ArtistAlbumAnimation.SLIDE -> with(scope) { slideInHorizontally(tween(PageMillis)) { -it / 4 } } + fadeIn(tween(PageMillis))
        ArtistAlbumAnimation.FADE -> fadeIn(tween(PageMillis))
        ArtistAlbumAnimation.ZOOM -> scaleIn(tween(PageMillis), initialScale = 0.96f) + fadeIn(tween(PageMillis))
        ArtistAlbumAnimation.NONE -> EnterTransition.None
    }

    fun pagePopExit(scope: AnimatedContentTransitionScope<NavBackStackEntry>): ExitTransition = when (pageStyle) {
        ArtistAlbumAnimation.SLIDE -> with(scope) { slideOutHorizontally(tween(PageMillis)) { it / 4 } } + fadeOut(tween(PageMillis / 2))
        ArtistAlbumAnimation.FADE -> fadeOut(tween(PageMillis))
        ArtistAlbumAnimation.ZOOM -> scaleOut(tween(PageMillis), targetScale = 0.92f) + fadeOut(tween(PageMillis))
        ArtistAlbumAnimation.NONE -> ExitTransition.None
    }
}
