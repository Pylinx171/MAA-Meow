package com.aliothmoon.maameow.domain.service

import com.aliothmoon.maameow.constant.LogConfig
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.log.LogEntry
import com.aliothmoon.maameow.data.log.LogFileInfo
import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.model.LogKind
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.utils.JsonUtils
import com.aliothmoon.maameow.utils.log.LogCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 运行日志渠道：一键割草 vs 定期除草 */
enum class LogChannel { ONE_CLICK, REGULAR }

/** 串行维护会话落盘与双渠道内存日志；定期渠道跨会话保留，按本地 04:00 清理。 */
class MaaSessionLogger(private val pathConfig: MaaPathConfig) {

    private companion object {
        private const val TAG = "MaaSessionLogger"
        private const val LOG_PREFIX = "meow_log_"
        private const val LOG_EXTENSION = ".log"
        private val FILE_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
    }

    /** 当前会话写入器，关闭前排空缓冲，不影响独立的定期当日日志。 */
    private inner class ActiveSession(private val writer: BufferedWriter) {

        /** 固定轮询，跟随会话生命周期自动启停 */
        private val flushLoop: Job = scope.launch {
            while (true) {
                delay(LogConfig.LOG_FLUSH_INTERVAL_MS)
                flushPending(this@ActiveSession)
            }
        }

        fun writeEntry(logItem: LogItem) = writeEntries(listOf(logItem))

        /**
         * 批量落盘：整批只 flush 一次。
         *
         * 逐条 flush 会让 [BufferedWriter] 完全失去意义 —— 一批 N 条就是 N 次
         * 写系统调用。单条的序列化失败不影响同批其余条目。
         *
         * 代价：硬崩溃时最多丢失一个 flush 周期（[LogConfig.LOG_FLUSH_INTERVAL_MS]）内
         * 经 [append] 缓冲的条目。会话头尾与 [appendAndWait] 的关键写入仍逐条 flush。
         */
        fun writeEntries(items: List<LogItem>) {
            if (items.isEmpty()) return
            var wrote = false
            for (logItem in items) {
                try {
                    val entry = LogEntry.Log(
                        time = logItem.timestampMillis,
                        level = logItem.level.name,
                        content = logItem.content
                    )
                    writeRaw(json.encodeToString(entry))
                    wrote = true
                } catch (e: Exception) {
                    Timber.e(e, "$TAG: Failed to write log entry")
                }
            }
            if (!wrote) return
            try {
                writer.flush()
            } catch (e: Exception) {
                Timber.e(e, "$TAG: Failed to flush log entries")
            }
        }

        /** 一次性关键写入（会话头尾）：立即 flush 保证可见 */
        fun writeLine(line: String) {
            writeRaw(line)
            writer.flush()
        }

        private fun writeRaw(line: String) {
            writer.write(line)
            writer.newLine()
        }

        fun close(status: String? = null) {
            flushLoop.cancel()
            flushPending(this)
            if (status != null) {
                try {
                    val footer = LogEntry.Footer(
                        endTime = System.currentTimeMillis(), status = status
                    )
                    writeLine(json.encodeToString(footer))
                } catch (e: Exception) {
                    Timber.e(e, "$TAG: Failed to write footer")
                }
            }
            try {
                writer.close()
            } catch (e: Exception) {
                Timber.w(e, "$TAG: Error closing session writer")
            }
        }
    }

    private val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    // ---- 运行时日志（内存缓冲）----

    private val _logs = MutableStateFlow<List<LogItem>>(emptyList())
    val logs: StateFlow<List<LogItem>> = _logs.asStateFlow()

    /** 一键割草实时日志（每次启动非定期会话时清空） */
    private val _oneClickLogs = MutableStateFlow<List<LogItem>>(emptyList())
    val oneClickLogs: StateFlow<List<LogItem>> = _oneClickLogs.asStateFlow()

    /** 定期除草当日日志（按 04:00 游戏日累计保留，支持重启恢复） */
    private val _regularLogs = MutableStateFlow<List<LogItem>>(emptyList())
    val regularLogs: StateFlow<List<LogItem>> = _regularLogs.asStateFlow()

    /** 最近一次启动的任务日志渠道，供 UI 默认跟随显示 */
    private val _activeLogChannel = MutableStateFlow(LogChannel.ONE_CLICK)
    val activeLogChannel: StateFlow<LogChannel> = _activeLogChannel.asStateFlow()

    private val regularDailyStore by lazy { RegularDailyLogStore(logDir) }
    private var currentRegularGameDay: String = RegularDailyLogStore.gameDayOf(System.currentTimeMillis())
    private var currentSessionChannel: LogChannel = LogChannel.ONE_CLICK

    init {
        scope.launch {
            val now = System.currentTimeMillis()
            currentRegularGameDay = RegularDailyLogStore.gameDayOf(now)
            _regularLogs.value = regularDailyStore.loadToday(now).map(::toLogItem)
            while (true) {
                delay(RegularDailyLogStore.millisUntilReset(System.currentTimeMillis()))
                ensureRegularDayLocked(System.currentTimeMillis())
            }
        }
    }

    /**
     * 待落盘缓冲。用无锁队列而非 ArrayDeque + 协程投递：
     * [append] 位于 MaaCore 回调热路径上，为了往队列里塞一个元素而启动一个协程
     * （连带一次 Job 分配与一次调度）是纯浪费。
     *
     * MaaCore 回调经 oneway binder 串行送达，故入队顺序即回调顺序；
     * 排空只在单线程 [dispatcher] 上发生。
     */
    private val pendingLogs = ConcurrentLinkedQueue<LogItem>()

    // ---- 文件持久化 ----

    private val json = JsonUtils.common
    private val sessionRef = AtomicReference<ActiveSession?>(null)

    /** 当前会话开始时间戳（毫秒），无活跃会话时为 -1 */
    private val _sessionStartTimeMillis = AtomicLong(-1L)
    val sessionStartTimeMillis: Long get() = _sessionStartTimeMillis.get()

    private val logDir: File
        get() = File(pathConfig.debugDir, LogCatalog.SESSION_DIR).apply {
            if (!exists()) mkdirs()
        }

    // ========== 会话生命周期 ==========

    /** 先结清旧会话再切换渠道；一键渠道每轮清空，定期渠道仅在游戏日变化时清空。 */
    suspend fun startSession(
        taskNames: List<String>,
        channel: LogChannel = LogChannel.ONE_CLICK,
    ): Boolean = withContext(dispatcher) {
        try {
            sessionRef.getAndSet(null)?.close()
            pendingLogs.clear()
            currentSessionChannel = channel
            _activeLogChannel.value = channel
            _logs.value = emptyList()
            val startTime = System.currentTimeMillis()
            if (channel == LogChannel.REGULAR) {
                ensureRegularDayLocked(startTime)
            } else {
                _oneClickLogs.value = emptyList()
            }
            _sessionStartTimeMillis.set(startTime)
            val fileName = "${LOG_PREFIX}${
                Instant.ofEpochMilli(startTime).atZone(ZoneId.systemDefault())
                    .format(FILE_DATE_FORMAT)
            }_${taskNames.size}$LOG_EXTENSION"
            val file = File(logDir, fileName)
            val session = ActiveSession(BufferedWriter(FileWriter(file, true)))
            val header = LogEntry.Header(startTime = startTime, tasks = taskNames)
            session.writeLine(json.encodeToString(header))
            sessionRef.set(session)
            true
        } catch (e: Exception) {
            Timber.e(e, "$TAG: Failed to start session")
            false
        }
    }

    fun endSession(status: String = "COMPLETED") {
        scope.launch { endSessionLocked(status) }
    }

    suspend fun endSessionAndWait(status: String = "COMPLETED") {
        withContext(dispatcher) { endSessionLocked(status) }
    }

    fun completeSession(
        status: String,
        finalLog: String? = null,
        level: LogLevel = LogLevel.ERROR
    ) {
        scope.launch { completeSessionLocked(status, finalLog, level) }
    }

    suspend fun completeSessionAndWait(
        status: String,
        finalLog: String? = null,
        level: LogLevel = LogLevel.ERROR
    ) {
        withContext(dispatcher) { completeSessionLocked(status, finalLog, level) }
    }

    // ========== 写入日志 ==========

    fun append(content: String, level: LogLevel = LogLevel.MESSAGE, tooltip: String? = null) {
        append(LogItem(content = content, level = level, tooltip = tooltip))
    }

    /** 非阻塞、零调度：直接入队，由 flushLoop 批量排空。可从任意线程调用。 */
    fun append(logItem: LogItem) {
        pendingLogs.add(logItem)
    }

    suspend fun appendAndWait(
        content: String,
        level: LogLevel = LogLevel.MESSAGE,
        tooltip: String? = null
    ) {
        appendAndWait(LogItem(content = content, level = level, tooltip = tooltip))
    }

    suspend fun appendAndWait(logItem: LogItem) {
        withContext(dispatcher) {
            sessionRef.get()?.let { flushPending(it) }
            appendDirectLocked(logItem)
        }
    }

    /** 仅写入日志文件，不在运行时 UI 中展示 */
    fun appendToFileOnly(content: String, level: LogLevel = LogLevel.TRACE) {
        val logItem = LogItem(content = content, level = level)
        scope.launch {
            sessionRef.get()?.writeEntry(logItem)
        }
    }


    /** 兼容既有调用方：只清空最近启动的渠道。 */
    fun clearRuntimeLogs() {
        if (_activeLogChannel.value == LogChannel.REGULAR) {
            clearRegularLogs()
        } else {
            clearOneClickLogs()
        }
    }

    /** 清空一键割草运行时日志 */
    fun clearOneClickLogs() {
        scope.launch {
            sessionRef.get()?.let { flushPending(it) }
            _oneClickLogs.value = emptyList()
            if (currentSessionChannel == LogChannel.ONE_CLICK) {
                _logs.value = emptyList()
            }
        }
    }

    /** 清空定期除草当日日志（含内存与当日持久化文件） */
    fun clearRegularLogs() {
        scope.launch {
            sessionRef.get()?.let { flushPending(it) }
            _regularLogs.value = emptyList()
            regularDailyStore.clear()
            if (currentSessionChannel == LogChannel.REGULAR) {
                _logs.value = emptyList()
            }
        }
    }

    /** 检查是否已跨过每日 04:00，若是则立即清空定期除草昨日日志 */
    fun refreshRegularDayIfNeeded() {
        scope.launch {
            ensureRegularDayLocked(System.currentTimeMillis())
        }
    }


    suspend fun getLogFiles(): List<LogFileInfo> = withContext(Dispatchers.IO) {
        try {
            logDir.listFiles { file ->
                file.isFile && file.name.startsWith(LOG_PREFIX) && file.name.endsWith(LOG_EXTENSION)
            }?.map { file ->
                doParseLogFileInfo(file)
            }?.sortedByDescending { it.startTime } ?: emptyList()
        } catch (e: Exception) {
            Timber.e(e, "$TAG: Failed to get log files")
            emptyList()
        }
    }

    suspend fun readLogFile(fileName: String): List<LogEntry> = withContext(Dispatchers.IO) {
        try {
            val file = File(logDir, fileName)
            if (!file.exists()) return@withContext emptyList()

            file.readLines().mapNotNull { line ->
                try {
                    if (line.isBlank()) return@mapNotNull null
                    json.decodeFromString<LogEntry>(line)
                } catch (e: Exception) {
                    Timber.w("$TAG: Failed to parse line: $line")
                    null
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "$TAG: Failed to read log file")
            emptyList()
        }
    }

    suspend fun deleteLogFile(fileName: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val file = File(logDir, fileName)
            if (file.exists()) {
                file.delete().also {
                    Timber.i("$TAG: Deleted log file: $fileName, result: $it")
                }
            } else {
                false
            }
        } catch (e: Exception) {
            Timber.e(e, "$TAG: Failed to delete log file")
            false
        }
    }

    suspend fun cleanupOldLogs(daysToKeep: Int = LogConfig.MAX_TASK_LOG_DAYS): Int =
        withContext(Dispatchers.IO) {
            try {
                val cutoffTime = System.currentTimeMillis() - daysToKeep * 24 * 60 * 60 * 1000L
                var deletedCount = 0

                logDir.listFiles { file ->
                    file.isFile && file.name.startsWith(LOG_PREFIX) && file.name.endsWith(
                        LOG_EXTENSION
                    )
                }?.forEach { file ->
                    val info = doParseLogFileInfo(file)
                    if (info.startTime < cutoffTime) {
                        if (file.delete()) deletedCount++
                    }
                }

                Timber.i("$TAG: Cleaned up $deletedCount old log files")
                deletedCount
            } catch (e: Exception) {
                Timber.e(e, "$TAG: Failed to cleanup old logs")
                0
            }
        }

    // ========== 内部实现 ==========

    /** 排空 pending → 更新 UI 缓冲 + 委托 Session 落盘。仅在 [dispatcher] 上调用。 */
    private fun flushPending(session: ActiveSession) {
        val batch = drainPending()
        if (batch.isEmpty()) return
        emitToUI(batch)
        session.writeEntries(batch)
    }

    /** 一次性取走队列全部内容；poll 而非 toList()+clear()，避免与并发入队竞争丢条目 */
    private fun drainPending(): List<LogItem> {
        var item = pendingLogs.poll() ?: return emptyList()
        val batch = ArrayList<LogItem>()
        while (true) {
            batch.add(item)
            item = pendingLogs.poll() ?: break
        }
        return batch
    }

    /**
     * 批量合并到 _logs 及对应渠道 StateFlow。
     * 超限时按最终长度一次性构建，避免「先拼接再截断」在稳态下每个 flush 周期
     * 都要拷贝两遍上限条引用。
     */
    private fun emitToUI(batch: List<LogItem>) {
        if (batch.isEmpty()) return
        val now = System.currentTimeMillis()
        if (currentSessionChannel == LogChannel.REGULAR) ensureRegularDayLocked(now)
        _logs.value = appendCapped(_logs.value, batch, LogConfig.MAX_RUNTIME_LOG_COUNT)
        if (currentSessionChannel == LogChannel.REGULAR) {
            _regularLogs.value = appendCapped(_regularLogs.value, batch, LogConfig.MAX_REGULAR_DAILY_LOG_COUNT)
            regularDailyStore.append(batch.map(::toStoredEntry), now)
        } else {
            _oneClickLogs.value = appendCapped(_oneClickLogs.value, batch, LogConfig.MAX_RUNTIME_LOG_COUNT)
        }
    }

    /** 保留追加顺序并限制内存容量；不会按时间戳重新排列回调。 */
    private fun appendCapped(current: List<LogItem>, batch: List<LogItem>, max: Int): List<LogItem> {
        val total = current.size + batch.size
        return when {
            total <= max -> if (current.isEmpty()) batch.toList() else current + batch
            // 单批就超上限：只保留这批最新的，旧的全丢
            batch.size >= max -> batch.subList(batch.size - max, batch.size).toList()
            else -> ArrayList<LogItem>(max).apply {
                addAll(current.subList(total - max, current.size))
                addAll(batch)
            }
        }
    }

    /** 数据模型到原始持久化字段的映射留在调用方，存储层不反向依赖 data。 */
    private fun toStoredEntry(item: LogItem) = RegularDailyLogStore.Entry(
        id = item.id, time = item.timestampMillis, level = item.level.name,
        content = item.content, kind = item.kind.name, task = item.task, tooltip = item.tooltip,
    )

    /** 恢复时容忍未知枚举值，保持历史日志可读。 */
    private fun toLogItem(entry: RegularDailyLogStore.Entry) = LogItem(
        id = entry.id,
        time = LocalDateTime.ofInstant(Instant.ofEpochMilli(entry.time), ZoneId.systemDefault()),
        timestampMillis = entry.time, content = entry.content,
        level = runCatching { LogLevel.valueOf(entry.level) }.getOrDefault(LogLevel.MESSAGE),
        kind = runCatching { LogKind.valueOf(entry.kind) }.getOrDefault(LogKind.NORMAL),
        task = entry.task, tooltip = entry.tooltip,
    )

    /** 若当前时间已进入新的 04:00 游戏日，则清空定期除草旧日志。仅在 [dispatcher] 调用。 */
    private fun ensureRegularDayLocked(nowMillis: Long) {
        val today = RegularDailyLogStore.gameDayOf(nowMillis)
        if (today == currentRegularGameDay) return
        currentRegularGameDay = today
        _regularLogs.value = emptyList()
        if (currentSessionChannel == LogChannel.REGULAR) _logs.value = emptyList()
        regularDailyStore.clear()
    }

    /** 直接追加单条到 UI + 文件，绕过 pending 缓冲 */
    private fun appendDirectLocked(logItem: LogItem) {
        emitToUI(listOf(logItem))
        sessionRef.get()?.writeEntry(logItem)
    }

    private suspend fun completeSessionLocked(
        status: String,
        finalLog: String?,
        level: LogLevel
    ) {
        if (sessionRef.get() == null) return
        finalLog?.let {
            appendDirectLocked(LogItem(content = it, level = level))
        }
        endSessionLocked(status)
    }

    private suspend fun endSessionLocked(status: String) {
        val s = sessionRef.getAndSet(null) ?: return
        s.close(status)
        _sessionStartTimeMillis.set(-1L)
        Timber.i("$TAG: Session ended with status: $status")
    }

    // ---- 文件名解析 ----

    /**
     * 解析文件名获取 LogFileInfo
     * 文件名格式：meow_log_20260121_143052_3.log
     */
    private fun doParseLogFileInfo(file: File): LogFileInfo {
        val fileName = file.name
        var startTime = file.lastModified()

        val taskCount = try {
            val name = fileName.removePrefix(LOG_PREFIX).removeSuffix(LOG_EXTENSION)
            val parts = name.split("_")
            if (parts.size >= 3) {
                val dateStr = "${parts[0]}_${parts[1]}"
                startTime =
                    LocalDateTime.parse(dateStr, FILE_DATE_FORMAT)
                        .atZone(ZoneId.systemDefault())
                        .toInstant()
                        .toEpochMilli()
                parts.getOrNull(2)?.toIntOrNull() ?: 0
            } else {
                0
            }
        } catch (e: Exception) {
            Timber.w(e, "$TAG: Failed to parse filename: $fileName")
            0
        }

        return LogFileInfo(
            fileName = fileName,
            filePath = file.absolutePath,
            startTime = startTime,
            fileSize = file.length(),
            taskCount = taskCount
        )
    }
}
