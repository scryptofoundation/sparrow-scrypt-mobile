package com.sparrowwallet.mobile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Keeps the window out of screenshots, screen recordings, screen sharing and the recent-apps picture while seed words
 * or a wallet password are on screen, and only then: balances, addresses and QR codes stay capturable.
 * Whatever shows or takes one calls [SecretOnScreen]; the window is secure while at least one of them is shown.
 */
internal class ScreenGuard(private val setSecure: (Boolean) -> Unit) {
    private var shown = 0

    fun enter() {
        if(shown++ == 0) setSecure(true)
    }

    fun leave() {
        if(shown > 0 && --shown == 0) setSecure(false)
    }
}

/** The activity's guard; null in previews and tests, where there is no window to secure. */
internal val LocalScreenGuard = staticCompositionLocalOf<ScreenGuard?> { null }

/** Marks seed words or a wallet password as on screen for as long as the caller is composed. */
@Composable
internal fun SecretOnScreen() {
    val guard = LocalScreenGuard.current ?: return
    DisposableEffect(guard) {
        guard.enter()
        onDispose { guard.leave() }
    }
}
