package com.aliothmoon.maameow.domain.service

import com.aliothmoon.maameow.constant.LogConfig
import com.aliothmoon.maameow.utils.JsonUtils
import kotlinx.serialization.Serializable
import timber.log.Timber
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.time.Instant
import java.time.ZoneId

/**
 * 定期除草当日日志持久化存储。
 * 按每日 04:00 划分游戏日（00:00~03:59 归属前一日），保留当天按执行时间排序的日志，
 * 支持应用重启后恢复，并在跨过 04:00 时自动清空旧日志。
 */
internal class RegularDailyLogStore(
    private val logDir: File,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) {

    /** 仅保存原始字段；日志级别和结构标记由调用方映射，不依赖数据层模型。 */
    @Serializable
    data class Entry(
        val day: String = "",
        val id: Long,
        val time: Long,
        val level: String,
        val content: String,
        val kind: String = "NORMAL",
        val task: String? = null,
        val tooltip: String? = null,
    )

    companion object {
        private const val TAG = "RegularDailyLogStore"
        private const val FILE_NAME = "regular_daily_log.jsonl"
        private const val RESET_HOUR = 4L

        /** 按本地日历的 04:00 划分游戏日，避免夏令时切换使小时偏移错位。 */
        fun gameDayOf(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String {
            val local = Instant.ofEpochMilli(epochMillis).atZone(zone)
            val date = local.toLocalDate()
            return (if (local.hour < RESET_HOUR) date.minusDays(1) else date).toString()
        }

        /** 纯内存渠道归并：旧日记录清空，新记录按调用顺序追加，只保留最新上限条数。 */
        fun mergeForDay(
            current: List<Entry>, incoming: List<Entry>, today: String,
            maxCount: Int = LogConfig.MAX_REGULAR_DAILY_LOG_COUNT,
        ): List<Entry> = (current.filter { it.day == today } + incoming.map { it.copy(day = today) })
            .takeLast(maxCount)

        /** 到下一个本地 04:00 的等待时长；系统唤醒后仍需重新核对游戏日。 */
        fun millisUntilReset(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
            val now = Instant.ofEpochMilli(epochMillis).atZone(zone)
            val todayReset = now.toLocalDate().atTime(RESET_HOUR.toInt(), 0).atZone(zone)
            val nextReset = if (now < todayReset) todayReset else todayReset.plusDays(1)
            return (nextReset.toInstant().toEpochMilli() - epochMillis).coerceAtLeast(1L)
        }
    }

    private val json = JsonUtils.common
    private val storeFile: File get() = File(logDir, FILE_NAME)

    /** 读取当天（当前 04:00 游戏日）已落盘日志；若文件为旧日数据则自动清空。 */
    fun loadToday(
        nowMillis: Long = System.currentTimeMillis(),
        maxCount: Int = LogConfig.MAX_REGULAR_DAILY_LOG_COUNT,
    ): List<Entry> {
        val file = storeFile
        if (!file.exists()) return emptyList()
        val today = gameDayOf(nowMillis, zoneId)
        val loaded = ArrayList<Entry>()
        var hasStaleLine = false
        try {
            file.forEachLine { raw ->
                if (raw.isBlank()) return@forEachLine
                val entry = parseLine(raw) ?: return@forEachLine
                if (entry.day == today) {
                    loaded.add(entry)
                } else {
                    hasStaleLine = true
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "$TAG: Failed to read regular daily log")
        }
        if (loaded.isEmpty() && hasStaleLine) {
            file.delete()
        } else if (hasStaleLine) {
            rewriteToday(nowMillis, loaded)
        }
        return mergeForDay(loaded, emptyList(), today, maxCount)
    }

    /** 追加写入定期除草日志；若磁盘文件残留旧日数据则先清空再写。 */
    fun append(items: List<Entry>, nowMillis: Long = System.currentTimeMillis()) {
        if (items.isEmpty()) return
        val today = gameDayOf(nowMillis, zoneId)
        try {
            if (!logDir.exists()) logDir.mkdirs()
            val file = storeFile
            if (file.exists() && isFileStale(file, today)) {
                file.delete()
            }
            BufferedWriter(FileWriter(file, true)).use { writer ->
                for (line in mergeForDay(emptyList(), items, today, Int.MAX_VALUE)) {
                    writer.write(json.encodeToString(line))
                    writer.newLine()
                }
                writer.flush()
            }
        } catch (e: Exception) {
            Timber.e(e, "$TAG: Failed to append regular daily log")
        }
    }

    /** 清空持久化文件。 */
    fun clear() {
        try {
            val file = storeFile
            if (file.exists()) file.delete()
        } catch (e: Exception) {
            Timber.e(e, "$TAG: Failed to clear regular daily log")
        }
    }

    /** 首条有效记录的游戏日决定是否需要清理旧文件。 */
    private fun isFileStale(file: File, today: String): Boolean {
        val firstLine = try {
            file.bufferedReader().use { reader ->
                reader.lineSequence().firstOrNull { it.isNotBlank() }
            }
        } catch (_: Exception) {
            return false
        } ?: return false
        val parsed = parseLine(firstLine) ?: return false
        return parsed.day != today
    }

    /** 重写时沿用本轮读取时间，避免历史回放或跨日瞬间误写入系统当前日期。 */
    private fun rewriteToday(nowMillis: Long, items: List<Entry>) {
        clear()
        if (items.isNotEmpty()) append(items, nowMillis)
    }

    /** 损坏的单行跳过，保留其他可读取记录。 */
    private fun parseLine(raw: String): Entry? = try {
        json.decodeFromString<Entry>(raw)
    } catch (_: Exception) {
        null
    }
}
