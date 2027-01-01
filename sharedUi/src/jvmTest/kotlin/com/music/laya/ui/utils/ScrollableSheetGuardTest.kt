package com.music.laya.ui.utils

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalMaterial3Api::class)
class ScrollableSheetGuardTest {
    @Test
    fun openingUpwardGestureSuppressesCompetingSettleCancelsWithoutBlockingScrimTap() {
        val guard = ScrollableSheetGuard()

        // Without an upward gesture during opening, scrim/downward dismiss works.
        assertTrue(guard.shouldConfirmValueChange(SheetValue.Hidden, sheetVisible = false))
        assertEquals(ScrollableSheetGuard.DismissAction.ALLOW, guard.onDismissRequest(sheetVisible = false).first)

        // Rapid swipe-up while opening:
        // 1st callback: pre-fling settle cancelled by post-fling settle -> RECOVER_EXPAND.
        // 2nd callback: post-fling settle cancelled by expand() -> IGNORE_RECOVERY_CANCEL.
        val token1 = guard.beginOpeningUpwardSuppression(sheetVisible = false)!!
        assertFalse(guard.shouldConfirmValueChange(SheetValue.Hidden, sheetVisible = false))
        assertTrue(guard.shouldConfirmValueChange(SheetValue.Expanded, sheetVisible = false))
        val (firstAction, recoveryToken) = guard.onDismissRequest(sheetVisible = false)
        assertEquals(ScrollableSheetGuard.DismissAction.RECOVER_EXPAND, firstAction)
        assertTrue(recoveryToken != null)
        // Secondary cancellation fired without confirmValueChange(Hidden) is ignored.
        assertEquals(
            ScrollableSheetGuard.DismissAction.IGNORE_RECOVERY_CANCEL,
            guard.onDismissRequest(sheetVisible = false).first,
        )
        // Any further callback (or scrim tap) proceeds normally.
        assertTrue(guard.shouldConfirmValueChange(SheetValue.Hidden, sheetVisible = false))
        assertEquals(ScrollableSheetGuard.DismissAction.ALLOW, guard.onDismissRequest(sheetVisible = false).first)

        // Scrim tap immediately after RECOVER_EXPAND (before any secondary cancel) overrides pending recovery.
        guard.beginOpeningUpwardSuppression(sheetVisible = false)
        assertEquals(
            ScrollableSheetGuard.DismissAction.RECOVER_EXPAND,
            guard.onDismissRequest(sheetVisible = false).first,
        )
        assertTrue(guard.shouldConfirmValueChange(SheetValue.Hidden, sheetVisible = false))
        assertEquals(ScrollableSheetGuard.DismissAction.ALLOW, guard.onDismissRequest(sheetVisible = false).first)

        // If no spurious dismiss fired, releasing the pointer clears suppression via its token.
        val token2 = guard.beginOpeningUpwardSuppression(sheetVisible = false)!!
        assertFalse(guard.shouldConfirmValueChange(SheetValue.Hidden, sheetVisible = false))
        guard.endOpeningUpwardSuppression(token1) // stale token is a no-op
        assertFalse(guard.shouldConfirmValueChange(SheetValue.Hidden, sheetVisible = false))
        guard.endOpeningUpwardSuppression(token2)
        assertTrue(guard.shouldConfirmValueChange(SheetValue.Hidden, sheetVisible = false))

        // Intentional downward drag during opening clears suppression immediately.
        guard.beginOpeningUpwardSuppression(sheetVisible = false)
        guard.onOpeningDownwardGesture()
        assertTrue(guard.shouldConfirmValueChange(SheetValue.Hidden, sheetVisible = false))
        assertEquals(ScrollableSheetGuard.DismissAction.ALLOW, guard.onDismissRequest(sheetVisible = false).first)

        // Once expanded, suppression is cleared and normal dismiss works.
        guard.beginOpeningUpwardSuppression(sheetVisible = false)
        guard.onSheetExpanded()
        assertTrue(guard.shouldConfirmValueChange(SheetValue.Hidden, sheetVisible = true))
        assertEquals(ScrollableSheetGuard.DismissAction.ALLOW, guard.onDismissRequest(sheetVisible = true).first)
    }

    @Test
    fun nestedScrollSwallowsUpwardAndBottomBounceWhileAllowingTopDownwardDismiss() = runBlocking {
        val guard = ScrollableSheetGuard()
        var canScrollBackward = false
        var visible = true
        val connection = guard.nestedScrollConnection(
            canScrollBackward = { canScrollBackward },
            sheetVisible = { visible },
        )

        // Upward leftover scroll and fling stay inside the list.
        assertEquals(
            Offset(0f, -40f),
            connection.onPostScroll(Offset.Zero, Offset(0f, -40f), NestedScrollSource.UserInput),
        )
        assertEquals(
            Velocity(0f, -1200f),
            connection.onPostFling(Velocity.Zero, Velocity(0f, -1200f)),
        )

        // Downward bounce while scrolled down stays inside the list.
        canScrollBackward = true
        assertEquals(
            Offset(0f, 30f),
            connection.onPostScroll(Offset.Zero, Offset(0f, 30f), NestedScrollSource.UserInput),
        )
        assertEquals(
            Velocity(0f, 800f),
            connection.onPostFling(Velocity.Zero, Velocity(0f, 800f)),
        )

        // Downward pull at the top passes through so the sheet dismisses normally.
        canScrollBackward = false
        assertEquals(
            Offset.Zero,
            connection.onPostScroll(Offset.Zero, Offset(0f, 30f), NestedScrollSource.UserInput),
        )
        assertEquals(
            Velocity.Zero,
            connection.onPostFling(Velocity.Zero, Velocity(0f, 800f)),
        )
    }
}
