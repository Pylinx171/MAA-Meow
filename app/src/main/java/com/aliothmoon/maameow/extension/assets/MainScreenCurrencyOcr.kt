package com.aliothmoon.maameow.extension.assets

import android.graphics.BitmapFactory
import kotlin.math.abs
import kotlin.math.sqrt

/** 双锚点与完整数字串同时可信时才允许更新资产，避免误清库存。 */
data class MainScreenCurrencyResult(val orundum: Int, val originium: Int)

/** 只识别游戏主界面顶部货币；像素入口保持纯 Kotlin，便于真实样本回放。 */
object MainScreenCurrencyOcr {
    fun recognize(jpegBytes: ByteArray): MainScreenCurrencyResult? = try {
        val bitmap = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
        if (bitmap == null) null else {
            val width = bitmap.width
            val height = bitmap.height
            val pixels = try {
                IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height) }
            } finally { bitmap.recycle() }
            recognizeFromArgb(pixels, width, height)
        }
    } catch (_: Exception) { null }

    fun recognizeFromArgb(pixels: IntArray, width: Int, height: Int): MainScreenCurrencyResult? {
        if (width <= 0 || height <= 0 || width.toLong() * height != pixels.size.toLong()) return null
        // 任务完成帧可能仍停留仓库，不能把物品与数量当作首页货币。
        if (DepotTicketOcr.isDepotAllFrame(pixels, width, height)) return null
        fun nonBlack(x: Int) = (0 until height).any { y ->
            val c = pixels[y * width + x]
            maxOf(c shr 16 and 255, c shr 8 and 255, c and 255) > 16
        }
        val left = (0 until width / 4).firstOrNull { nonBlack(it) } ?: width / 4
        val right = (width - 1 downTo width - width / 4).firstOrNull { nonBlack(it) }
            ?: (width - width / 4 - 1)
        val contentW = right - left + 1
        if (contentW < height) return null
        val red = anchor(pixels, width, height, left, contentW, false) ?: return null
        val gold = anchor(pixels, width, height, left, contentW, true) ?: return null
        if (gold.cx <= red.cx + contentW * 0.10 || abs(gold.cy - red.cy) >= height * 0.04) return null
        // 金色光晕可能向左扩张，结合质心保留合成玉加号的完整轮廓。
        val orundumEnd = minOf(right + 1, maxOf(gold.minX, (gold.cx - height * 0.038).toInt()))
        val orundum = readNumber(pixels, width, height, red, orundumEnd, 7) ?: return null
        val originium = readNumber(pixels, width, height, gold, right + 1, 5) ?: return null
        return if (orundum in 0..9_999_999 && originium in 0..99_999)
            MainScreenCurrencyResult(orundum, originium) else null
    }

    /** 记录像素边界与质心，数字搜索从图标右缘开始，避免把图标认成字符。 */
    private data class Anchor(val minX: Int, val maxX: Int, val cx: Double, val cy: Double)

    private fun anchor(p: IntArray, w: Int, h: Int, left: Int, cw: Int, gold: Boolean): Anchor? {
        val hits = mutableListOf<Pair<Int, Int>>()
        var sx = 0.0
        var sy = 0.0
        var minX = w
        var maxX = 0
        val x0 = left + (cw * if (gold) .74 else .58).toInt()
        val x1 = left + (cw * if (gold) .88 else .72).toInt()
        val y0 = (h * if (gold) .02 else .05).toInt()
        val y1 = (h * if (gold) .14 else .16).toInt()
        for (y in y0..y1) for (x in x0..x1) {
            val c = p[y * w + x]
            val r = c shr 16 and 255
            val g = c shr 8 and 255
            val b = c and 255
            val hit = if (gold) r > 180 && g > 150 && b < 110 && r - b > 70 && g - b > 50
                else r > 180 && r - g > 70 && r - b > 70
            if (hit) {
                hits.add(x to y)
            }
        }
        val minimum = maxOf(18, (h.toDouble() * h * .000105).toInt())
        // 背景也可能满足颜色阈值；按空列分组，优先取左侧达到面积要求的图标。
        val groups = mutableListOf<MutableList<Pair<Int, Int>>>()
        for (point in hits.sortedBy { it.first }) {
            if (groups.isEmpty() || point.first - groups.last().last().first > h * .02)
                groups.add(mutableListOf())
            groups.last().add(point)
        }
        val chosen = groups.firstOrNull { it.size >= minimum } ?: return null
        for ((x, y) in chosen) {
            sx += x; sy += y
            minX = minOf(minX, x); maxX = maxOf(maxX, x)
        }
        return Anchor(minX, maxX, sx / chosen.size, sy / chosen.size)
    }

    /** 连通域保留真实轮廓，不能仅按列投影切开字体的横衬线。 */
    private data class Glyph(val points: List<Int>, val minX: Int, val minY: Int,
        val maxX: Int, val maxY: Int) {
        val width get() = maxX - minX + 1
        val height get() = maxY - minY + 1
    }

    private fun components(
        p: IntArray, w: Int, x0: Int, x1: Int, top: Int, bottom: Int, threshold: Int,
    ): List<Glyph> {
        val mask = BooleanArray(w * (bottom - top + 1))
        for (y in top..bottom) for (x in x0 until x1) {
            val c = p[y * w + x]
            val r = c shr 16 and 255
            val g = c shr 8 and 255
            val b = c and 255
            mask[(y - top) * w + x] = (r + g + b) / 3 >= threshold && maxOf(r, g, b) - minOf(r, g, b) <= 45
        }
        val result = mutableListOf<Glyph>()
        for (y in top..bottom) for (x in x0 until x1) {
            val seed = (y - top) * w + x
            if (!mask[seed]) continue
            val queue = arrayListOf(seed)
            mask[seed] = false
            var i = 0
            var minX = x; var maxX = x; var minY = y; var maxY = y
            while (i < queue.size) {
                val v = queue[i++]
                val px = v % w; val py = v / w + top
                minX = minOf(minX, px); maxX = maxOf(maxX, px)
                minY = minOf(minY, py); maxY = maxOf(maxY, py)
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = px + dx; val ny = py + dy
                    if (nx !in x0 until x1 || ny !in top..bottom) continue
                    val n = (ny - top) * w + nx
                    if (mask[n]) { mask[n] = false; queue.add(n) }
                }
            }
            result.add(Glyph(queue.map { it + top * w }, minX, minY, maxX, maxY))
        }
        return result
    }

    private fun readNumber(p: IntArray, w: Int, h: Int, icon: Anchor, end: Int, limit: Int): Int? {
        // 优先保留较暗笔画，识别失败再提高阈值分离亮色字符；扫描带避开下方饰带。
        return readNumberAtThreshold(p, w, h, icon, end, limit, 185)
            ?: readNumberAtThreshold(p, w, h, icon, end, limit, 215)
    }

    private fun readNumberAtThreshold(
        p: IntArray, w: Int, h: Int, icon: Anchor, end: Int, limit: Int, threshold: Int,
    ): Int? {
        // 图标右侧光晕可能扩大边界，以质心限制起点，避免漏掉首位数字。
        val start = minOf(icon.maxX + 1, (icon.cx + h * 0.036).toInt())
        val parts = components(p, w, start, end,
            top = maxOf(0, (icon.cy - h * 0.075).toInt()),
            bottom = minOf(h - 1, (icon.cy + h * 0.045).toInt()), threshold = threshold)
        val plus = parts.filter {
            it.width >= h * .032 && it.width <= h * .065 &&
                it.height >= h * .032 && it.height <= h * .065 &&
                it.width.toDouble() / it.height in .75..1.33 &&
                it.points.size.toDouble() / (it.width * it.height) >= .52 &&
                abs(it.minY + it.height / 2.0 - icon.cy) < h * .03 &&
                isHollowPlus(p, w, it)
        }.minByOrNull { it.minX } ?: return null
        val digits = parts.filter {
            it.maxX < plus.minX && it.height >= h * .024 && it.height <= h * .055 &&
                it.width >= h * .008 && it.width <= h * .032
        }.sortedBy { it.minX }
        if (digits.size !in 1..limit) return null
        var value = 0
        for (digit in digits) {
            val grid = normalize(digit, w)
            val scores = candidates.map { variants -> variants.maxOf { similarity(grid, it) } }
            val best = scores.indices.maxByOrNull { scores[it] } ?: return null
            if (scores[best] < .62) return null
            value = value * 10 + best
        }
        return value
    }

    /** 真正的加号为白色圆面上的暗色十字；四个亮对角与暗轴线必须同时成立。 */
    private fun isHollowPlus(p: IntArray, w: Int, plus: Glyph): Boolean {
        fun brightness(x: Int, y: Int): Int {
            val c = p[y * w + x]
            return ((c shr 16 and 255) + (c shr 8 and 255) + (c and 255)) / 3
        }
        val cx = (plus.minX + plus.maxX) / 2
        val cy = (plus.minY + plus.maxY) / 2
        val ring = plus.points.sumOf { brightness(it % w, it / w) }.toDouble() / plus.points.size
        val radius = maxOf(1, minOf(plus.width, plus.height) / 12)
        var center = 0.0
        for (dy in -radius..radius) for (dx in -radius..radius) center += brightness(cx + dx, cy + dy)
        center /= (radius * 2 + 1) * (radius * 2 + 1)
        if (center >= 150 || ring - center < 70) return false
        val axesDark = (-2..2).all { step ->
            brightness(cx + step * plus.width / 10, cy) < ring - 60 &&
                brightness(cx, cy + step * plus.height / 10) < ring - 60
        }
        return axesDark && listOf(-1, 1).all { dx -> listOf(-1, 1).all { dy ->
            brightness(cx + dx * plus.width / 5, cy + dy * plus.height / 5) > 180
        } }
    }

    /** 网格直接保留 HUD 斜切轮廓，模板也采用同一归一化，避免重复插值抹掉细笔画。 */
    private fun normalize(g: Glyph, w: Int): BooleanArray {
        val grid = BooleanArray(96)
        for (p in g.points) {
            val x = (p % w - g.minX) * 8 / g.width
            val y = (p / w - g.minY) * 12 / g.height
            grid[y * 8 + x] = true
        }
        return grid
    }

    internal fun similarity(a: BooleanArray, b: BooleanArray): Double {
        var both = 0; var na = 0; var nb = 0
        for (i in a.indices) {
            if (a[i]) na++
            if (b[i]) nb++
            if (a[i] && b[i]) both++
        }
        return if (na == 0 || nb == 0) 0.0 else both / sqrt(na.toDouble() * nb)
    }

    // 已出现的数字取真实样本轮廓；缺失数字按相同字体结构补齐，尚待额外真实样本验证。
    internal val templates: List<BooleanArray> = listOf(
        "01111110/11100111/11000011/10000011/10000011/10000011/10000011/10000011/10000111/11000111/11111110/00111000",
        "01111000/11111000/00111000/00111000/00111000/00111000/00111000/00111000/00111000/00111000/11111111/11111110",
        "00111100/11111110/00000110/00000110/00000110/00000110/00001110/00111100/00110000/01100000/11111111/11111100",
        "01111110/11100111/00000011/00000011/00000110/00111100/00111110/00000011/00000011/00000111/11111110/01111000",
        "00001110/00011110/00110110/00100110/01100110/11000110/11111111/11111111/00000110/00000110/00000110/00000110",
        "01111110/11111100/11000000/11000000/11111100/11111110/10000110/00000111/00000110/00000110/11111100/11111000",
        "00111110/01111100/11000000/11000000/11111100/11111110/11000111/10000011/10000011/11000111/11111110/01111000",
        "11111111/11111111/00000011/00000110/00000110/00001100/00001100/00011000/00011000/00110000/00110000/01100000",
        "01111100/11100110/11000011/10000011/11000110/01111100/11111110/11000011/10000011/11000111/11111110/01111000",
        "01111100/11100110/10000110/10000011/11000111/11000111/11111011/00000111/00000110/00000110/11111100/00100000",
    ).map { row -> row.filter { it != '/' }.map { it == '1' }.toBooleanArray() }

    // 真实截图在三种尺寸下的笔画采样，缓解双线性插值带来的细笔画变化。
    private val candidates = templates.mapIndexed { digit, template ->
        listOf(template) + when (digit) {
            0 -> listOf(
                "001111001111111011000111100000111000001110000011100000111000001110000111110001101111110000110000",
                "001111100110011001000011110000111100000111000001100000111100001111000011111001100111110000010000",
                "001111100111011111100011110000111100001111000011110000111100001111000111111001111111111000111100",
                "011111100110011111100011110000111100001111000011110000111100001111000011110001111111111001111100",
                "011111101100001010000010100000101000001110000011100000101000001010000110110001101100110001111000",
                "011111101110011111000011100000111000001110000011100000111000001110000111110001111111111000111000",
            )
            1 -> listOf(
                "011110000001100000011000000110000001100000011000000110000001100000011000000110001111111001100000",
                "011110000111100000011000000110000001100000011000000110000001100000011000001111001111111111111111",
                "011110001111100000011000000110000001100000011000000110000001100000011000000110001111111111111111",
                "011110001111100000111000001110000011100000111000001110000011100000111000001110001111111111111110",
                "011111000111100000001000000010000000100000001000000010000000100000001000000010000001111111111111",
                "111110001111100000111000001110000011100000111000001110000011100000111000001110001111111111111110",
            )
            2 -> listOf(
                "001111001111111000000110000001100000011000000110000011100011110000110000011000001111111111111100",
                "011111101000011000000010000000110000001000000110000011100001100000010000011100001110011111111111",
                "011111101110111010000110000001100000011000000110000011100001111000111000011100001111111111111111",
                "111111000000011000000110000001100000010000001100000111000011100001100000011000001111111011111110",
                "111111101110111000000110000001100000011000000110000011000001110000111000011100001111111111111110",
                "111111101110111000000110000001100000011000001110000011000001100000110000111000111111111110000000",
            )
            5 -> listOf(
                "011111100110000001000000010000000111110001100110000000110000001100000011000000101000011011111100",
                "011111100111100001100000011000001111111011111110000001110000001100000011000001111111111011111100",
                "011111100111110001100000011000001111111011111111000001110000001100000011000001111111111011111100",
                "011111101111110011000000110000001111110011111110100001100000011100000110000001101111110011111000",
                "011111110111100001100000010000001111111011111111000001110000001100000011000001111111111011111100",
                "011111111100000011000000110000001111110011101111000000110000000100000001000000111000111011111100",
                "111111101110000011000000110000001111111011101110000000110000001100000011000001101111111001111000",
                "111111101110000011000000110000001111111011101111000000110000001100000011000001101111111011111000",
                "111111111100000011000000110000001111111001000011000000110000000100000011000000111000011011111100",
            )
            9 -> listOf(
                "011111001110011010000110100000111100011111000111111110110000011100000110000001101111110000100000",
                "011111100110011111000011110000111100001111100111111111110000001100000011000001100111111001111000",
                "011111101000001010000010100000111000001111000111111110110000001000000010000001000100110011111000",
            )
            else -> emptyList()
        }.map { row -> row.map { it == '1' }.toBooleanArray() }
    }
}
