@file:Suppress("DEPRECATION") // BackHandler/PredictiveBackHandler: CMP 1.10's NavigationEventHandler wants a state object per call site

package com.music.laya.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.backhandler.BackEventCompat
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.backhandler.PredictiveBackHandler
import kotlinx.coroutines.flow.Flow
import kotlin.coroutines.cancellation.CancellationException

/*
 * iOS's back gesture, through Compose Multiplatform's own back input: a UIScreenEdgePanGestureRecognizer
 * on the window (UIKitNavigationEventInput), the same edge recognizer UINavigationController's
 * interactive pop uses. It is switched on only while some handler below is enabled, and it outranks
 * Compose's touches once it begins, so content under the finger neither scrolls nor taps meanwhile.
 *
 * Handlers are answered last-registered first, as Android's OnBackPressedDispatcher does, and dialogs
 * and sheets register at overlay priority ahead of all of them — so a back swipe closes what is on top.
 */

/**
 * Back on iOS for [enabled]: the left-edge swipe, completed. [onBack] may change on every
 * recomposition without re-registering — a re-registered handler would jump the queue (see above).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun IosBackHandler(enabled: Boolean, onBack: () -> Unit) {
    val current by rememberUpdatedState(onBack)
    val stable: () -> Unit = remember { { current() } }
    BackHandler(enabled = enabled, onBack = stable)
}

/**
 * The interactive form: [onProgress] follows the finger (0 at the edge, 1 at the far side), then
 * exactly one of [onCompleted] or [onCancelled] runs, as UIKit decides from the release velocity and
 * distance. Callbacks may change on every recomposition without re-registering.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun IosBackSwipe(
    enabled: Boolean,
    onProgress: suspend (Float) -> Unit,
    onCancelled: suspend () -> Unit,
    onCompleted: suspend () -> Unit,
) {
    val progress by rememberUpdatedState(onProgress)
    val cancelled by rememberUpdatedState(onCancelled)
    val completed by rememberUpdatedState(onCompleted)
    val onBack: suspend (Flow<BackEventCompat>) -> Unit = remember {
        { events ->
            var finished = false
            try {
                events.collect { progress(it.progress.coerceIn(0f, 1f)) }
                finished = true
            } catch (_: CancellationException) {
                // The gesture was abandoned: the event stream ends with a CancellationException while
                // this coroutine itself is still live, so the page can be put back below.
            }
            if (finished) completed() else cancelled()
        }
    }
    PredictiveBackHandler(enabled = enabled, onBack = onBack)
}
