package com.music.laya.ui.utils

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.unit.Velocity

/**
 * Stops a resting [androidx.compose.material3.ModalBottomSheet] from stealing a
 * touch that belongs to the content inside it. Goes on the root of the sheet's
 * content.
 *
 * Material3 1.3.1's sheet starts its own drag on touch-down, skipping the touch
 * slop and taking the event in the Initial pass before any content sees it,
 * whenever it thinks it is animating. And it is "animating" for 300 ms after
 * every scroll that ends inside it: its nested-scroll connection calls settle()
 * on every post-fling, even one with zero velocity left, and settle runs the
 * sheet's fixed 300 ms tween from the anchor it is already on to that same
 * anchor. So a finger that lands within 300 ms of the last scroll ending drags
 * the sheet. The sheet carries the content along with it, so the list under the
 * finger sees no movement and never takes the gesture back. The player collapsing
 * mid-way through scrolling the lyrics or queue was exactly that.
 *
 * The fix: if the sheet grabbed the down while it was fully open (so there was
 * no real motion to catch), consume the first move in the Main pass. The sheet's
 * drag runs after its content in that pass, sees the move consumed, and cancels,
 * and the content's own drag carries on from its touch slop as usual. A sheet
 * that is really moving (opening, or springing back from a partial drag) is left
 * alone, so a finger can still catch it.
 */
@OptIn(ExperimentalMaterial3Api::class)
fun Modifier.guardSheetFromContentTouches(sheetState: SheetState, partialHeight: Boolean = false): Modifier =
    pointerInput(sheetState, partialHeight) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            // Unconsumed means the sheet was not animating, so it waits for its
            // slop like any other ancestor and the content wins as normal.
            if (!down.isConsumed) return@awaitEachGesture
            val offset = runCatching { sheetState.requireOffset() }.getOrNull()
                ?: return@awaitEachGesture
            // "Fully open" is offset 0 only for a sheet as tall as the window. A
            // shorter one ([partialHeight], such as a song menu) rests lower down,
            // so there it is the anchor the sheet is settled on and heading for.
            // Without this the guard never fired on the menu, and every flick
            // within 300 ms of the last one bounced the whole sheet.
            val resting = if (partialHeight) {
                sheetState.currentValue == SheetValue.Expanded && sheetState.targetValue == SheetValue.Expanded
            } else {
                offset <= 1f
            }
            if (!resting) return@awaitEachGesture
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) break
                if (change.positionChange() != Offset.Zero) {
                    change.consume()
                    break
                }
            }
        }
    }

/**
 * Keeps every drag that starts inside an overlay — a drawer or dialog drawn
 * over the player — from reaching the sheet the player lives in. Goes on the
 * overlay's full-screen root.
 *
 * Two routes leak otherwise. A scrollable inside the overlay hands whatever it
 * can't use (a pull down while already at the top) up the nested-scroll chain,
 * where the sheet's own connection takes it and moves the player. And a drag
 * that nothing inside claims — on the scrim, or a row with no scroll of its
 * own — reaches the sheet's draggable as an unconsumed drag. The connection
 * swallows the first; consuming every move past touch slop stops the second,
 * while taps, which never cross the slop, still reach the scrim's dismiss.
 */
fun Modifier.containSheetGestures(): Modifier =
    nestedScroll(SwallowNestedScroll).pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val start = awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                ?: return@awaitEachGesture
            drag(start.id) { it.consume() }
        }
    }

private object SwallowNestedScroll : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) = available
    override suspend fun onPostFling(consumed: Velocity, available: Velocity) = available
}

/**
 * Coordinates nested scrolling and opening-animation dismiss suppression for a
 * scrollable Material3 1.3.1 / CMP 1.7.3 [androidx.compose.material3.ModalBottomSheet].
 *
 * While a sheet is still animating from Hidden to Expanded (~300 ms), `isVisible`
 * stays false and `offset > minAnchor`. An upward fling inside the list trips
 * Material3's `onPreFling` (`settleToDismiss(velocity)`), immediately followed by
 * `onPostFling` (`settleToDismiss(0f)`), which cancels the first settle coroutine
 * whose `invokeOnCompletion` calls `onDismissRequest()` because `!isVisible`.
 * After opening, upward leftover scroll and bottom bounce (`canScrollBackward`)
 * are also kept inside the list while a downward pull at the top still dismisses.
 */
@OptIn(ExperimentalMaterial3Api::class)
class ScrollableSheetGuard {
    enum class DismissAction { ALLOW, RECOVER_EXPAND, IGNORE_RECOVERY_CANCEL }

    var suppressOpeningDismiss: Boolean = false
        private set

    private var pendingRecoveryDismiss: Boolean = false
    private var suppressionToken: Long = 0L

    fun beginOpeningUpwardSuppression(sheetVisible: Boolean, renew: Boolean = true): Long? {
        if (sheetVisible) return null
        if (!suppressOpeningDismiss || renew) {
            suppressOpeningDismiss = true
            suppressionToken += 1L
        }
        return suppressionToken
    }

    fun endOpeningUpwardSuppression(token: Long) {
        if (suppressionToken == token) {
            suppressOpeningDismiss = false
            pendingRecoveryDismiss = false
        }
    }

    fun onOpeningDownwardGesture() {
        suppressionToken += 1L
        suppressOpeningDismiss = false
        pendingRecoveryDismiss = false
    }

    fun onSheetExpanded() {
        suppressionToken += 1L
        suppressOpeningDismiss = false
        pendingRecoveryDismiss = false
    }

    fun shouldConfirmValueChange(target: SheetValue, sheetVisible: Boolean): Boolean {
        if (target == SheetValue.Hidden && !sheetVisible && suppressOpeningDismiss) {
            return false
        }
        if (target == SheetValue.Hidden) {
            suppressionToken += 1L
            suppressOpeningDismiss = false
            pendingRecoveryDismiss = false
        }
        return true
    }

    /**
     * Handles `ModalBottomSheet.onDismissRequest` during opening.
     *
     * First spurious callback (Material3 cancelling `onPreFling`'s settle in
     * `onPostFling`): returns [DismissAction.RECOVER_EXPAND], immediately clearing
     * [suppressOpeningDismiss] so a later scrim tap's `confirmValueChange(Hidden)`
     * succeeds, while arming a one-shot [pendingRecoveryDismiss] for the secondary
     * cancellation that `expand()` itself can cause on the still-running
     * `onPostFling` settle coroutine.
     */
    fun onDismissRequest(sheetVisible: Boolean): Pair<DismissAction, Long?> {
        if (sheetVisible) return DismissAction.ALLOW to null
        if (suppressOpeningDismiss) {
            suppressOpeningDismiss = false
            pendingRecoveryDismiss = true
            suppressionToken += 1L
            return DismissAction.RECOVER_EXPAND to suppressionToken
        }
        if (pendingRecoveryDismiss) {
            pendingRecoveryDismiss = false
            return DismissAction.IGNORE_RECOVERY_CANCEL to null
        }
        return DismissAction.ALLOW to null
    }

    fun nestedScrollConnection(
        canScrollBackward: () -> Boolean,
        sheetVisible: () -> Boolean,
        onScheduleSuppressionClear: (Long) -> Unit = {},
    ): NestedScrollConnection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (available.y < 0f && !suppressOpeningDismiss) {
                beginOpeningUpwardSuppression(sheetVisible(), renew = false)
            }
            return Offset.Zero
        }

        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
            if (available.y < 0f || (available.y > 0f && canScrollBackward())) available else Offset.Zero

        override suspend fun onPreFling(available: Velocity): Velocity {
            if (available.y < 0f && !suppressOpeningDismiss) {
                beginOpeningUpwardSuppression(sheetVisible(), renew = false)
            }
            return Velocity.Zero
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            if (!sheetVisible() && (consumed.y < 0f || available.y < 0f)) {
                beginOpeningUpwardSuppression(sheetVisible = false, renew = false)
                    ?.let(onScheduleSuppressionClear)
            }
            return if (available.y < 0f || (available.y > 0f && canScrollBackward())) available else Velocity.Zero
        }
    }
}

/**
 * Passively tracks raw pointer direction during a sheet's opening animation.
 *
 * Material3's parent [NestedScrollConnection] runs `onPreScroll`/`onPreFling`
 * before any child connection and consumes upward movement while `offset > minAnchor`,
 * so a child [NestedScrollConnection] alone may receive `Zero`. Observing the
 * Initial pass without consuming events still sees the user's swipe direction,
 * and releasing the pointer schedules clearing suppression after the immediate
 * settle dispatch so a subsequent scrim tap is never ignored.
 */
@OptIn(ExperimentalMaterial3Api::class)
fun Modifier.observeOpeningUpwardGesture(
    guard: ScrollableSheetGuard,
    sheetVisible: () -> Boolean,
    onScheduleSuppressionClear: (Long) -> Unit,
): Modifier = pointerInput(guard) {
    val upwardThreshold = viewConfiguration.touchSlop * 0.5f
    val downwardThreshold = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (sheetVisible()) return@awaitEachGesture
        var cumulativeY = 0f
        var activeToken: Long? = null
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) break
                if (sheetVisible()) break
                cumulativeY += change.positionChange().y
                if (cumulativeY <= -upwardThreshold) {
                    if (activeToken == null) {
                        activeToken = guard.beginOpeningUpwardSuppression(sheetVisible = false)
                    }
                } else if (cumulativeY >= downwardThreshold) {
                    activeToken = null
                    guard.onOpeningDownwardGesture()
                }
            }
        } finally {
            activeToken?.let(onScheduleSuppressionClear)
        }
    }
}
