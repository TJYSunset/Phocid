package org.sunsetware.phocid.utils

import androidx.compose.runtime.withFrameMillis
import kotlin.time.Duration
import kotlinx.coroutines.delay

/**
 * Suspends for at least [minInterval], then until the next frame.
 *
 * Use this instead of a bare [delay] in UI polling loops (e.g. `while (isActive) { ...; delay() }`
 * inside a `LaunchedEffect`). Compose's frame clock is paused while the hosting activity is
 * stopped, so a loop built on this stops waking the CPU when the app goes to background, whereas a
 * plain [delay] keeps running until the activity is destroyed.
 *
 * Must be called from a coroutine whose context contains a
 * [androidx.compose.runtime.MonotonicFrameClock], which is the case for `LaunchedEffect` and
 * `rememberCoroutineScope`.
 */
suspend fun awaitNextFrame(minInterval: Duration = Duration.ZERO) {
    if (minInterval.isPositive()) delay(minInterval)
    withFrameMillis {}
}
