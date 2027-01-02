package com.aliothmoon.maameow.presentation.viewmodel
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aliothmoon.maameow.extension.regular.*
import com.aliothmoon.maameow.data.model.RoguelikeConfig
import com.aliothmoon.maameow.data.model.MallConfig
import com.aliothmoon.maameow.data.model.AwardConfig
import com.aliothmoon.maameow.data.model.WakeUpConfig
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.model.TaskParamProvider
import com.aliothmoon.maameow.data.model.TaskTypeInfo
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.launch.PlanSideTaskRunner
import com.aliothmoon.maameow.domain.service.AchievementReporter
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import com.aliothmoon.maameow.domain.service.GameMuteCoordinator
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import com.aliothmoon.maameow.domain.usecase.PrepareTaskStartUseCase
import com.aliothmoon.maameow.domain.usecase.TaskStartContext
import com.aliothmoon.maameow.domain.usecase.TaskStartDecision
import com.aliothmoon.maameow.domain.usecase.TaskStartMode
import com.aliothmoon.maameow.presentation.state.UiEffect
import com.aliothmoon.maameow.presentation.view.panel.FloatingPanelState
import com.aliothmoon.maameow.presentation.view.panel.PanelDialogConfirmAction
import com.aliothmoon.maameow.presentation.view.panel.PanelDialogUiState
import com.aliothmoon.maameow.presentation.view.panel.TaskPageRunLock
import com.aliothmoon.maameow.presentation.view.panel.PanelTab
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
/** 定期除草的独立任务后端；复制一键长草的编辑与启动行为，配置通过独立键空间保存。 */
class RegularWeedingViewModel(
    val chainState: TaskChainState,
    private val application: Context,
    private val prepareTaskStart: PrepareTaskStartUseCase,
    private val compositionService: MaaCompositionService,
    private val sessionLogger: MaaSessionLogger,
    private val achievementReporter: AchievementReporter,
    private val sideTaskRunner: PlanSideTaskRunner,
    private val appSettingsManager: AppSettingsManager,
    private val gameMuteCoordinator: GameMuteCoordinator,
) : ViewModel() {
    private val _state = MutableStateFlow(FloatingPanelState(currentTab = PanelTab.REGULAR_WEEDING))
    val state: StateFlow<FloatingPanelState> = _state.asStateFlow()
    val runtimeLogs: StateFlow<List<LogItem>> = sessionLogger.logs
    private val _effects = Channel<UiEffect>(Channel.BUFFERED)
    val effects = _effects.receiveAsFlow()
    private var restartingFlow = false
    private val countdownStore: RegularCountdownStore?
        get() = org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<RegularCountdownStore>()
    private var pendingStartContext: TaskStartContext? = null
    init {
        viewModelScope.launch { TaskPageRunLock.observe(compositionService.state) }
        observeDefaultTaskSelection()
    }
    /**
     * 首次展开 / 选中失效时默认打开任务链第一项，避免右侧一直停在空占位
     * 新增任务、配置管理模式下不自动改写选中
     */
    private fun observeDefaultTaskSelection() {
        viewModelScope.launch {
            combine(chainState.chain, _state) { nodes, ui ->
                resolveTaskPanelSelectedNodeId(
                    nodes = nodes,
                    selectedNodeId = ui.selectedNodeId,
                    isAddingTask = ui.isAddingTask,
                    isProfileMode = ui.isProfileMode,
                )
            }
                .distinctUntilChanged()
                .collect { resolved ->
                    if (_state.value.selectedNodeId != resolved) {
                        _state.update { it.copy(selectedNodeId = resolved) }
                    }
                }
        }
    }
    /** 保存本页节点启用状态；取消当前档案的定期肉鸽时立即停止并清除续跑意图。 */
    fun onNodeEnabledChange(nodeId: String, enabled: Boolean) {
        viewModelScope.launch {
            runCatching {
                chainState.setNodeEnabled(nodeId, enabled)
                val target = chainState.chain.value.firstOrNull { it.id == nodeId }?.config
                val profileId = chainState.profileId.value
                if (target is MallConfig || target is AwardConfig || target is com.aliothmoon.maameow.data.model.RecruitConfig) {
                    syncDaily(profileId.takeIf { enabled })
                }
                if (!enabled) {
                    when (target) {
                        is RoguelikeConfig -> {
                            val store = countdownStore
                            store?.resumeRoguelikeAfterPreempt = false
                            // 仅停止当前档案的定期肉鸽，避免编辑其他档案时误停运行任务。
                            if (store?.isRegularRoguelikeRunning == true &&
                                (store.regularRoguelikeProfileId == null ||
                                    store.regularRoguelikeProfileId == profileId)) {
                                store.isRegularRoguelikeRunning = false
                                store.regularRoguelikeProfileId = null
                                compositionService.stop()
                            }
                        }
                        else -> Unit
                    }
                }
            }
                .onFailure { e -> Timber.e(e, "Failed to update node enabled: ${e.message}") }
        }
    }
    /** 保存本页配置顺序；运行优先级仅在启动副本上调整。 */
    fun onNodeMove(fromIndex: Int, toIndex: Int) {
        viewModelScope.launch {
            runCatching { chainState.reorderNodes(fromIndex, toIndex) }
                .onFailure { e -> Timber.e(e, "Failed to reorder nodes: ${e.message}") }
        }
    }
    /** 选择配置节点并退出新增模式。 */
    fun onNodeSelected(nodeId: String) {
        _state.update { it.copy(selectedNodeId = nodeId, isAddingTask = false) }
    }
    /** 切换编辑模式并关闭互斥的配置操作。 */
    fun onToggleEditMode() {
        _state.update { it.copy(isEditMode = !it.isEditMode, isAddingTask = false, isProfileMode = false) }
    }
    /** 配置管理与节点编辑互斥。 */
    fun onToggleProfileMode() {
        _state.update { it.copy(isProfileMode = !it.isProfileMode, isEditMode = false, isAddingTask = false) }
    }
    /** 切换本页档案后重新选择详情。 */
    fun onSwitchProfile(profileId: String) {
        viewModelScope.launch { chainState.switchProfile(profileId); _state.update { it.copy(selectedNodeId = null) } }
    }
    /** 在定期命名空间中新建档案。 */
    fun onCreateProfile() {
        viewModelScope.launch { chainState.createProfile(); _state.update { it.copy(selectedNodeId = null) } }
    }
    /** 仅删除本页档案。 */
    fun onDeleteProfile(profileId: String) {
        viewModelScope.launch { chainState.removeProfile(profileId); _state.update { it.copy(selectedNodeId = null) } }
    }
    /** 保存本页档案名称。 */
    fun onRenameProfile(profileId: String, name: String) {
        viewModelScope.launch { chainState.renameProfile(profileId, name) }
    }
    /** 复制本页档案并保留另一页配置。 */
    fun onDuplicateProfile(profileId: String) {
        viewModelScope.launch { chainState.duplicateProfile(profileId) }
    }
    /** 按档案保存运行时长上限。 */
    fun onProfileRunDurationLimitChange(profileId: String, minutes: Int) {
        viewModelScope.launch {
            chainState.setProfileRunDurationLimit(profileId, minutes)
        }
    }
    /** 开启时从全局时长起步，再按需微调 */
    fun onProfileRunDurationLimitEnabledChange(profileId: String, enabled: Boolean) {
        val minutes = appSettingsManager.runDurationLimitMinutes.value.takeIf { enabled }
        viewModelScope.launch {
            chainState.setProfileRunDurationLimit(profileId, minutes)
        }
    }
    /** 只改变本页档案顺序。 */
    fun onReorderProfile(fromIndex: Int, toIndex: Int) {
        viewModelScope.launch {
            runCatching { chainState.reorderProfiles(fromIndex, toIndex) }
                .onFailure { e -> Timber.e(e, "Failed to reorder profile: ${e.message}") }
        }
    }
    /** 切换新增模式并取消节点选择。 */
    fun onToggleAddingTask() {
        _state.update { it.copy(isAddingTask = !it.isAddingTask, selectedNodeId = null) }
        Timber.d("Adding task mode toggled: %s", _state.value.isAddingTask)
    }
    /** 新增后直接选中新节点。 */
    fun onAddNode(typeInfo: TaskTypeInfo) {
        viewModelScope.launch {
            val nodeId = chainState.addNode(typeInfo)
            _state.update { it.copy(isAddingTask = false, selectedNodeId = nodeId) }
        }
    }
    /** 移除节点时同步清理失效选择。 */
    fun onRemoveNode(nodeId: String) {
        viewModelScope.launch {
            chainState.removeNode(nodeId)
            if (_state.value.selectedNodeId == nodeId) {
                _state.update { it.copy(selectedNodeId = null) }
            }
        }
    }
    /** 复制节点后打开新节点详情。 */
    fun onDuplicateNode(nodeId: String) {
        viewModelScope.launch {
            val newId = chainState.duplicateNode(nodeId)
            if (newId.isNotEmpty()) {
                _state.update { it.copy(selectedNodeId = newId) }
            }
        }
    }
    /** 保存节点名称。 */
    fun onRenameNode(nodeId: String, newName: String) {
        viewModelScope.launch {
            chainState.renameNode(nodeId, newName)
        }
    }
    /** 只更新本页指定节点配置。 */
    fun onNodeConfigChange(nodeId: String, config: TaskParamProvider) {
        viewModelScope.launch {
            val before = chainState.chain.value.firstOrNull { it.id == nodeId }?.config ?: return@launch
            val profileId = chainState.profileId.value
            // 修改旧版无特征记录前先按旧配置迁移，保证首次编辑也只重排改动槽位。
            if (config is MallConfig || config is AwardConfig) syncDaily()
            if (chainState.profileId.value != profileId) return@launch
            chainState.updateNodeConfig(nodeId, config)
            if (config is MallConfig || config is AwardConfig) {
                syncDaily(profileId.takeIf { RegularDailySchedule.resumesAfterEdit(before, config) })
            }
        }
    }

    /** 配置先落盘，再串行对账；页面不直接修改倒计时，避免清理与补挂互相覆盖。 */
    private suspend fun syncDaily(resumeProfileId: String? = null) {
        chainState.flush()
        org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<RegularCountdownScheduler>()
            ?.sync(resumeDailyProfileId = resumeProfileId)
    }
    /** 共享执行锁允许时才切换面板。 */
    fun onTabChange(tab: PanelTab) {
        if (TaskPageRunLock.blocked(tab)) return
        _state.update { it.copy(currentTab = tab) }
        Timber.d("Selected tab: %s", tab.name)
    }
    /** 消费一次跳转日志页事件并复位到定期除草页签，避免借用一键长草页签被互斥锁拦截。 */
    fun consumeShowLogs() {
        _state.update { if (it.currentTab == PanelTab.LOG) it.copy(currentTab = PanelTab.REGULAR_WEEDING) else it }
    }
    /** 用统一状态向应用与悬浮面板呈现提示。 */
    private fun showDialog(dialog: PanelDialogUiState) {
        _state.update { it.copy(dialog = dialog) }
    }
    /** 取消预检确认时释放空闲页锁。 */
    fun onDialogDismiss() {
        if (compositionService.state.value == com.aliothmoon.maameow.domain.state.MaaExecutionState.IDLE ||
            compositionService.state.value == com.aliothmoon.maameow.domain.state.MaaExecutionState.ERROR)
            TaskPageRunLock.release(PanelTab.REGULAR_WEEDING)
        pendingStartContext = null
        _state.update { it.copy(dialog = null) }
    }
    /** 确认后沿用捕获的启动上下文，避免重复申请页锁。 */
    fun onDialogConfirm() {
        when (state.value.dialog?.confirmAction) {
            PanelDialogConfirmAction.DISMISS_ONLY -> {
                onDialogDismiss()
            }
            PanelDialogConfirmAction.CONFIRM_PENDING_START -> {
                val pending = pendingStartContext
                _state.update { it.copy(dialog = null) }
                pendingStartContext = null
                if (pending != null) {
                    launchManualStart(pending, continuation = true)
                }
            }
            PanelDialogConfirmAction.GO_LOG -> {
                onTabChange(PanelTab.LOG)
                onDialogDismiss()
            }
            PanelDialogConfirmAction.GO_LOG_AND_STOP -> {
                onTabChange(PanelTab.LOG)
                onDialogDismiss()
                viewModelScope.launch {
                    compositionService.stop()
                }
            }
            null -> Unit
        }
    }
    /** 清理当前会话渠道，不影响另一渠道。 */
    fun onClearLogs() = sessionLogger.clearRuntimeLogs()
    /** 普通启动不继承重启过滤状态。 */
    fun onStartTasks() = launchManualStart(TaskStartContext(mode = TaskStartMode.MANUAL))
    /** 重启补挂缺失定时项，再运行未被活跃定时覆盖的已勾选模块。 */
    fun onRestartRegularFlow() {
        launchManualStart(TaskStartContext(mode = TaskStartMode.MANUAL), restart = true)
    }
    /** 独立单任务入口类型：仅启动游戏、无人机产物识别、手动执行礼尚往来。 */
    private enum class StandaloneAction { LAUNCH_GAME, SCAN_DRONE_PRODUCTS, RUN_CLUE_RECIPROCITY }

    /** 仅启动游戏，不改已有定时；产物扫描与礼尚往来手动执行复用同一启动/释放流程。 */
    fun onLaunchGameOnly() = launchStandalone(StandaloneAction.LAUNCH_GAME)
    /** 只识别产物，不收菜、不挂定时、不改用户配置。 */
    fun onScanDroneProducts() = launchStandalone(StandaloneAction.SCAN_DRONE_PRODUCTS)
    /** 立即执行一次礼尚往来收发线索（不解锁线索交流、不清空其他模块倒计时）。 */
    fun onRunClueReciprocityNow() = launchStandalone(StandaloneAction.RUN_CLUE_RECIPROCITY)
    /** 独立单任务共享启动与释放逻辑，防止失败时遗留页面互斥锁。 */
    private fun launchStandalone(action: StandaloneAction) {
        if (!TaskPageRunLock.claim(PanelTab.REGULAR_WEEDING, false)) return
        viewModelScope.launch {
            try {
                chainState.isLoaded.first { it }
                val (clientType, launchTask) = buildLaunchGameOnlyTask(chainState.chain.value, chainState.clientType)
                val profileId = chainState.profileId.value
                val tasks = when (action) {
                    StandaloneAction.LAUNCH_GAME -> listOf(launchTask)
                    StandaloneAction.SCAN_DRONE_PRODUCTS -> listOf(
                        launchTask,
                        com.aliothmoon.maameow.maa.task.MaaTaskParams(
                            com.aliothmoon.maameow.maa.task.MaaTaskType.INFRAST,
                            """{"scheduled_shift_mode":"scan_drone_products","facility":[]}""",
                        ),
                    )
                    StandaloneAction.RUN_CLUE_RECIPROCITY -> {
                        val clueTasks = RegularInfrastTask.buildClueReciprocityParams(
                            context = application,
                            profileId = profileId,
                            clientType = clientType,
                            allowUnlock = false,
                        )
                        if (clueTasks.isEmpty()) return@launch
                        listOf(launchTask) + clueTasks
                    }
                }
                compositionService.prepareResources(clientType)
                if (action == StandaloneAction.LAUNCH_GAME && appSettingsManager.muteOnGameLaunch.value &&
                    !gameMuteCoordinator.mute(clientType)
                ) {
                    _effects.send(UiEffect.toast(R.string.bg_toast_mute_failed))
                }
                val result = compositionService.start(
                    tasks = tasks,
                    clientType = clientType,
                    profileRunDurationLimitMinutes = null,
                    profileId = profileId,
                )
                if (result is MaaCompositionService.StartResult.Success) onTabChange(PanelTab.LOG)
                else showDialog(application.createStartFailedDialog(application.formatStartResult(result)))
            } finally {
                val st = compositionService.state.value
                if ((st == com.aliothmoon.maameow.domain.state.MaaExecutionState.IDLE ||
                    st == com.aliothmoon.maameow.domain.state.MaaExecutionState.ERROR) && pendingStartContext == null)
                    TaskPageRunLock.release(PanelTab.REGULAR_WEEDING)
            }
        }
    }
    /** 两个页面共享单个执行引擎，停止始终作用于当前真实会话。 */
    fun onStopTasks() {
        countdownStore?.isRegularRoguelikeRunning = false
        countdownStore?.regularRoguelikeProfileId = null
        countdownStore?.resumeRoguelikeAfterPreempt = false
        achievementReporter.reportTaskStopped()
        viewModelScope.launch { compositionService.stop() }
    }
    /** 从指定节点启动仍使用同一预检和页锁。 */
    fun onStartTasksFrom(nodeId: String) {
        launchManualStart(TaskStartContext(mode = TaskStartMode.MANUAL, fromNodeId = nodeId))
    }
    /** 在异步预检之前取得页签所有权，拒绝重复点击与另一页的启动。 */
    private fun launchManualStart(context: TaskStartContext, continuation: Boolean = false, restart: Boolean = false) {
        if (!TaskPageRunLock.claim(PanelTab.REGULAR_WEEDING, continuation)) return
        if (!continuation) {
            restartingFlow = restart
        }
        viewModelScope.launch {
            try {
                chainState.isLoaded.first { it }
                val runContext = context.copy(profileId = context.profileId ?: chainState.profileId.value)
                val limit = chainState.activeRunDurationLimitMinutes
                // 从后续节点单独扫描时，不校验或补挂本轮已跳过的基建与作战。
                val sorted = RegularPriorityPolicy.sortRegularChainByPriority(chainState.chain.value)
                val fromOrder = runContext.fromNodeId?.let { id -> sorted.firstOrNull { it.id == id }?.order ?: Int.MAX_VALUE }
                val scheduledNodes = sorted.filter { fromOrder == null || it.order >= fromOrder }
                countdownStore?.setPausedAndAwait(false)
                syncDaily(runContext.profileId)
                val shiftArmed = armShiftIfEnabled(runContext.profileId, scheduledNodes) ?: return@launch
                // 基建校验只拦截本轮立即启动，用户显式恢复的每日定时已独立完成对账。
                val fightArmed = countdownStore?.let { RegularFightSchedule.armMissing(scheduledNodes, it, runContext.profileId.orEmpty()) } == true
                val dailyArmed = countdownStore?.items?.value.orEmpty().any { it.isDailySchedule() && it.belongsToProfile(runContext.profileId) }
                syncDaily()
                val plan = preparePlan(runContext, allowEmpty = shiftArmed || fightArmed || dailyArmed || restartingFlow) ?: return@launch
                Timber.i("定期除草启动 profile=%s tasks=%d", plan.profileId, plan.params.size)
                if (plan.params.isEmpty() && plan.sideTasks.isEmpty()) {
                    _effects.send(UiEffect.toast(R.string.regular_infrast_shift_scheduled_toast))
                    return@launch
                }
                if (plan.params.isEmpty()) {
                    onTabChange(PanelTab.LOG)
                    sideTaskRunner.runWithoutCore(plan.sideTasks) { _effects.send(UiEffect.toast(it)) }
                    return@launch
                }
                compositionService.prepareResources(plan.clientType)
                if (appSettingsManager.muteOnGameLaunch.value && !gameMuteCoordinator.mute(plan.clientType)) {
                    _effects.send(UiEffect.toast(R.string.bg_toast_mute_failed))
                }
                chainState.saveLastUsedClientType(plan.clientType)
                finishStart(plan, limit)
            } finally {
                val idle = compositionService.state.value == com.aliothmoon.maameow.domain.state.MaaExecutionState.IDLE ||
                    compositionService.state.value == com.aliothmoon.maameow.domain.state.MaaExecutionState.ERROR
                if (idle && pendingStartContext == null) TaskPageRunLock.release(PanelTab.REGULAR_WEEDING)
            }
        }
    }
    /** 校验并在开启定时换班时注册每日 24h 换下倒计时；返回 null 表示未勾选主力队需拦截。 */
    private suspend fun armShiftIfEnabled(profileId: String?, nodes: List<com.aliothmoon.maameow.data.model.TaskChainNode>): Boolean? {
        val koin = org.koin.core.context.GlobalContext.getOrNull() ?: return false
        val repo = koin.getOrNull<com.aliothmoon.maameow.extension.regular.InfrastTeamRepository>() ?: return false
        val store = koin.getOrNull<com.aliothmoon.maameow.extension.regular.RegularCountdownStore>() ?: return false
        val res = com.aliothmoon.maameow.extension.regular.RegularInfrastShiftPlanner
            .armDailyShiftIfEnabled(application, nodes, profileId, repo, store)
        if (res == null) showDialog(application.createStartBlockedDialog(com.aliothmoon.maameow.utils.i18n.uiTextOf(R.string.regular_infrast_shift_no_team)))
        return res
    }
    /** 保留原页面的校验、确认与阻止启动语义；仅定时换班无收菜时放行 NO_EXECUTABLE_TASKS。 */
    private suspend fun preparePlan(
        context: TaskStartContext,
        allowEmpty: Boolean = false,
    ): com.aliothmoon.maameow.domain.usecase.TaskChainPlan? {
        val nodes = if (restartingFlow) RegularPriorityPolicy.filterNodesForRestartFlow(
            chainState.chain.value, countdownStore?.items?.value.orEmpty().filter { it.belongsToProfile(context.profileId) },
        ) else chainState.chain.value
        val sorted = RegularPriorityPolicy.sortRegularChainByPriority(nodes)
        if (restartingFlow && sorted.none { it.enabled && it.config !is WakeUpConfig }) {
            _effects.send(UiEffect.toast(R.string.regular_restart_no_immediate_tasks))
            return null
        }
        return when (val decision = prepareTaskStart(sorted, context)) {
            is TaskStartDecision.Ready -> { pendingStartContext = null; decision.plan }
            is TaskStartDecision.Blocked -> {
                pendingStartContext = null
                if (allowEmpty && decision.reason == com.aliothmoon.maameow.domain.usecase.TaskStartDecisionReason.NO_EXECUTABLE_TASKS) com.aliothmoon.maameow.domain.usecase.TaskChainPlan(emptyList(), emptyList(), chainState.clientType, null, false, profileId = context.profileId)
                else { showDialog(application.createStartBlockedDialog(decision.message)); null }
            }
            is TaskStartDecision.RequiresConfirmation -> {
                pendingStartContext = context.acknowledged(decision.acknowledgement)
                showDialog(application.createStartWarningDialog(decision.acknowledgement, decision.message))
                null
            }
        }
    }
    /** 共用真实执行服务，继续使用配置档 ID 将回调写回本页面。 */
    private suspend fun finishStart(plan: com.aliothmoon.maameow.domain.usecase.TaskChainPlan, limit: Int?) {
        val result = try { compositionService.start(
            tasks = plan.params, clientType = plan.clientType,
            profileRunDurationLimitMinutes = limit, preflightLogs = plan.logs,
            fallbacks = plan.fallbacks, profileId = plan.profileId,
        ) } catch (error: Exception) {
            countdownStore?.isRegularRoguelikeRunning = false
            throw error
        }
        if (result is MaaCompositionService.StartResult.Success) {
            // 会话已建立后再记黑匣子，确保正式包也能核验独立配置档。
            sessionLogger.appendToFileOnly("[RegularWeeding] profile=${plan.profileId} tasks=${plan.params.size}")
            countdownStore?.let { syncRegularRecruitFallback(it, chainState, plan.profileId) }
            sideTaskRunner.launch(plan.sideTasks)
            achievementReporter.reportTaskStarted(
                taskCount = plan.params.size, launchesGame = plan.launchesGame,
                gameAliveBeforeStart = plan.gameAliveBeforeStart,
            )
            onTabChange(PanelTab.LOG)
        } else {
            countdownStore?.isRegularRoguelikeRunning = false
            countdownStore?.resumeRoguelikeAfterPreempt = false
            showDialog(application.createStartFailedDialog(application.formatStartResult(result)))
        }
    }
}
