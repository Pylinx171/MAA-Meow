package com.aliothmoon.maameow.extension

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.hypot

/**
 * 全屏预览双指捏合（Pinch-In）退出手势识别器。
 *
 * 模仿苹果缩放回小屏手势：双指（如拇指与食指）接触屏幕后向内收缩，
 * 当两指间距相对初始间距缩小至阈值以内且绝对收缩距离达标时触发退出。
 *
 * 仅在屏幕恰好 2 指按下时追踪，避开单指游戏操作与三指系统手势；
 * 触发后进入 suppressed 状态，防止后续抬起或移动事件误透传给虚拟屏。
 */
internal class FullscreenPinchExitTracker(
    private val minStartSpanPx: Float,
    private val minShrinkDistancePx: Float,
    private val triggerScale: Float = DEFAULT_TRIGGER_SCALE,
) {
    sealed interface UpdateResult {
        data object PassThrough : UpdateResult

        data class Triggered(
            val initialSpanPx: Float,
            val currentSpanPx: Float,
            val scale: Float,
        ) : UpdateResult

        data object Suppressed : UpdateResult
    }

    private var trackedFirstId: Long = NO_POINTER
    private var trackedSecondId: Long = NO_POINTER
    private var initialSpanPx: Float = 0f
    private var eligible: Boolean = false
    private var suppressed: Boolean = false

    fun onPointerChanges(changes: List<PointerInputChange>): UpdateResult {
        var firstId = NO_POINTER
        var firstPos = Offset.Zero
        var secondId = NO_POINTER
        var secondPos = Offset.Zero
        var pressedCount = 0

        for (i in changes.indices) {
            val change = changes[i]
            if (!change.pressed) continue
            pressedCount++
            when (pressedCount) {
                1 -> {
                    firstId = change.id.value
                    firstPos = change.position
                }

                2 -> {
                    secondId = change.id.value
                    secondPos = change.position
                }
            }
        }

        if (suppressed) {
            if (pressedCount == 0) {
                reset()
            }
            return UpdateResult.Suppressed
        }

        if (pressedCount != 2) {
            clearPair()
            return UpdateResult.PassThrough
        }

        val currentSpan = distancePx(firstPos, secondPos)
        val samePair = (firstId == trackedFirstId && secondId == trackedSecondId) ||
            (firstId == trackedSecondId && secondId == trackedFirstId)

        if (!samePair) {
            trackedFirstId = firstId
            trackedSecondId = secondId
            initialSpanPx = currentSpan
            eligible = currentSpan >= minStartSpanPx
            return UpdateResult.PassThrough
        }

        if (!eligible || initialSpanPx <= 0f) {
            return UpdateResult.PassThrough
        }

        val shrinkDistance = initialSpanPx - currentSpan
        val scale = currentSpan / initialSpanPx
        if (scale <= triggerScale && shrinkDistance >= minShrinkDistancePx) {
            val baseline = initialSpanPx
            suppressed = true
            clearPair()
            return UpdateResult.Triggered(
                initialSpanPx = baseline,
                currentSpanPx = currentSpan,
                scale = scale,
            )
        }

        return UpdateResult.PassThrough
    }

    private fun clearPair() {
        trackedFirstId = NO_POINTER
        trackedSecondId = NO_POINTER
        initialSpanPx = 0f
        eligible = false
    }

    private fun reset() {
        clearPair()
        suppressed = false
    }

    companion object {
        private const val NO_POINTER = -1L

        val MIN_START_SPAN_DP = 64.dp
        val MIN_SHRINK_DISTANCE_DP = 40.dp
        const val DEFAULT_TRIGGER_SCALE = 0.75f

        fun create(density: Density): FullscreenPinchExitTracker = with(density) {
            FullscreenPinchExitTracker(
                minStartSpanPx = MIN_START_SPAN_DP.toPx(),
                minShrinkDistancePx = MIN_SHRINK_DISTANCE_DP.toPx(),
            )
        }

        private fun distancePx(a: Offset, b: Offset): Float =
            hypot(a.x - b.x, a.y - b.y)
    }
}
