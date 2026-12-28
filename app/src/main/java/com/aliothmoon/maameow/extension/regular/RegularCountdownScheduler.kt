package com.aliothmoon.maameow.extension.regular

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.schedule.data.ScheduleStrategyRepository
import com.aliothmoon.maameow.schedule.service.ScheduleAlarmManager
import com.aliothmoon.maameow.schedule.service.ScheduleExecutionService
import com.aliothmoon.maameow.schedule.service.mainActivityPendingIntent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.time.Instant
import java.time.ZoneId

/**
 * 定期除草独立的倒计时闹钟调度器。
 * 提取自原定时模块的执行时间闹钟机制，但不设置星期几，只按最近一条倒计时的绝对时间戳一次性触发；
 * 同时维护「定期除草」与原「定时」模块的双向闹钟互斥。
 */
class RegularCountdownScheduler(
    private val context: Context,
    private val store: RegularCountdownStore,
    private val legacyAlarmManager: ScheduleAlarmManager,
    private val legacyRepository: ScheduleStrategyRepository,
    private val regularChainState: TaskChainState,
) {
    companion object {
        val ACTION_REGULAR_COUNTDOWN_TRIGGER =
            "${BuildConfig.APPLICATION_ID}.REGULAR_COUNTDOWN_TRIGGER"
        const val ACTION_REGULAR_RESUME_IDLE_ROGUELIKE =
            "${BuildConfig.APPLICATION_ID}.REGULAR_RESUME_IDLE_ROGUELIKE"
        const val EXTRA_REGULAR_MODULE = "regular_module"
        const val EXTRA_REGULAR_TRIGGER_AT = "regular_trigger_at"
        private const val REQUEST_CODE = 0x524547 // 定期闹钟独立请求码
    }

    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val showIntent: PendingIntent by lazy { mainActivityPendingIntent(context) }
    @Volatile private var handoffRetryAtMs = 0L

    init {
        store.onPolicyChanged = { syncAsync() }
        store.onItemsChanged = { syncAsync() }
        store.onPauseChanged = { paused, _ -> onPauseStateChanged(paused) }
    }

    /** 供开机广播或设置变更后主动重排定期除草倒计时与原定时互斥状态。 */
    fun syncAsync() {
        scope.launch { sync() }
    }

    /** 等待加载并串行读取最新快照；旧通知不携带状态，避免异步重排回滚新状态。 */
    suspend fun sync(forceRecompute: Boolean = false, resumeDailyProfileId: String? = null) = syncMutex.withLock {
        store.awaitLoaded()
        syncRegularRecruitFallback(store, regularChainState)
        RegularDailySchedule.sync(store, regularChainState, forceRecompute, resumeDailyProfileId)
        RegularCloseGameReceiver.sync(context, store)
        syncInternal()
    }

    /** 一次性交接失败后保留原到期时间，仅将系统唤醒延后一分钟，防止两秒重试风暴。 */
    fun retryHandoff() {
        handoffRetryAtMs = System.currentTimeMillis() + 60_000L
        registerAlarm(store.items.value.firstOrNull()?.module ?: RegularCountdownModule.RECRUIT, handoffRetryAtMs)
        syncAsync()
    }

    /** 暂停只撤闹钟不改绝对时间；恢复时由执行器按权重排空积压。 */
    private fun onPauseStateChanged(paused: Boolean) {
        scope.launch {
            sync()
            if (paused || store.isPaused.value || store.isCountdownExecuting) return@launch
            val due = RegularPriorityPolicy.nextDue(store.items.value, System.currentTimeMillis())
            if (due != null) triggerImmediateDue(due)
            else if (store.items.value.isNotEmpty()) triggerIdleRoguelikeResume()
        }
    }

    /** 无到期高优条目时，由执行器串行检查是否需要补启已勾选的肉鸽。 */
    private fun triggerIdleRoguelikeResume() {
        val intent = Intent(context, ScheduleExecutionService::class.java).apply {
            action = ACTION_REGULAR_RESUME_IDLE_ROGUELIKE
        }
        runCatching { ContextCompat.startForegroundService(context, intent) }
            .onFailure { Timber.e(it, "定期除草恢复后拉起空闲肉鸽检查失败") }
    }

    /** 恢复执行时若已有倒计时归零，直接拉起前台服务执行最早到期模块。 */
    private fun triggerImmediateDue(due: RegularCountdownItem) {
        Timber.i("定期除草恢复后立即执行已到期任务 module=%s triggerAt=%d", due.module, due.triggerAtMs)
        val serviceIntent = Intent(context, ScheduleExecutionService::class.java).apply {
            action = ACTION_REGULAR_COUNTDOWN_TRIGGER
            putExtra(EXTRA_REGULAR_MODULE, due.module.name)
            putExtra(EXTRA_REGULAR_TRIGGER_AT, due.triggerAtMs)
        }
        runCatching { ContextCompat.startForegroundService(context, serviceIntent) }
            .onFailure { Timber.e(it, "定期除草恢复后拉起前台服务失败") }
    }

    /**
     * 核心同步逻辑：
     * - 若定期除草存在活跃倒计时：取消原「定时」模块全部闹钟，仅挂上定期除草最近一条倒计时闹钟；
     * - 若定期除草无倒计时：取消定期除草闹钟，并恢复原「定时」模块所有已启用策略的闹钟。
     */
    private suspend fun syncInternal() {
        if (store.isCountdownExecuting) return
        val current = store.items.value
        val next = RegularPriorityPolicy.nextDue(current, System.currentTimeMillis())
            ?: current.minByOrNull { it.triggerAtMs }
        if (next == null) {
            cancelAlarm()
            runCatching { legacyAlarmManager.rescheduleAll(legacyRepository.getAll()) }
                .onFailure { Timber.w(it, "定期除草清空后恢复原定时闹钟失败") }
            return
        }
        // 互斥：定期除草有倒计时任务时暂停原「定时」模块的全部闹钟
        runCatching {
            legacyRepository.getAll().forEach { legacyAlarmManager.cancel(it.id) }
        }.onFailure { Timber.w(it, "暂停原定时模块闹钟失败") }

        if (store.isPaused.value) {
            cancelAlarm()
            Timber.i("定期除草已暂停，暂不挂载闹钟")
            return
        }

        val now = System.currentTimeMillis()
        val triggerAt = maxOf(next.triggerAtMs, now + 2_000L, handoffRetryAtMs)
        registerAlarm(next.module, triggerAt)
    }

    /** 注册一次性精确闹钟，到点后广播给 [RegularCountdownReceiver]。 */
    fun registerAlarm(module: RegularCountdownModule, triggerAtMs: Long): Boolean {
        if (!canScheduleExact()) {
            Timber.w("定期除草倒计时闹钟未注册：缺少精确闹钟权限")
            return false
        }
        val pi = buildPendingIntent(module, triggerAtMs)
        return try {
            if (legacyAlarmManager.useAlarmClock) {
                val info = AlarmManager.AlarmClockInfo(triggerAtMs, showIntent)
                alarmManager.setAlarmClock(info, pi)
            } else {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }
            val localTime = Instant.ofEpochMilli(triggerAtMs).atZone(ZoneId.systemDefault())
            Timber.i("定期除草已注册倒计时闹钟 module=%s triggerAt=%s", module, localTime)
            true
        } catch (e: SecurityException) {
            Timber.w(e, "定期除草注册精确闹钟被系统拒绝")
            false
        }
    }

    /** 取消当前挂载的定期除草倒计时闹钟。 */
    fun cancelAlarm() {
        val intent = Intent(context, RegularCountdownReceiver::class.java).apply {
            action = ACTION_REGULAR_COUNTDOWN_TRIGGER
        }
        val pi = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return
        alarmManager.cancel(pi)
        pi.cancel()
        Timber.i("已取消定期除草倒计时闹钟")
    }

    /** 所有模块共用单个闹钟身份，更新 extras 即替换最近一次触发。 */
    private fun buildPendingIntent(module: RegularCountdownModule, triggerAtMs: Long): PendingIntent {
        val intent = Intent(context, RegularCountdownReceiver::class.java).apply {
            action = ACTION_REGULAR_COUNTDOWN_TRIGGER
            putExtra(EXTRA_REGULAR_MODULE, module.name)
            putExtra(EXTRA_REGULAR_TRIGGER_AT, triggerAtMs)
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Android 12 起先检查精确闹钟授权，缺权限时保留持久化条目。 */
    private fun canScheduleExact(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
}
