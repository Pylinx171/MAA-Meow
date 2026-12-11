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
 * 安全区不变量：有效宽度下，两指起手与触发时均须位于水平中央 60%
 * （含 [0.2w, 0.8w] 边界）；左右各 20% 透传，边缘起手移入中央也不获退出资格。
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

    /** 左右边缘保留给普通操作；省略宽度时兼容原来的全区域识别。 */
    fun onPointerChanges(changes: List<PointerInputChange>, containerWidthPx: Float = 0f): UpdateResult {
        val pressed = changes.filter { it.pressed }
        if (suppressed) {
            if (pressed.isEmpty()) reset()
            return UpdateResult.Suppressed
        }
        if (pressed.size != 2) {
            clearPair()
            return UpdateResult.PassThrough
        }
        val firstId = pressed[0].id.value
        val firstPos = pressed[0].position
        val secondId = pressed[1].id.value
        val secondPos = pressed[1].position
        val currentSpan = distancePx(firstPos, secondPos)
        val samePair = (firstId == trackedFirstId && secondId == trackedSecondId) ||
            (firstId == trackedSecondId && secondId == trackedFirstId)

        if (!samePair) {
            trackedFirstId = firstId
            trackedSecondId = secondId
            initialSpanPx = currentSpan
            eligible = currentSpan >= minStartSpanPx &&
                isInActiveZone(firstPos, containerWidthPx) && isInActiveZone(secondPos, containerWidthPx)
            return UpdateResult.PassThrough
        }

        // 同一组手指移入边缘时立即透传，保留普通双指操作。
        if (!isInActiveZone(firstPos, containerWidthPx) || !isInActiveZone(secondPos, containerWidthPx)) {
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

    /** 区域边界包含在内，未指定有效宽度时不限制。 */
    private fun isInActiveZone(pos: Offset, containerWidthPx: Float): Boolean =
        containerWidthPx <= 0f || pos.x in (containerWidthPx * EDGE_EXCLUSION_RATIO)..
            (containerWidthPx * (1f - EDGE_EXCLUSION_RATIO))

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
        const val EDGE_EXCLUSION_RATIO = 0.20f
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
