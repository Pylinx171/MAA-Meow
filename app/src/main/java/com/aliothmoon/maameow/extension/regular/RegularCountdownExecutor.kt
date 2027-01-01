package com.aliothmoon.maameow.extension.regular

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.AwardConfig
import com.aliothmoon.maameow.data.model.FightConfig
import com.aliothmoon.maameow.data.model.MallConfig
import com.aliothmoon.maameow.data.model.RoguelikeConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.model.RecruitConfig
import com.aliothmoon.maameow.data.model.TaskProfile
import com.aliothmoon.maameow.data.model.TaskChainNode
import com.aliothmoon.maameow.data.model.WakeUpConfig
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.launch.StartTaskChainUseCase
import com.aliothmoon.maameow.domain.models.RunMode
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import com.aliothmoon.maameow.domain.service.RunLaunchSource
import com.aliothmoon.maameow.domain.service.ScreenPowerController
import com.aliothmoon.maameow.domain.service.ScreenSaverController
import com.aliothmoon.maameow.domain.service.WakeUnlockEngine
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.domain.usecase.TaskStartContext
import com.aliothmoon.maameow.domain.usecase.TaskStartMode
import com.aliothmoon.maameow.schedule.service.ScheduleExecutionService
import com.aliothmoon.maameow.schedule.service.ScheduleWakeLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import timber.log.Timber

/** 接收定期除草倒计时闹钟广播，拉起前台服务交由 [RegularCountdownExecutor] 执行。 */
class RegularCountdownReceiver : BroadcastReceiver() {
    /** 仅转交本应用倒计时广播；短唤醒锁覆盖广播到前台服务的交接窗口。 */
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != RegularCountdownScheduler.ACTION_REGULAR_COUNTDOWN_TRIGGER) return
        val moduleName = intent.getStringExtra(RegularCountdownScheduler.EXTRA_REGULAR_MODULE) ?: return
        val triggerAt = intent.getLongExtra(RegularCountdownScheduler.EXTRA_REGULAR_TRIGGER_AT, 0L)
        Timber.i("收到定期除草倒计时闹钟 module=%s triggerAt=%d", moduleName, triggerAt)

        val serviceIntent = Intent(context, ScheduleExecutionService::class.java).apply {
            action = RegularCountdownScheduler.ACTION_REGULAR_COUNTDOWN_TRIGGER
            putExtra(RegularCountdownScheduler.EXTRA_REGULAR_MODULE, moduleName)
            putExtra(RegularCountdownScheduler.EXTRA_REGULAR_TRIGGER_AT, triggerAt)
        }
        val handoffLock = ScheduleWakeLock.acquire(context, 10_000L)
        runCatching { ContextCompat.startForegroundService(context, serviceIntent) }
            .onFailure {
                Timber.e(it, "拉起定期除草倒计时前台服务失败")
                ScheduleWakeLock.release(handoffLock)
                org.koin.core.context.GlobalContext.get().get<RegularCountdownScheduler>().retryHandoff()
            }
    }
}

/**
 * 定期除草独立倒计时执行器：
 * 1. 只构建并运行对应单个模块的任务（如「开始唤醒 + 自动公招」），绝不触发整条任务链；
 * 2. 独立落实「开始唤醒」下的默认触发策略（触发时 / 运行期间 / 结束后）；
 * 3. 同模块内实行「2 分钟单次等待 / 4 分钟累计上限」合批续跑，超时或无续跑时统一执行结束后策略。
 */
class RegularCountdownExecutor(
    private val regularChainState: TaskChainState,
    private val store: RegularCountdownStore,
    private val scheduler: RegularCountdownScheduler,
    private val startTaskChain: StartTaskChainUseCase,
    private val compositionService: MaaCompositionService,
    private val appSettings: AppSettingsManager,
    private val screenSaver: ScreenSaverController,
    private val screenPower: ScreenPowerController,
    private val wakeUnlockEngine: WakeUnlockEngine,
    private val wakeCredentials: com.aliothmoon.maameow.domain.service.WakeCredentialSource,
    private val launchMainIntent: () -> Intent,
    private val screenInteractive: () -> Boolean,
    private val keyguardLocked: () -> Boolean,
    private val terminateApp: suspend (sleep: Boolean) -> Unit,
    private val context: Context,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val waitMillis: suspend (Long) -> Unit = { delay(it) },
) {
    private val executionMutex = Mutex()

    companion object {
        private const val TASK_ERROR_RETRY_DELAY_MS = 5 * 60_000L
    }

    /** 触发前忙碌检查结果：区分跳过、普通抢占与抢占定期肉鸽。 */
    private enum class BusyAction { PROCEED, SKIP, PREEMPTED_ROGUELIKE }

    /** 串行消费到期任务；闹钟重复投递时重新检查时间，避免提前执行未来条目。 */
    suspend fun execute(module: RegularCountdownModule, triggeredAtMs: Long) = executionMutex.withLock {
        Timber.i("定期倒计时执行 module=%s triggerAt=%d", module, triggeredAtMs)
        try {
            executeBatch()
        } finally {
            // 忙碌、解锁失败等提前退出也要重新挂闹钟，保留尚未消费的任务。
            scheduler.syncAsync()
        }
    }

    /** 恢复暂停后仅在空闲且仍有倒计时时补启肉鸽，到期高优任务始终先执行。 */
    suspend fun resumeIdleRoguelikeAfterUnpause() = executionMutex.withLock {
        try {
            store.awaitLoaded()
            regularChainState.isLoaded.first { it }
            if (store.isPaused.value || store.items.value.isEmpty()) return@withLock
            if (RegularPriorityPolicy.nextDue(store.items.value, nowMillis() + 1_000L) != null) {
                executeBatch()
                return@withLock
            }
            if (compositionService.state.value !in setOf(MaaExecutionState.IDLE, MaaExecutionState.ERROR)) return@withLock
            val targetProfileId = store.regularRoguelikeProfileId?.takeIf { it.isNotBlank() }
                ?: store.items.value.firstOrNull()?.profileId ?: regularChainState.profileId.value
            val profile = profileFor(targetProfileId) ?: return@withLock
            if (profile.chain.none { it.enabled && it.config is RoguelikeConfig }) return@withLock
            val wasAwake = screenInteractive() && !keyguardLocked()
            if (!wakeAndUnlockIfNeeded(store.policy.value, wasAwake)) return@withLock
            resumeRoguelikeIfNeeded(targetProfileId)
        } finally {
            // 提前退出、启动失败与取消均重新同步闹钟，不移动原倒计时。
            scheduler.syncAsync()
        }
    }

    /** 同一轮仅消费到期模块；暂停不移动条目时间，恢复后仍按权重处理。 */
    private suspend fun executeBatch() {
        store.awaitLoaded()
        regularChainState.isLoaded.first { it }
        if (store.isPaused.value) return
        val first = RegularPriorityPolicy.nextDue(store.items.value, nowMillis() + 1_000L)
            ?: return
        val policy = store.policy.value
        val busyAction = handleBusyBeforeTrigger(policy, first.module)
        if (busyAction == BusyAction.SKIP) return
        val wasAwake = screenInteractive() && !keyguardLocked()
        if (!wakeAndUnlockIfNeeded(policy, wasAwake)) return
        var saver = false
        store.isCountdownExecuting = true
        try {
            saver = engageDuringRunPolicy(policy, !wasAwake)
            if (busyAction == BusyAction.PREEMPTED_ROGUELIKE) {
                exitRoguelikeToHomeOrFallback(first.profileId)
            }
            var next: RegularCountdownItem? = first
            var lastClientType: String? = null
            var lastProfileId: String? = null
            while (next != null && !store.isPaused.value) {
                lastProfileId = next.profileId
                lastClientType = profileFor(next.profileId)?.chain
                    ?.firstNotNullOfOrNull { (it.config as? WakeUpConfig)?.clientType }
                val succeeded = runDueItem(next)
                // 单模块失败留待重试，不阻断其他已到期模块及原肉鸽续跑。
                if (succeeded) runSameModuleWaitLoop(next.module, next.profileId)
                next = RegularPriorityPolicy.nextDue(store.items.value, nowMillis())
            }
            val resumed = resumeRoguelikeIfNeeded(lastProfileId)
            store.isCountdownExecuting = false
            scheduler.sync()
            if (!resumed) finalizeAfterBatch(policy, wasAwake, saver, lastClientType)
        } finally {
            // 取消同样必须释放执行态与屏保；隐藏失败也不能阻断重排闹钟。
            store.activeInfrastTrigger = null
            store.activeFightTrigger = null
            store.activeDailyTrigger = null
            store.isCountdownExecuting = false
            store.setExecutingItem(null)
            withContext(NonCancellable) {
                if (saver && screenSaver.isShowing()) screenSaver.hide()
            }
        }
    }

    /** 基建单动作、公招合批、理智双时刻各自消费，写回完成前保留可恢复快照。 */
    private suspend fun runDueItem(item: RegularCountdownItem): Boolean {
        store.setExecutingItem(item)
        val profile = profileFor(item.profileId) ?: run { store.removeItems(setOf(item.id), item.profileId); return true }
        val chain = buildSingleModuleChain(item.module, profile.chain)
        if (chain.isEmpty()) { store.removeItems(setOf(item.id), item.profileId); return true }
        store.activeFightTrigger = item.takeIf { it.module == RegularCountdownModule.FIGHT }
        store.activeInfrastTrigger = item.takeIf { it.module == RegularCountdownModule.INFRAST }
        store.activeDailyTrigger = item.takeIf {
            it.module == RegularCountdownModule.MALL || it.module == RegularCountdownModule.AWARD
        }
        val consumed = if (item.module == RegularCountdownModule.RECRUIT) {
            store.items.value.filter { it.module == item.module && it.profileId == item.profileId && it.triggerAtMs <= nowMillis() + 5_000L }
                .mapTo(HashSet()) { it.id }
        } else setOf(item.id)
        val consumedItems = store.items.value.filter { it.profileId == item.profileId && it.id in consumed }
        if (!store.consumeToInFlight(consumed, item.profileId, item.takeIf { it.isDailySchedule() })) return true
        val ok = try {
            if (item.isDailySchedule()) runCurrentDailyItem(item) else runSingleModuleOnce(item.module, profile, chain)
        } catch (failure: Exception) {
            // 参数生成或启动异常不能丢失已消费条目；保留回调已写入的更新值。
            withContext(NonCancellable) {
                if (item.isDailySchedule()) finishDailyItem(item, false, 60_000L)
                else retryConsumedItems(consumedItems, profile.id, 60_000L)
                store.clearInFlight()
            }
            throw failure
        }
        if (item.module == RegularCountdownModule.FIGHT) {
            val cfg = chain.firstNotNullOfOrNull { it.config as? FightConfig }
            if (cfg != null) store.upsertItems(RegularFightSchedule.buildItems(cfg,
                nowMillis(), nowMillis() + 60_000L, profile.id).filter { it.id == item.id })
        } else if (item.isDailySchedule()) {
            finishDailyItem(item, ok)
        } else if (!ok) {
            retryConsumedItems(consumedItems.ifEmpty { listOf(item) }, profile.id, TASK_ERROR_RETRY_DELAY_MS)
        }
        store.clearInFlight()
        if (ok && item.module == RegularCountdownModule.RECRUIT) {
            syncRegularRecruitFallback(store, regularChainState, profile.id, nowMillis())
        }
        store.activeInfrastTrigger = null
        store.activeFightTrigger = null
        store.activeDailyTrigger = null
        return ok
    }

    /** 消费后再次取最新档案，关闭开关或改变时分的槽位不启动。 */
    private suspend fun runCurrentDailyItem(item: RegularCountdownItem): Boolean {
        val profile = profileFor(item.profileId) ?: return true
        if (store.dailyAutoArmSuppressed) return true
        if (RegularDailySchedule.currentItem(item, profile.chain, nowMillis()) == null) return true
        return runSingleModuleOnce(item.module, profile, buildSingleModuleChain(item.module, profile.chain))
    }

    /** 在仓库锁内复查最新配置；取消后的在途记录不允许续挂或重试。 */
    private suspend fun finishDailyItem(item: RegularCountdownItem, succeeded: Boolean, retryDelayMs: Long = TASK_ERROR_RETRY_DELAY_MS) {
        store.finishDaily(item) {
            val profile = profileFor(item.profileId) ?: return@finishDaily null
            val next = RegularDailySchedule.currentItem(item.copy(profileId = profile.id), profile.chain, nowMillis() + 60_000L)
            if (succeeded) next else next?.copy(triggerAtMs = nowMillis() + retryDelayMs)
        }
    }

    /** 非每日模块只补回本轮消费且尚未由回调更新的条目。 */
    private suspend fun retryConsumedItems(items: List<RegularCountdownItem>, profileId: String, delayMs: Long) {
        val existingIds = store.items.value.filter { it.belongsToProfile(profileId) }.mapTo(HashSet()) { it.id }
        store.upsertItems(items.filterNot { it.id in existingIds }
            .map { it.copy(triggerAtMs = nowMillis() + delayMs, profileId = profileId) })
    }

    /** 高优任务排空后重新进入肉鸽；只读取当前仍勾选的配置，不复活用户已取消的任务。 */
    private suspend fun resumeRoguelikeIfNeeded(fallbackProfileId: String? = null): Boolean {
        store.resumeRoguelikeAfterPreempt = false
        if (store.isPaused.value) return false
        val profileId = store.regularRoguelikeProfileId?.takeIf { it.isNotBlank() }
            ?: fallbackProfileId ?: regularChainState.profileId.value
        val profile = profileFor(profileId) ?: return false
        val chain = profile.chain
        val rogue = chain.firstOrNull { it.enabled && it.config is RoguelikeConfig }
        if (rogue == null) return false
        val wake = chain.firstOrNull { it.config is WakeUpConfig }?.copy(enabled = true)
        var started = false
        try {
            val result = startTaskChain(listOfNotNull(wake, rogue).mapIndexed { i, n -> n.copy(order = i) },
                profile.runDurationLimitMinutes,
                TaskStartContext(mode = TaskStartMode.SCHEDULED, profileId = profile.id,
                    launchSource = RunLaunchSource.SCHEDULE), scheduleLabel = regularLabel(R.string.maa_roguelike))
            started = result is StartTaskChainUseCase.Result.Success
        } finally {
            if (!started) store.isRegularRoguelikeRunning = false
        }
        Timber.i("定期除草自动续跑肉鸽 started=%s", started)
        return started
    }

    /** 触发时策略：锁屏待机自动亮屏并输密码/手势解锁；使用中未开启静默启动则拉起界面。 */
    private suspend fun wakeAndUnlockIfNeeded(
        policy: RegularSchedulePolicy,
        wasAwakeAndUnlocked: Boolean,
    ): Boolean {
        if (screenSaver.isShowing()) return true
        val background = appSettings.runMode.value != RunMode.FOREGROUND
        if (wasAwakeAndUnlocked) {
            if (!background || !policy.silentStartWhenInUse) {
                wakeUnlockEngine.wakeAndLaunch(null, launchMainIntent())
            }
            return true
        }
        val (type, credential) = wakeCredentials.current()
        val wake = wakeUnlockEngine.wakeAndLaunch(credential, launchMainIntent())
        Timber.i(
            "定期除草唤醒解锁 type=%s result=%s uiLaunched=%s elapsed=%dms",
            type,
            wake.result,
            wake.uiLaunched,
            wake.elapsedMs,
        )
        if (!wake.result.isSuccess && keyguardLocked()) {
            val trace = runCatching { wakeUnlockEngine.lastTrace() }.getOrNull()
            Timber.w("定期除草锁屏解锁失败，中止本轮执行 trace=%s", trace)
            return false
        }
        return true
    }

    /** 触发时策略：有任务运行时按 forceStart 或肉鸽低优抢占决定是否中止。 */
    private suspend fun handleBusyBeforeTrigger(policy: RegularSchedulePolicy, module: RegularCountdownModule): BusyAction {
        val state = compositionService.state.value
        val busy = state != MaaExecutionState.IDLE && state != MaaExecutionState.ERROR
        if (!busy) return BusyAction.PROCEED
        val preemptRogue = RegularPriorityPolicy.canPreemptRoguelike(store.isRegularRoguelikeRunning, module)
        if (!policy.forceStart && !preemptRogue) {
            Timber.i("定期除草倒计时跳过：当前已有任务在运行且未开启强制启动")
            return BusyAction.SKIP
        }
        if (preemptRogue) {
            store.resumeRoguelikeAfterPreempt = true
            store.isRegularRoguelikeRunning = false
            Timber.i("定期除草肉鸽被定时模块抢占 module=%s", module)
        }
        compositionService.stop()
        compositionService.state.first { it == MaaExecutionState.IDLE || it == MaaExecutionState.ERROR }
        return if (preemptRogue) BusyAction.PREEMPTED_ROGUELIKE else BusyAction.PROCEED
    }

    /** 抢占肉鸽后优先通过 UI 逐级退出至主界面；若卡在战斗或异常弹窗则关闭游戏兜底。 */
    private suspend fun exitRoguelikeToHomeOrFallback(profileId: String) {
        val profile = profileFor(profileId)
        val (clientType, exitTask) = buildExitRoguelikeTask(
            chain = profile?.chain ?: regularChainState.chain.value,
            fallbackClientType = regularChainState.clientType,
        )
        store.currentRunHadTaskError = false
        val startResult = compositionService.start(
            tasks = listOf(exitTask),
            clientType = clientType,
            profileRunDurationLimitMinutes = null,
            profileId = profile?.id,
            launchSource = RunLaunchSource.SCHEDULE,
        )
        val uiExited = if (startResult is MaaCompositionService.StartResult.Success) {
            val endState = compositionService.state.first {
                it == MaaExecutionState.IDLE || it == MaaExecutionState.ERROR
            }
            waitMillis(300L)
            endState == MaaExecutionState.IDLE &&
                !store.currentRunHadTaskError &&
                compositionService.lastStopOrigin != MaaCompositionService.StopOrigin.CALLBACK
        } else false
        if (uiExited) {
            Timber.i("定期除草抢占肉鸽：已通过 UI 安全退回主界面")
            return
        }
        val pkg = com.aliothmoon.maameow.constant.Packages[clientType]
        Timber.w("定期除草抢占肉鸽：UI 退出失败(start=%s)，兜底关闭游戏 pkg=%s", startResult, pkg)
        if (!pkg.isNullOrEmpty()) {
            runCatching { compositionService.closeGame(pkg) }
                .onFailure { Timber.w(it, "定期除草抢占肉鸽兜底关闭游戏失败") }
        }
    }

    /** 运行期间策略：仅在后台模式且待机接管时启用屏保或硬件熄屏。 */
    private suspend fun engageDuringRunPolicy(policy: RegularSchedulePolicy, tookOverIdle: Boolean): Boolean {
        val background = appSettings.runMode.value != RunMode.FOREGROUND
        if (!policy.autoScreenSaver || !background || !tookOverIdle) return false
        return if (policy.hardwareScreenOff) {
            screenPower.powerOff(ScreenPowerController.Origin.SCHEDULE)
            false
        } else {
            screenSaver.show()
        }
    }

    /** 同模块内检查 2 分钟阈值与 4 分钟累计上限，满足则原地等待后直接续跑同一模块。 */
    private suspend fun runSameModuleWaitLoop(
        module: RegularCountdownModule,
        profileId: String,
    ) {
        var accumulatedWaitMs = 0L
        while (!store.isPaused.value) {
            val now = nowMillis()
            val due = RegularPriorityPolicy.nextDue(store.items.value, now)
            if (due != null && (due.module != module || due.profileId != profileId)) break
            val waitMs = RegularWaitPolicy.decideNextWaitMs(store.items.value.filter { it.profileId == profileId }, module, now, accumulatedWaitMs) ?: break
            // 跨模块到期时立即让出；等待期间每秒重查暂停及更高优先级队列。
            var remaining = waitMs
            while (remaining > 0 && !store.isPaused.value) {
                if (RegularPriorityPolicy.nextDue(store.items.value, nowMillis())?.let { it.module != module || it.profileId != profileId } == true) return
                val step = minOf(remaining, 1_000L)
                waitMillis(step)
                remaining -= step
            }
            if (store.isPaused.value) break
            accumulatedWaitMs += waitMs
            val item = store.items.value.filter { it.profileId == profileId && it.module == module && it.triggerAtMs <= nowMillis() + 1_000L }
                .minByOrNull { it.triggerAtMs } ?: break
            if (!runDueItem(item)) break
        }
    }

    /** 启动一次单模块任务并等待其执行完毕落盘最新倒计时。 */
    private suspend fun runSingleModuleOnce(
        module: RegularCountdownModule,
        profile: TaskProfile,
        moduleChain: List<TaskChainNode>,
    ): Boolean {
        store.currentRunHadTaskError = false
        val result = startTaskChain(
            chain = moduleChain,
            profileRunDurationLimitMinutes = profile.runDurationLimitMinutes,
            context = TaskStartContext(
                mode = TaskStartMode.SCHEDULED,
                profileId = profile.id,
                launchSource = RunLaunchSource.SCHEDULE,
            ),
            scheduleLabel = moduleDisplayName(module),
        )
        if (result is StartTaskChainUseCase.Result.SuccessWithoutCore) return true
        if (result !is StartTaskChainUseCase.Result.Success) {
            Timber.w("定期除草单模块任务启动失败: %s", result)
            return false
        }
        val endState = compositionService.state.first {
            it == MaaExecutionState.IDLE || it == MaaExecutionState.ERROR
        }
        waitMillis(400L)
        val stoppedByCallback = compositionService.lastStopOrigin == MaaCompositionService.StopOrigin.CALLBACK
        return endState == MaaExecutionState.IDLE && !store.currentRunHadTaskError && !stoppedByCallback
    }

    /** 空值/default 是旧数据占位；显式档案不存在时拒绝串用当前档案。 */
    private fun profileFor(profileId: String): TaskProfile? {
        val id = profileId.takeUnless { it.isBlank() || it == "default" } ?: regularChainState.profileId.value
        return regularChainState.profiles.value.firstOrNull { it.id == id }
    }

    /** 仅构造「开始唤醒 + 目标模块」的最小独立任务链，绝不附带其他任务。 */
    private fun buildSingleModuleChain(module: RegularCountdownModule, chain: List<TaskChainNode>): List<TaskChainNode> {
        val wakeUp = chain.firstOrNull { it.config is WakeUpConfig }?.copy(enabled = true)
        val target = when (module) {
            RegularCountdownModule.RECRUIT -> chain.firstOrNull { it.enabled && it.config is RecruitConfig }
            RegularCountdownModule.INFRAST -> chain.firstOrNull { it.enabled && it.config is InfrastConfig }
            RegularCountdownModule.FIGHT -> chain.firstOrNull { it.enabled && it.config is FightConfig }
            RegularCountdownModule.MALL -> chain.firstOrNull { it.enabled && it.config is MallConfig }
            RegularCountdownModule.AWARD -> chain.firstOrNull { it.enabled && it.config is AwardConfig }
        } ?: return emptyList()
        return listOfNotNull(wakeUp, target).mapIndexed { idx, node -> node.copy(order = idx) }
    }

    /** 合批真正结束时，按「开始唤醒」中的结束后策略收尾。 */
    private suspend fun finalizeAfterBatch(
        policy: RegularSchedulePolicy,
        wasAwakeAndUnlocked: Boolean,
        saverEngaged: Boolean,
        clientType: String?,
    ) {
        if (saverEngaged && screenSaver.isShowing()) screenSaver.hide()
        val background = appSettings.runMode.value != RunMode.FOREGROUND
        // 批次可能跨过启用或关停时刻，结束时读取最新开关而非启动快照。
        val latestPolicy = store.refreshCloseGameSchedule(nowMillis())
        if (background && latestPolicy.closeGameAfterTask && !appSettings.closeAppOnTaskEnd.value) {
            val pkg = com.aliothmoon.maameow.constant.Packages[clientType.orEmpty()]
            if (!pkg.isNullOrEmpty()) {
                runCatching { compositionService.closeGame(pkg) }
                    .onFailure { Timber.w(it, "定期除草结束后关闭游戏失败") }
            }
        }
        val shouldSleep = policy.autoSleepAfterTask && !(policy.skipAutoSleepIfAwake && wasAwakeAndUnlocked)
        if (policy.exitAppAfterTask) {
            terminateApp(shouldSleep)
        } else if (shouldSleep) {
            runCatching { wakeUnlockEngine.lockAndSleep() }
                .onFailure { Timber.w(it, "定期除草结束后自动熄屏失败") }
        }
    }

    /** 复用三语资源构造定时来源标签，避免系统日志标签流入界面时出现硬编码中文。 */
    private fun regularLabel(taskLabel: Int): String =
        "${context.getString(R.string.panel_log_channel_regular)} · ${context.getString(taskLabel)}"

    /** 定时来源标签保留模块身份，便于会话日志定位触发来源。 */
    private fun moduleDisplayName(module: RegularCountdownModule): String = regularLabel(when (module) {
        RegularCountdownModule.RECRUIT -> R.string.maa_recruit
        RegularCountdownModule.INFRAST -> R.string.maa_infrast
        RegularCountdownModule.FIGHT -> R.string.maa_fight
        RegularCountdownModule.MALL -> R.string.maa_mall
        RegularCountdownModule.AWARD -> R.string.maa_award
    })
}
