package com.aliothmoon.maameow.extension.regular

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aliothmoon.maameow.utils.JsonUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.io.File

/**
 * 定期除草默认定时策略与各模块倒计时任务的独立持久化仓库。
 * 独立于原「定时」模块 [com.aliothmoon.maameow.schedule.data.ScheduleStrategyRepository]，
 * 通过 [hasActiveCountdowns] 向导航栏、定时页面与闹钟调度器广播互斥状态。
 */
class RegularCountdownStore(
    private val context: Context,
) {
    companion object {
        private val Context.regularStore: DataStore<Preferences> by preferencesDataStore(
            name = "regular_weeding_countdown",
        )
        private val KEY_POLICY = stringPreferencesKey("policy_v1")
        private val KEY_ITEMS = stringPreferencesKey("items_v1")
        private val KEY_PAUSED = booleanPreferencesKey("paused_v1")
        private val KEY_DAILY_SUPPRESSED = booleanPreferencesKey("daily_auto_arm_suppressed_v1")
        /** 已消费但尚未完成写回的条目，用于进程重启恢复。 */
        private val KEY_IN_FLIGHT = stringPreferencesKey("in_flight_v1")
        /** 恢复任务至少延后一分钟，避免冷启动后立即重复执行。 */
        internal const val IN_FLIGHT_RECOVERY_DELAY_MS = 60_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val json = JsonUtils.common
    private var inFlightItems = emptyList<RegularCountdownItem>()
    /** 后续开始和对账等待先前清空落盘，避免异步清空反过来覆盖新的装弹。 */
    @Volatile private var clearJob: Job? = null
    /** 用户明确清空后持续抑制每日自动补挂，直到显式开始或编辑每日时间。 */
    @Volatile var dailyAutoArmSuppressed: Boolean = false
        private set

    private val _policy = MutableStateFlow(RegularSchedulePolicy())
    val policy: StateFlow<RegularSchedulePolicy> = _policy.asStateFlow()

    private val _items = MutableStateFlow<List<RegularCountdownItem>>(emptyList())
    val items: StateFlow<List<RegularCountdownItem>> = _items.asStateFlow()

    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    private val _paused = MutableStateFlow(false)

    /** 定期除草是否处于用户手动暂停态；暂停期间计时器继续走时但归零后不触发。 */
    val isPaused: StateFlow<Boolean> = _paused.asStateFlow()

    /** 是否存在至少一条活跃倒计时任务；为 true 时锁定原「定时」模块并暂停旧定时闹钟。 */
    val hasActiveCountdowns: StateFlow<Boolean> = _items
        .map { it.isNotEmpty() }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** 倒计时列表变更后通知调度器刷新闹钟与互斥状态（避免 Koin 循环依赖，由应用启动注册）。 */
    @Volatile
    var onItemsChanged: ((List<RegularCountdownItem>) -> Unit)? = null

    /** 策略时间变化后重挂独立切换闹钟，不依赖倒计时任务是否启用。 */
    @Volatile var onPolicyChanged: (() -> Unit)? = null

    /** 暂停状态变更后通知调度器撤掉或重挂闹钟（并在恢复时立即触发已归零任务）。 */
    @Volatile
    var onPauseChanged: ((Boolean, List<RegularCountdownItem>) -> Unit)? = null

    /** 当前正由 [RegularCountdownExecutor] 触发执行的基建倒计时条目（仅内存态）。 */
    @Volatile
    var activeInfrastTrigger: RegularCountdownItem? = null

    /** 消费倒计时至引擎启动之间也保留所属档案，防止配置短暂解锁。 */
    private val _executingItem = MutableStateFlow<RegularCountdownItem?>(null)
    val executingItem: StateFlow<RegularCountdownItem?> = _executingItem.asStateFlow()

    fun setExecutingItem(item: RegularCountdownItem?) { _executingItem.value = item }

    /** 理智定时执行中临时放行作战参数，普通启动只挂定时。 */
    @Volatile var isCountdownExecuting: Boolean = false
    /** 本轮定期单模块执行期间是否收到过 TaskChainError，避免 AllTasksCompleted 置回 IDLE 后误判成功。 */
    @Volatile var currentRunHadTaskError: Boolean = false

    @Volatile var activeFightTrigger: RegularCountdownItem? = null

    /** 当前正由 [RegularCountdownExecutor] 触发执行的每日定时（信用收支/领取奖励）条目。 */
    @Volatile var activeDailyTrigger: RegularCountdownItem? = null

    /** 肉鸽仅在本进程实际执行时置位；抢占标记跨停止回调保留。 */
    @Volatile var isRegularRoguelikeRunning: Boolean = false
    @Volatile var resumeRoguelikeAfterPreempt: Boolean = false
    /** 实际肉鸽节点所属档案，抢占期间保留，不能随界面切档漂移。 */
    @Volatile var regularRoguelikeProfileId: String? = null

    init {
        scope.launch { loadFromDisk() }
    }

    /** 等待磁盘数据首次加载完成，供闹钟冷启动与开机重排调用。 */
    suspend fun awaitLoaded() {
        _isLoaded.first { it }
    }

    /** 更新定期除草「开始唤醒」下方的默认定时触发策略。 */
    fun updatePolicy(transform: (RegularSchedulePolicy) -> RegularSchedulePolicy) {
        scope.launch {
            awaitLoaded()
            mutex.withLock {
                val updated = transform(_policy.value)
                if (updated == _policy.value) return@withLock
                _policy.value = updated
                persistPolicy(updated)
            }
            onPolicyChanged?.invoke()
        }
    }

    /** 到点或冷启动时补齐最近一次切换，手动改选不会被相同事件覆盖。 */
    suspend fun refreshCloseGameSchedule(nowMs: Long = System.currentTimeMillis()): RegularSchedulePolicy {
        awaitLoaded()
        return mutex.withLock {
            val current = _policy.value
            val zone = java.time.ZoneId.systemDefault()
            val event = current.closeGameBoundaries(nowMs, zone).lastOrNull { it.first <= nowMs }
                ?: return@withLock current
            val key = "$zone:${event.first}:${event.second}"
            if (current.closeGameAppliedBoundary == key) return@withLock current
            val updated = current.copy(closeGameAfterTask = event.second, closeGameAppliedBoundary = key)
            persistPolicy(updated)
            _policy.value = updated
            recordCloseGameSwitch(nowMs, updated)
            updated
        }
    }

    /** 保留有界的正式包切换证据，便于核对实际投递延迟与开关状态。 */
    private fun recordCloseGameSwitch(now: Long, policy: RegularSchedulePolicy) {
        runCatching {
            val file = File(context.getExternalFilesDir(null) ?: context.filesDir,
                "Maa/debug/regular_close_game.log")
            file.parentFile?.mkdirs()
            if (file.length() > 65_536L) file.writeText("")
            file.appendText("actual=$now boundary=${policy.closeGameAppliedBoundary} checked=${policy.closeGameAfterTask}\n")
        }.onFailure { Timber.w(it, "记录关闭游戏切换证据失败") }
    }

    /**
     * 整体替换指定模块的倒计时列表（例如公招结束后重新扫描四栏位结果）。
     * 其他模块的倒计时条目保持原样不受影响。
     */
    suspend fun replaceModuleItems(
        module: RegularCountdownModule,
        newModuleItems: List<RegularCountdownItem>,
        profileId: String? = null,
    ) {
        awaitLoaded()
        val snapshot = mutex.withLock {
            // 用户清空后拒绝旧公招回调复活队列；显式开始会先解除抑制。
            if (module == RegularCountdownModule.RECRUIT && dailyAutoArmSuppressed) return
            val merged = (_items.value.filterNot { it.module == module && (profileId == null || it.belongsToProfile(profileId)) } + newModuleItems)
                .sortedBy { it.triggerAtMs }
            _items.value = merged
            persistItems(merged)
            merged
        }
        Timber.i("定期除草更新倒计时 module=%s count=%d total=%d", module, newModuleItems.size, snapshot.size)
        onItemsChanged?.invoke(snapshot)
    }

    /** 仅给已运行档案补公招兜底；锁内重查配置与在途状态，绝不刷新已有倒计时。 */
    suspend fun reconcileRecruit(
        profileId: String, nowMs: Long, started: Boolean = false, enabled: () -> Boolean,
    ) {
        awaitLoaded()
        clearJob?.join()
        val snapshot = mutex.withLock {
            val current = _items.value
            val owned = current.filter { it.belongsToProfile(profileId) }
            val inFlight = inFlightItems.filter { it.belongsToProfile(profileId) }
            val recruitEnabled = enabled()
            val active = started || (owned + inFlight).any { !it.isDailySchedule() }
            val next = when {
                !recruitEnabled -> current.filterNot { it.belongsToProfile(profileId) && it.isRecruitRefreshFallback() }
                dailyAutoArmSuppressed || !active -> return@withLock null
                (owned + inFlight).any { it.module == RegularCountdownModule.RECRUIT } -> return@withLock null
                else -> current + buildRecruitRefreshFallbackItem(nowMs, profileId)
            }.sortedBy { it.triggerAtMs }
            if (next == current) return@withLock null
            _items.value = next
            persistItems(next)
            // 正式包也留有界证据，区分冷启动补挂、执行后补挂与取消勾选。
            runCatching {
                val file = File(context.getExternalFilesDir(null) ?: context.filesDir, "Maa/debug/regular_recruit.log")
                file.parentFile?.mkdirs()
                if (file.length() > 65_536L) file.writeText("")
                file.appendText("actual=$nowMs profile=$profileId enabled=$recruitEnabled started=$started fallback=${next.firstOrNull { it.belongsToProfile(profileId) && it.isRecruitRefreshFallback() }?.triggerAtMs}\n")
            }.onFailure { Timber.w(it, "记录公招兜底对账失败") }
            next
        } ?: return
        onItemsChanged?.invoke(snapshot)
    }

    /** 清除指定模块中已到期（<= thresholdMs）的倒计时条目，避免重复触发。 */
    suspend fun pruneExpired(module: RegularCountdownModule, thresholdMs: Long) {
        awaitLoaded()
        val snapshot = mutex.withLock {
            val remaining = _items.value.filterNot { it.module == module && it.triggerAtMs <= thresholdMs }
            if (remaining.size == _items.value.size) return
            _items.value = remaining
            persistItems(remaining)
            remaining
        }
        onItemsChanged?.invoke(snapshot)
    }

    /** 消费本轮真正执行的条目，保留同模块其他时间点，防止双时刻相互吞掉。 */
    suspend fun removeItems(ids: Set<String>, profileId: String? = null) {
        awaitLoaded()
        val snapshot = mutex.withLock {
            val remaining = _items.value.filterNot { it.id in ids && (profileId == null || it.profileId == profileId) }
            _items.value = remaining
            persistItems(remaining)
            remaining
        }
        onItemsChanged?.invoke(snapshot)
    }

    /** 原子迁移本轮消费条目，进程退出后仍可恢复尚未完成的任务。 */
    suspend fun consumeToInFlight(ids: Set<String>, profileId: String? = null, expected: RegularCountdownItem? = null): Boolean {
        awaitLoaded()
        clearJob?.join()
        val remaining = mutex.withLock {
            if (expected != null && expected !in _items.value) return false
            val (consumed, remaining) = _items.value.partition {
                it.id in ids && (profileId == null || it.profileId == profileId)
            }
            _items.value = remaining
            inFlightItems = consumed
            persistCountdownState()
            remaining
        }
        onItemsChanged?.invoke(remaining)
        return true
    }

    /** 回调或重试条目落盘后清除执行中快照，避免重启重复恢复。 */
    suspend fun clearInFlight() {
        awaitLoaded()
        mutex.withLock {
            inFlightItems = emptyList()
            context.regularStore.edit { it.remove(KEY_IN_FLIGHT) }
        }
    }

    /** 锁内读取最新配置并原子对账；执行中槽位只保留恢复快照，不重复装入队列。 */
    suspend fun reconcileDaily(
        profileId: String, forceRecompute: Boolean = false, resume: Boolean = false,
        desiredItems: () -> List<RegularCountdownItem>,
    ) {
        awaitLoaded()
        clearJob?.join()
        val changed = mutex.withLock {
            if (resume) dailyAutoArmSuppressed = false
            val desired = if (dailyAutoArmSuppressed) emptyList() else desiredItems()
            val oldInFlight = inFlightItems
            inFlightItems = inFlightItems.filterNot { old ->
                old.isDailySchedule() && old.belongsToProfile(profileId) &&
                    (forceRecompute || desired.none { it.id == old.id && RegularDailySchedule.matches(old, it) })
            }
            val current = _items.value.filter { it.isDailySchedule() && it.belongsToProfile(profileId) }
            val active = inFlightItems.filter { it.isDailySchedule() && it.belongsToProfile(profileId) }
            val planned = RegularDailySchedule.reconcileItems(current + active, desired, forceRecompute)
            val merged = (_items.value.filterNot { it in current } +
                planned.filterNot { next -> active.any { it.id == next.id } }).sortedBy { it.triggerAtMs }
            if (merged == _items.value && oldInFlight == inFlightItems && !resume) return@withLock false
            _items.value = merged
            persistCountdownState()
            Timber.i("每日定时对账 profile=%s slots=%d suppressed=%s", profileId, planned.size, dailyAutoArmSuppressed)
            true
        }
        if (changed) onItemsChanged?.invoke(_items.value)
    }

    /** 仅尚未取消的在途槽位可写回；新配置已经排入的槽位优先于旧执行结果。 */
    suspend fun finishDaily(item: RegularCountdownItem, replacement: () -> RegularCountdownItem?) {
        awaitLoaded()
        clearJob?.join()
        val changed = mutex.withLock {
            if (dailyAutoArmSuppressed || item !in inFlightItems) return@withLock false
            val next = replacement() ?: return@withLock false
            if (_items.value.any { it.id == item.id && it.belongsToProfile(item.profileId) }) return@withLock false
            _items.value = (_items.value + next).sortedBy { it.triggerAtMs }
            inFlightItems = inFlightItems.filterNot { it == item }
            persistCountdownState()
            true
        }
        if (changed) onItemsChanged?.invoke(_items.value)
    }

    /** 同一事务保存排队、在途与抑制状态，避免清空后恢复旧任务。 */
    private suspend fun persistCountdownState() {
        context.regularStore.edit {
            it[KEY_ITEMS] = json.encodeToString(_items.value)
            it[KEY_IN_FLIGHT] = json.encodeToString(inFlightItems)
            it[KEY_DAILY_SUPPRESSED] = dailyAutoArmSuppressed
            it[KEY_PAUSED] = _paused.value
        }
    }

    /** 按配置档与 id 增量更新，避免不同档案的同名定时互相覆盖。 */
    suspend fun upsertItems(newItems: List<RegularCountdownItem>) {
        if (newItems.isEmpty()) return
        awaitLoaded()
        val replaceIds = newItems.mapTo(HashSet()) { it.profileId to it.id }
        val snapshot = mutex.withLock {
            // 旧条目没有来源档案；首次同名写回时以明确档案替代兼容占位，避免重复触发。
            val merged = (_items.value.filterNot { old -> (old.profileId to old.id) in replaceIds ||
                ((old.profileId.isBlank() || old.profileId == "default") && newItems.any { it.id == old.id }) } + newItems)
                .sortedBy { it.triggerAtMs }
            _items.value = merged
            persistItems(merged)
            merged
        }
        Timber.i("定期除草增量更新倒计时 count=%d total=%d", newItems.size, snapshot.size)
        onItemsChanged?.invoke(snapshot)
    }

    /** 按 actionType 清理指定模块下的特定子类型条目（例如换班全部完成后清理旧 SHIFT_BACK）。 */
    suspend fun replaceModuleActionItems(
        module: RegularCountdownModule,
        actionType: String,
        newItems: List<RegularCountdownItem>,
        profileId: String? = null,
    ) {
        awaitLoaded()
        val snapshot = mutex.withLock {
            val remaining = _items.value.filterNot { it.module == module && it.actionType == actionType &&
                (profileId == null || it.belongsToProfile(profileId)) }
            val merged = (remaining + newItems).sortedBy { it.triggerAtMs }
            _items.value = merged
            persistItems(merged)
            merged
        }
        onItemsChanged?.invoke(snapshot)
    }

    /** 仅当用户取消勾选「定时换班」时清理基建换班相关活跃倒计时（保留收菜、菲亚与礼尚往来条目）。 */
    fun clearInfrastShiftCountdowns(profileId: String? = null) {
        clearInfrastCountdownsByType(setOf("SHIFT_OUT", "SHIFT_BACK", "SHIFT_BACK_RESCAN"), profileId)
    }

    /** 仅当用户取消勾选定期除草「礼尚往来」时清理礼尚往来相关活跃倒计时。 */
    fun clearInfrastClueCountdowns(profileId: String? = null) {
        clearInfrastCountdownsByType(setOf("CLUE_POLL", "CLUE_EXCHANGE"), profileId)
    }

    /** 仅当用户取消勾选定期除草「二队换班」时清理二队换班活跃倒计时。 */
    fun clearInfrastSecondaryShiftCountdowns(profileId: String? = null) {
        clearInfrastCountdownsByType(setOf("SECONDARY_SHIFT"), profileId)
    }

    /** 仅移除指定基建子类型，保留其他模块和其他时刻。 */
    private fun clearInfrastCountdownsByType(types: Set<String>, profileId: String?) {
        scope.launch {
            awaitLoaded()
            val snapshot = mutex.withLock {
                val remaining = _items.value.filterNot {
                    it.module == RegularCountdownModule.INFRAST && it.actionType in types &&
                        (profileId == null || it.belongsToProfile(profileId))
                }
                if (remaining.size == _items.value.size) return@withLock null
                _items.value = remaining
                persistItems(remaining)
                remaining
            } ?: return@launch
            onItemsChanged?.invoke(snapshot)
        }
    }

    /** 清空指定档案的模块倒计时；不传档案时保留旧接口的全局清理语义。 */
    fun clearModule(module: RegularCountdownModule, profileId: String? = null) {
        scope.launch { replaceModuleItems(module, emptyList(), profileId) }
    }

    /** 切换定期除草暂停状态；暂停后不触发到期任务，恢复时通知调度器立即排队执行已归零任务。 */
    fun setPaused(paused: Boolean) {
        scope.launch { setPausedAndAwait(paused) }
    }

    /** 手动开始必须等待暂停态真正落盘后再同步闹钟。 */
    suspend fun setPausedAndAwait(paused: Boolean) {
        awaitLoaded()
        clearJob?.join()
        val snapshot = mutex.withLock {
            if (_paused.value == paused) return@withLock null
            _paused.value = paused
            persistPaused(paused)
            _items.value
        } ?: return
        Timber.i("定期除草暂停状态变更 paused=%s count=%d", paused, snapshot.size)
        onPauseChanged?.invoke(paused, snapshot)
    }

    /** 判断是否存在距当前时间 <= windowMs 即将触发的定期除草倒计时（暂停态下视为无即将触发）。 */
    fun hasTaskStartingWithin(
        windowMs: Long = 2 * 60_000L,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = !_paused.value && isAnyRegularCountdownWithin(_items.value, windowMs, nowMs)

    /** 清空倒计时、暂停态及执行中快照，防止手动清空后重启复活旧任务。 */
    fun clearAll() {
        isRegularRoguelikeRunning = false
        regularRoguelikeProfileId = null
        resumeRoguelikeAfterPreempt = false
        val previousClear = clearJob
        clearJob = scope.launch {
            previousClear?.join()
            awaitLoaded()
            val snapshot: List<RegularCountdownItem> = mutex.withLock {
                _items.value = emptyList()
                inFlightItems = emptyList()
                dailyAutoArmSuppressed = true
                _paused.value = false
                persistCountdownState()
                emptyList()
            }
            onItemsChanged?.invoke(snapshot)
        }
    }

    /** 首次加载时先恢复未完成条目并落盘，再放行写入，避免默认状态覆盖磁盘数据。 */
    private suspend fun loadFromDisk() {
        runCatching {
            val prefs = context.regularStore.data.first()
            dailyAutoArmSuppressed = prefs[KEY_DAILY_SUPPRESSED] == true
            prefs[KEY_POLICY]?.let { raw ->
                runCatching { json.decodeFromString<RegularSchedulePolicy>(raw) }
                    .onSuccess { _policy.value = it }
            }
            val loadedItems = prefs[KEY_ITEMS]?.let { raw ->
                runCatching { json.decodeFromString<List<RegularCountdownItem>>(raw) }.getOrNull()
            } ?: emptyList()
            val inFlight = prefs[KEY_IN_FLIGHT]?.let { raw ->
                runCatching { json.decodeFromString<List<RegularCountdownItem>>(raw) }.getOrNull()
            } ?: emptyList()
            if (inFlight.isNotEmpty()) {
                val merged = recoverInFlightItems(loadedItems, inFlight, System.currentTimeMillis())
                _items.value = merged
                context.regularStore.edit {
                    it[KEY_ITEMS] = json.encodeToString(merged)
                    it.remove(KEY_IN_FLIGHT)
                }
                Timber.w("定期除草恢复执行中倒计时 count=%d", merged.size - loadedItems.size)
            } else {
                _items.value = loadedItems.sortedBy { item -> item.triggerAtMs }
            }
            _paused.value = prefs[KEY_PAUSED] == true
        }.onFailure { Timber.w(it, "读取定期除草倒计时配置失败") }
        _isLoaded.value = true
        onItemsChanged?.invoke(_items.value)
    }

    /** 仅更新策略键，不改动已有倒计时。 */
    private suspend fun persistPolicy(value: RegularSchedulePolicy) {
        context.regularStore.edit { it[KEY_POLICY] = json.encodeToString(value) }
    }

    /** 持久化本次锁内合并后的完整条目列表。 */
    private suspend fun persistItems(list: List<RegularCountdownItem>) {
        context.regularStore.edit { it[KEY_ITEMS] = json.encodeToString(list) }
    }

    /** 独立保存暂停标记，不修改条目的绝对触发时间。 */
    private suspend fun persistPaused(paused: Boolean) {
        context.regularStore.edit { it[KEY_PAUSED] = paused }
    }
}

/** 纯函数判断倒计时列表中是否存在距今 <= windowMs 即将启动的任务。 */
fun isAnyRegularCountdownWithin(
    items: List<RegularCountdownItem>,
    windowMs: Long = 2 * 60_000L,
    nowMs: Long = System.currentTimeMillis(),
): Boolean = items.any { it.triggerAtMs - nowMs <= windowMs }

/** 恢复未补写的执行中条目并延后触发，同归属同编号的回调新数据优先保留。 */
internal fun recoverInFlightItems(
    items: List<RegularCountdownItem>,
    inFlight: List<RegularCountdownItem>,
    nowMs: Long,
): List<RegularCountdownItem> {
    if (inFlight.isEmpty()) return items.sortedBy { it.triggerAtMs }
    val missing = inFlight.filterNot { f ->
        items.any { existing -> existing.id == f.id && (existing.profileId == f.profileId ||
            existing.belongsToProfile(f.profileId) || f.belongsToProfile(existing.profileId)) }
    }.map { it.copy(triggerAtMs = maxOf(it.triggerAtMs, nowMs + RegularCountdownStore.IN_FLIGHT_RECOVERY_DELAY_MS)) }
    return (items + missing).sortedBy { it.triggerAtMs }
}
