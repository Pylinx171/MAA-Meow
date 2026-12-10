package com.aliothmoon.maameow.extension.regular

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.aliothmoon.maameow.data.model.FightConfig
import com.aliothmoon.maameow.data.model.RoguelikeConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.model.RecruitConfig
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import timber.log.Timber

/** 接收定期除草倒计时闹钟广播，拉起前台服务交由 [RegularCountdownExecutor] 执行。 */
class RegularCountdownReceiver : BroadcastReceiver() {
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
) {
    private val executionMutex = Mutex()

    /** 串行消费到期任务；闹钟重复投递时重新检查时间，避免提前执行未来条目。 */
    suspend fun execute(module: RegularCountdownModule, triggeredAtMs: Long) = executionMutex.withLock {
        store.awaitLoaded()
        regularChainState.isLoaded.first { it }
        if (store.isPaused.value) return@withLock
        val first = RegularPriorityPolicy.nextDue(store.items.value, System.currentTimeMillis() + 1_000L)
            ?: return@withLock
        val policy = store.policy.value
        if (!handleBusyBeforeTrigger(policy, first.module)) return@withLock
        val wasAwake = screenInteractive() && !keyguardLocked()
        if (!wakeAndUnlockIfNeeded(policy, wasAwake)) return@withLock
        val saver = engageDuringRunPolicy(policy, !wasAwake)
        store.isCountdownExecuting = true
        try {
            var next: RegularCountdownItem? = first
            while (next != null && !store.isPaused.value) {
                val succeeded = runDueItem(next)
                // 单模块失败留待重试，不阻断其他已到期模块及原肉鸽续跑。
                if (succeeded) runSameModuleWaitLoop(next.module, regularChainState.profileId.value, buildSingleModuleChain(next.module))
                next = RegularPriorityPolicy.nextDue(store.items.value, System.currentTimeMillis())
            }
            if (!resumeRoguelikeIfNeeded()) finalizeAfterBatch(policy, wasAwake, saver)
        } finally {
            store.activeInfrastTrigger = null
            store.activeFightTrigger = null
            if (saver && screenSaver.isShowing()) screenSaver.hide()
            store.isCountdownExecuting = false
            scheduler.syncAsync()
        }
    }

    /** 基建一次只消费一个动作；公招一次扫描全部栏位，理智双时刻各自滚动。 */
    private suspend fun runDueItem(item: RegularCountdownItem): Boolean {
        val chain = buildSingleModuleChain(item.module)
        if (chain.isEmpty()) { store.removeItems(setOf(item.id)); return true }
        store.activeFightTrigger = item.takeIf { it.module == RegularCountdownModule.FIGHT }
        store.activeInfrastTrigger = item.takeIf { it.module == RegularCountdownModule.INFRAST }
        val consumed = if (item.module == RegularCountdownModule.RECRUIT) {
            store.items.value.filter { it.module == item.module && it.triggerAtMs <= System.currentTimeMillis() + 5_000L }
                .mapTo(HashSet()) { it.id }
        } else setOf(item.id)
        store.removeItems(consumed)
        val ok = runSingleModuleOnce(item.module, regularChainState.profileId.value, chain)
        if (item.module == RegularCountdownModule.FIGHT) {
            val cfg = chain.firstNotNullOfOrNull { it.config as? FightConfig }
            if (cfg != null) store.upsertItems(RegularFightSchedule.buildItems(cfg,
                System.currentTimeMillis(), System.currentTimeMillis() + 60_000L).filter { it.id == item.id })
        } else if (!ok && store.items.value.none { it.id == item.id }) {
            store.upsertItems(listOf(item.copy(triggerAtMs = System.currentTimeMillis() + 60_000L)))
        }
        store.activeInfrastTrigger = null
        store.activeFightTrigger = null
        return ok
    }

    /** 高优任务排空后重新进入肉鸽；只读取当前仍勾选的配置，不复活用户已取消的任务。 */
    private suspend fun resumeRoguelikeIfNeeded(): Boolean {
        if (!store.resumeRoguelikeAfterPreempt || store.isPaused.value) return false
        val chain = regularChainState.chain.value
        val rogue = chain.firstOrNull { it.enabled && it.config is RoguelikeConfig }
        store.resumeRoguelikeAfterPreempt = false
        if (rogue == null) return false
        val wake = chain.firstOrNull { it.config is WakeUpConfig }?.copy(enabled = true)
        store.isRegularRoguelikeRunning = true
        val result = startTaskChain(listOfNotNull(wake, rogue).mapIndexed { i, n -> n.copy(order = i) },
            regularChainState.activeRunDurationLimitMinutes,
            TaskStartContext(mode = TaskStartMode.SCHEDULED, profileId = regularChainState.profileId.value,
                launchSource = RunLaunchSource.SCHEDULE), scheduleLabel = "定期除草 · 续跑自动肉鸽")
        val started = result is StartTaskChainUseCase.Result.Success
        if (!started) store.isRegularRoguelikeRunning = false
        Timber.i("定期除草抢占后续跑肉鸽 started=%s", started)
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

    /** 触发时策略：有任务运行时按 forceStart 决定抢占或跳过。 */
    private suspend fun handleBusyBeforeTrigger(policy: RegularSchedulePolicy, module: RegularCountdownModule): Boolean {
        val state = compositionService.state.value
        val busy = state != MaaExecutionState.IDLE && state != MaaExecutionState.ERROR
        if (!busy) return true
        val preemptRogue = RegularPriorityPolicy.canPreemptRoguelike(store.isRegularRoguelikeRunning, module)
        if (!policy.forceStart && !preemptRogue) {
            Timber.i("定期除草倒计时跳过：当前已有任务在运行且未开启强制启动")
            return false
        }
        if (preemptRogue) {
            store.resumeRoguelikeAfterPreempt = true
            store.isRegularRoguelikeRunning = false
            Timber.i("定期除草肉鸽被定时模块抢占 module=%s", module)
        }
        compositionService.stop()
        compositionService.state.first { it == MaaExecutionState.IDLE || it == MaaExecutionState.ERROR }
        return true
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
        moduleChain: List<TaskChainNode>,
    ) {
        var accumulatedWaitMs = 0L
        while (!store.isPaused.value) {
            val now = System.currentTimeMillis()
            val due = RegularPriorityPolicy.nextDue(store.items.value, now)
            if (due != null && due.module != module) break
            val waitMs = RegularWaitPolicy.decideNextWaitMs(store.items.value, module, now, accumulatedWaitMs) ?: break
            // 跨模块到期时立即让出；等待期间每秒重查暂停及更高优先级队列。
            var remaining = waitMs
            while (remaining > 0 && !store.isPaused.value) {
                if (RegularPriorityPolicy.nextDue(store.items.value, System.currentTimeMillis())?.module?.let { it != module } == true) return
                val step = minOf(remaining, 1_000L)
                delay(step)
                remaining -= step
            }
            if (store.isPaused.value) break
            accumulatedWaitMs += waitMs
            val item = store.items.value.filter { it.module == module && it.triggerAtMs <= System.currentTimeMillis() + 1_000L }
                .minByOrNull { it.triggerAtMs } ?: break
            if (!runDueItem(item)) break
        }
    }

    /** 启动一次单模块任务并等待其执行完毕落盘最新倒计时。 */
    private suspend fun runSingleModuleOnce(
        module: RegularCountdownModule,
        profileId: String,
        moduleChain: List<TaskChainNode>,
    ): Boolean {
        val result = startTaskChain(
            chain = moduleChain,
            profileRunDurationLimitMinutes = regularChainState.activeRunDurationLimitMinutes,
            context = TaskStartContext(
                mode = TaskStartMode.SCHEDULED,
                profileId = profileId,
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
        delay(400L)
        return endState == MaaExecutionState.IDLE
    }

    /** 仅构造「开始唤醒 + 目标模块」的最小独立任务链，绝不附带其他任务。 */
    private fun buildSingleModuleChain(module: RegularCountdownModule): List<TaskChainNode> {
        val chain = regularChainState.chain.value
        val wakeUp = chain.firstOrNull { it.config is WakeUpConfig }?.copy(enabled = true)
        val target = when (module) {
            RegularCountdownModule.RECRUIT -> chain.firstOrNull { it.enabled && it.config is RecruitConfig }
            RegularCountdownModule.INFRAST -> chain.firstOrNull { it.enabled && it.config is InfrastConfig }
            RegularCountdownModule.FIGHT -> chain.firstOrNull { it.enabled && it.config is FightConfig }
        } ?: return emptyList()
        return listOfNotNull(wakeUp, target).mapIndexed { idx, node -> node.copy(order = idx) }
    }

    /** 合批真正结束时，按「开始唤醒」中的结束后策略收尾。 */
    private suspend fun finalizeAfterBatch(
        policy: RegularSchedulePolicy,
        wasAwakeAndUnlocked: Boolean,
        saverEngaged: Boolean,
    ) {
        if (saverEngaged && screenSaver.isShowing()) screenSaver.hide()
        val background = appSettings.runMode.value != RunMode.FOREGROUND
        if (background && policy.closeGameAfterTask && !appSettings.closeAppOnTaskEnd.value) {
            val pkg = com.aliothmoon.maameow.constant.Packages[regularChainState.clientType]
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

    private fun moduleDisplayName(module: RegularCountdownModule): String = when (module) {
        RegularCountdownModule.RECRUIT -> "定期除草 · 自动公招"
        RegularCountdownModule.INFRAST -> "定期除草 · 基建换班"
        RegularCountdownModule.FIGHT -> "定期除草 · 理智作战"
    }
}
