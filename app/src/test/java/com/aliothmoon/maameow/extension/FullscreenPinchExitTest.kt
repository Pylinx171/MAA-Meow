package com.aliothmoon.maameow.extension

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 只验证区域和收缩状态机；事件透传与全屏退出另在 K60 验证。 */
class FullscreenPinchExitTest {
    private fun pair(firstX: Float, secondX: Float) = listOf(firstX, secondX).mapIndexed { i, x ->
        PointerInputChange(id = PointerId(i.toLong()), uptimeMillis = 0L, position = Offset(x, 0f),
            pressed = true, previousUptimeMillis = 0L, previousPosition = Offset(x, 0f), previousPressed = true,
            isInitiallyConsumed = false)
    }

    @Test fun centralPinchTriggers() {
        val tracker = FullscreenPinchExitTracker(64f, 40f)
        tracker.onPointerChanges(pair(200f, 800f), 1000f)
        assertTrue(tracker.onPointerChanges(pair(350f, 650f), 1000f) is
            FullscreenPinchExitTracker.UpdateResult.Triggered)
    }

    @Test fun leftEdgePassesThrough() {
        val tracker = FullscreenPinchExitTracker(64f, 40f)
        tracker.onPointerChanges(pair(100f, 700f), 1000f)
        assertEquals(FullscreenPinchExitTracker.UpdateResult.PassThrough,
            tracker.onPointerChanges(pair(100f, 400f), 1000f))
        // 边缘起手即使随后进入中央，也不能获得退出资格。
        assertEquals(FullscreenPinchExitTracker.UpdateResult.PassThrough,
            tracker.onPointerChanges(pair(250f, 400f), 1000f))
    }

    @Test fun rightEdgePassesThrough() {
        val tracker = FullscreenPinchExitTracker(64f, 40f)
        tracker.onPointerChanges(pair(300f, 900f), 1000f)
        assertEquals(FullscreenPinchExitTracker.UpdateResult.PassThrough,
            tracker.onPointerChanges(pair(600f, 900f), 1000f))
        tracker.onPointerChanges(emptyList(), 1000f)
        tracker.onPointerChanges(pair(400f, 800f), 1000f)
        // 中央起手后任一指移入边缘，达到收缩阈值也必须透传。
        assertEquals(FullscreenPinchExitTracker.UpdateResult.PassThrough,
            tracker.onPointerChanges(pair(700f, 900f), 1000f))
    }
}
