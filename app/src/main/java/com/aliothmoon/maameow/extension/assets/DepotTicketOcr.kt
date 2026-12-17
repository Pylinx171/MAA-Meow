package com.aliothmoon.maameow.extension.assets

import android.graphics.BitmapFactory
import kotlin.math.abs

/** 仅在仓库全部页与两类票券数量均可信时返回；缺席票券为零。 */
data class DepotTicketResult(val singleTicket: Int, val tenTicket: Int)

/** 首屏八列三行逐格比对普通票券，拒绝页面不明、图标含糊或数量残缺的帧。 */
object DepotTicketOcr {
    fun recognize(jpegBytes: ByteArray): DepotTicketResult? = try {
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)?.let { bitmap ->
            try {
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                recognizeFromArgb(pixels, bitmap.width, bitmap.height)
            } finally { bitmap.recycle() }
        }
    } catch (_: Exception) { null }

    fun recognizeFromArgb(pixels: IntArray, width: Int, height: Int): DepotTicketResult? {
        val p = normalizeFrame(pixels, width, height) ?: return null
        if (!isDepotAll(p)) return null
        val counts = intArrayOf(0, 0)
        val seen = BooleanArray(2)
        for (row in 0..2) for (col in 0..7) {
            val cx = 126 + col * 156
            val cy = 190 + row * 190
            val scores = iconTemplates.map { iconDistance(p, cx, cy, it) }
            val best = if (scores[0] < scores[1]) 0 else 1
            if (scores[best] >= 38) continue
            // 不确定的相似物品不能当作“票券缺席”，避免误清零。
            if (scores[best] > 26 || abs(scores[0] - scores[1]) < 20 || seen[best]) return null
            counts[best] = readCount(p, cx, cy) ?: return null
            seen[best] = true
        }
        return DepotTicketResult(counts[0], counts[1])
    }

    /** 供货币识别提前排除仓库全部页，避免任务结束时误写库存。 */
    internal fun isDepotAllFrame(pixels: IntArray, width: Int, height: Int): Boolean =
        normalizeFrame(pixels, width, height)?.let { isDepotAll(it) } ?: false

    /** 两个入口使用相同的去黑边与坐标归一化，防止页面判据漂移。 */
    private fun normalizeFrame(pixels: IntArray, width: Int, height: Int): IntArray? {
        if (width <= 0 || height <= 0 || width.toLong() * height != pixels.size.toLong()) return null
        // 去掉虚拟屏左右纯黑边，再统一坐标；不裁剪游戏内容、不依赖票券所在格序号。
        fun lit(x: Int) = (0 until height).any { y -> pixels[y * width + x] and 0xffffff > 0x101010 }
        val left = (0 until width / 4).firstOrNull { lit(it) } ?: 0
        val right = (width - 1 downTo width * 3 / 4).firstOrNull { lit(it) } ?: width - 1
        return IntArray(1280 * 720) { i ->
            val x = left + ((i % 1280 + .5) * (right - left + 1) / 1280).toInt()
            val y = ((i / 1280 + .5) * height / 720).toInt()
            pixels[minOf(y, height - 1) * width + minOf(x, right)]
        }
    }

    /** 选中全部标签必须深色，返回/首页区深色且含白图标，右侧四标签为浅灰。 */
    private fun isDepotAll(p: IntArray): Boolean {
        fun ratio(x0: Int, x1: Int, y0: Int, y1: Int, bright: Boolean): Double {
            var hits = 0
            for (y in y0 until y1) for (x in x0 until x1) {
                val c = p[y * 1280 + x]
                val v = ((c shr 16 and 255) + (c shr 8 and 255) + (c and 255)) / 3
                if (if (bright) v > 180 else v < 90) hits++
            }
            return hits.toDouble() / ((x1 - x0) * (y1 - y0))
        }
        return ratio(480, 636, 16, 64, false) > .85 &&
            ratio(16, 373, 16, 64, false) > .80 &&
            ratio(32, 58, 22, 56, true) in .08.. .40 &&
            ratio(248, 290, 20, 58, true) in .12.. .65 &&
            (0..3).all { ratio(650 + it * 150, 785 + it * 150, 18, 62, true) > .55 }
    }

    /** 模板只采样票面内部十二乘八块 RGB 均值，避开外圈与右下数量。 */
    private fun iconDistance(p: IntArray, cx: Int, cy: Int, template: String): Double {
        var distance = 0.0
        for (gy in 0..7) for (gx in 0..11) {
            val sums = IntArray(3)
            var n = 0
            val x0 = cx - 63 + (12 + gx * 81.0 / 12) * 1.2
            val y0 = cy - 63 + (24 + gy * 54.0 / 8) * 1.2
            for (y in y0.toInt() until (y0 + 8.1).toInt()) {
                for (x in x0.toInt() until (x0 + 8.1).toInt()) {
                    val c = p[y * 1280 + x]
                    for (ch in 0..2) sums[ch] += c shr (16 - ch * 8) and 255
                    n++
                }
            }
            for (ch in 0..2) distance += abs(sums[ch].toDouble() / n -
                template[(gy * 12 + gx) * 3 + ch].digitToInt(16) * 17)
        }
        return distance / 288
    }

    /** 连通域必须完整落在数量带内，数量解析失败时整帧拒绝写入。 */
    private fun readCount(p: IntArray, cx: Int, cy: Int): Int? {
        val w = 82
        val h = 24
        val mask = BooleanArray(w * h) { i ->
            val c = p[(cy + 28 + i / w) * 1280 + cx - 40 + i % w]
            val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            minOf(r, g, b) >= 180 && maxOf(r, g, b) - minOf(r, g, b) <= 45
        }
        val digits = mutableListOf<Pair<Int, Int>>()
        for (seed in mask.indices) {
            if (!mask[seed]) continue
            val points = arrayListOf(seed)
            mask[seed] = false
            var next = 0
            while (next < points.size) {
                val v = points[next++]
                for (dy in -1..1) for (dx in -1..1) {
                    val x = v % w + dx; val y = v / w + dy
                    if (x !in 0 until w || y !in 0 until h || !mask[y * w + x]) continue
                    mask[y * w + x] = false; points.add(y * w + x)
                }
            }
            if (points.size < 5) continue
            val x0 = points.minOf { it % w }; val x1 = points.maxOf { it % w }
            val y0 = points.minOf { it / w }; val y1 = points.maxOf { it / w }
            if (x0 == 0 || x1 == w - 1 || y0 == 0 || y1 == h - 1 ||
                y1 - y0 !in 12..20 || x1 - x0 !in 2..14) return null
            val grid = BooleanArray(96)
            points.forEach { grid[(it / w - y0) * 12 / (y1 - y0 + 1) * 8 +
                (it % w - x0) * 8 / (x1 - x0 + 1)] = true }
            val scores = digitTemplates.map { variants ->
                variants.maxOf { MainScreenCurrencyOcr.similarity(grid, it) }
            }
            val best = scores.indices.maxBy { scores[it] }
            if (scores[best] < .80 || scores.filterIndexed { i, _ -> i != best }.max() > scores[best] - .03)
                return null
            digits.add(x0 to best)
        }
        if (digits.size !in 1..7) return null
        return digits.sortedBy { it.first }.joinToString("") { it.second.toString() }.toIntOrNull()
    }

    // 7003/7004 官方模板内部 RGB 四位量化；不能用整张正样本作模板而硬记格序。
    private val iconTemplates = listOf(
        "553db3777555444443872553444444554553983883888555777887996cb4cb3a93774554ca2221666555333ba5a95888889ba8cb7ed5a92000222666887dc6fc0dc2cb4bb6aa9aaa653444333666a93fc0fc0fd0fd1fd1ed3ba5444555333000db0ec1fc0fc0fd0fd1fd2873322322333443873459ca1ec2fd1fd1ec1554653433322222332333443552982ba3982443",
        "222222887ba7ba6875322333433443664651222543888987777776542442543543543544122875778b97ca7765652973a94984874764222b95c95a97dca777221541763984ba6ba6654a86a86777765222000110442763984985665766986b95432542321011542653974764543433653974000125332026652753864543332332432442332235444444443653653543",
    )
    // 数量字体沿用 HUD 字形，并补入这张真实 K60 数量带中的 1、3 轮廓。
    private val digitTemplates = MainScreenCurrencyOcr.templates.mapIndexed { digit, template ->
        listOf(template) + when (digit) {
            1 -> listOf("111110001111100000011000000110000001100000011000000110000001100000011000000110001111111111111111")
            3 -> listOf("111111001000011000000110000001100011110000111100000011000000011000000111100001101111110000111000",
                "111111001000111000000110000001100001111000111000000011000000011100000011100001111111111011111000")
            else -> emptyList()
        }.map { s -> s.map { it == '1' }.toBooleanArray() }
    }
}
