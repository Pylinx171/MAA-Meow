package com.aliothmoon.maameow.domain.service

import com.aliothmoon.maameow.constant.LogConfig
import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.model.LogKind
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.utils.JsonUtils
import kotlinx.serialization.Serializable
import timber.log.Timber
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.time.Instant
import java.time.LocalDateTime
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

    @Serializable
    private data class StoredLine(
        val day: String,
        val id: Long,
        val time: Long,
        val level: String,
        val content: String,
        val kind: String = LogKind.NORMAL.name,
        val task: String? = null,
        val tooltip: String? = null,
    )

    companion object {
        private const val TAG = "RegularDailyLogStore"
        private const val FILE_NAME = "regular_daily_log.jsonl"
        private const val RESET_HOUR = 4L

        /** 计算指定时间戳所属的 04:00 游戏日（格式 yyyy-MM-dd）。 */
        fun gameDayOf(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
            Instant.ofEpochMilli(epochMillis)
                .atZone(zone)
                .minusHours(RESET_HOUR)
                .toLocalDate()
                .toString()
    }

    private val json = JsonUtils.common
    private val storeFile: File get() = File(logDir, FILE_NAME)

    /** 读取当天（当前 04:00 游戏日）已落盘日志；若文件为旧日数据则自动清空。 */
    fun loadToday(
        nowMillis: Long = System.currentTimeMillis(),
        maxCount: Int = LogConfig.MAX_REGULAR_DAILY_LOG_COUNT,
    ): List<LogItem> {
        val file = storeFile
        if (!file.exists()) return emptyList()
        val today = gameDayOf(nowMillis, zoneId)
        val loaded = ArrayList<LogItem>()
        var hasStaleLine = false
        try {
            file.forEachLine { raw ->
                if (raw.isBlank()) return@forEachLine
                val entry = parseLine(raw) ?: return@forEachLine
                if (entry.day == today) {
                    loaded.add(toLogItem(entry))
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
            rewriteToday(today, loaded)
        }
        return if (loaded.size > maxCount) loaded.subList(loaded.size - maxCount, loaded.size).toList() else loaded
    }

    /** 追加写入定期除草日志；若磁盘文件残留旧日数据则先清空再写。 */
    fun append(items: List<LogItem>, nowMillis: Long = System.currentTimeMillis()) {
        if (items.isEmpty()) return
        val today = gameDayOf(nowMillis, zoneId)
        try {
            if (!logDir.exists()) logDir.mkdirs()
            val file = storeFile
            if (file.exists() && isFileStale(file, today)) {
                file.delete()
            }
            BufferedWriter(FileWriter(file, true)).use { writer ->
                for (item in items) {
                    val line = StoredLine(
                        day = today,
                        id = item.id,
                        time = item.timestampMillis,
                        level = item.level.name,
                        content = item.content,
                        kind = item.kind.name,
                        task = item.task,
                        tooltip = item.tooltip,
                    )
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

    private fun rewriteToday(today: String, items: List<LogItem>) {
        clear()
        if (items.isNotEmpty()) append(items, System.currentTimeMillis())
    }

    private fun parseLine(raw: String): StoredLine? = try {
        json.decodeFromString<StoredLine>(raw)
    } catch (_: Exception) {
        null
    }

    private fun toLogItem(entry: StoredLine): LogItem {
        val level = runCatching { LogLevel.valueOf(entry.level) }.getOrDefault(LogLevel.MESSAGE)
        val kind = runCatching { LogKind.valueOf(entry.kind) }.getOrDefault(LogKind.NORMAL)
        val localTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(entry.time), zoneId)
        return LogItem(
            id = entry.id,
            time = localTime,
            timestampMillis = entry.time,
            content = entry.content,
            level = level,
            tooltip = entry.tooltip,
            kind = kind,
            task = entry.task,
        )
    }
}
