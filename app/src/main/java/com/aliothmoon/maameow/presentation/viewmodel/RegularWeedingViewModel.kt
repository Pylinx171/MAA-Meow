package com.aliothmoon.maameow.presentation.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aliothmoon.maameow.extension.regular.*
import com.aliothmoon.maameow.data.model.RoguelikeConfig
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
    private var startingRoguelike = false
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
    fun onNodeEnabledChange(nodeId: String, enabled: Boolean) {
        viewModelScope.launch {
            runCatching { chainState.setNodeEnabled(nodeId, enabled) }
                .onFailure { e -> Timber.e(e, "Failed to update node enabled: ${e.message}") }
        }
    }
    fun onNodeMove(fromIndex: Int, toIndex: Int) {
        viewModelScope.launch {
            runCatching { chainState.reorderNodes(fromIndex, toIndex) }
                .onFailure { e -> Timber.e(e, "Failed to reorder nodes: ${e.message}") }
        }
    }
    fun onNodeSelected(nodeId: String) {
        _state.update { it.copy(selectedNodeId = nodeId, isAddingTask = false) }
    }
    fun onToggleEditMode() {
        _state.update { it.copy(isEditMode = !it.isEditMode, isAddingTask = false, isProfileMode = false) }
    }
    fun onToggleProfileMode() {
        _state.update { it.copy(isProfileMode = !it.isProfileMode, isEditMode = false, isAddingTask = false) }
    }
    fun onSwitchProfile(profileId: String) {
        viewModelScope.launch { chainState.switchProfile(profileId); _state.update { it.copy(selectedNodeId = null) } }
    }
    fun onCreateProfile() {
        viewModelScope.launch { chainState.createProfile(); _state.update { it.copy(selectedNodeId = null) } }
    }
    fun onDeleteProfile(profileId: String) {
        viewModelScope.launch { chainState.removeProfile(profileId); _state.update { it.copy(selectedNodeId = null) } }
    }
    fun onRenameProfile(profileId: String, name: String) {
        viewModelScope.launch { chainState.renameProfile(profileId, name) }
    }
    fun onDuplicateProfile(profileId: String) {
        viewModelScope.launch { chainState.duplicateProfile(profileId) }
    }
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
    fun onReorderProfile(fromIndex: Int, toIndex: Int) {
        viewModelScope.launch {
            runCatching { chainState.reorderProfiles(fromIndex, toIndex) }
                .onFailure { e -> Timber.e(e, "Failed to reorder profile: ${e.message}") }
        }
    }
    fun onToggleAddingTask() {
        _state.update { it.copy(isAddingTask = !it.isAddingTask, selectedNodeId = null) }
        Timber.d("Adding task mode toggled: %s", _state.value.isAddingTask)
    }
    fun onAddNode(typeInfo: TaskTypeInfo) {
        viewModelScope.launch {
            val nodeId = chainState.addNode(typeInfo)
            _state.update { it.copy(isAddingTask = false, selectedNodeId = nodeId) }
        }
    }
    fun onRemoveNode(nodeId: String) {
        viewModelScope.launch {
            chainState.removeNode(nodeId)
            if (_state.value.selectedNodeId == nodeId) {
                _state.update { it.copy(selectedNodeId = null) }
            }
        }
    }
    fun onDuplicateNode(nodeId: String) {
        viewModelScope.launch {
            val newId = chainState.duplicateNode(nodeId)
            if (newId.isNotEmpty()) {
                _state.update { it.copy(selectedNodeId = newId) }
            }
        }
    }
    fun onRenameNode(nodeId: String, newName: String) {
        viewModelScope.launch {
            chainState.renameNode(nodeId, newName)
        }
    }
    fun onNodeConfigChange(nodeId: String, config: TaskParamProvider) {
        viewModelScope.launch {
            chainState.updateNodeConfig(nodeId, config)
        }
    }
    fun onTabChange(tab: PanelTab) {
        if (TaskPageRunLock.blocked(tab)) return
        _state.update { it.copy(currentTab = tab) }
        Timber.d("Selected tab: %s", tab.name)
    }

    /** 消费一次跳转日志页事件并复位到定期除草页签，避免借用一键长草页签被互斥锁拦截。 */
    fun consumeShowLogs() {
        _state.update { if (it.currentTab == PanelTab.LOG) it.copy(currentTab = PanelTab.REGULAR_WEEDING) else it }
    }

    private fun showDialog(dialog: PanelDialogUiState) {
        _state.update { it.copy(dialog = dialog) }
    }
    fun onDialogDismiss() {
        if (compositionService.state.value == com.aliothmoon.maameow.domain.state.MaaExecutionState.IDLE ||
            compositionService.state.value == com.aliothmoon.maameow.domain.state.MaaExecutionState.ERROR)
            TaskPageRunLock.release(PanelTab.REGULAR_WEEDING)
        pendingStartContext = null
        _state.update { it.copy(dialog = null) }
    }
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
    fun onClearLogs() {
        sessionLogger.clearRuntimeLogs()
    }
    fun onStartTasks() {
        restartingFlow = false
        launchManualStart(TaskStartContext(mode = TaskStartMode.MANUAL))
    }

    /** 重启补挂缺失定时项，再运行未被活跃定时覆盖的已勾选模块。 */
    fun onRestartRegularFlow() {
        restartingFlow = true
        countdownStore?.setPaused(false)
        launchManualStart(TaskStartContext(mode = TaskStartMode.MANUAL))
    }

    /** 仅启动游戏，不改已有定时；产物扫描使用同一启动/释放流程。 */
    fun onLaunchGameOnly() = launchStandalone(false)

    /** 只识别产物，不收菜、不挂定时、不改用户配置。 */
    fun onScanDroneProducts() = launchStandalone(true)

    /** 两个明确的单任务入口共享启动收尾，防止失败时遗留页面互斥锁。 */
    private fun launchStandalone(scanProducts: Boolean) {
        if (!TaskPageRunLock.claim(PanelTab.REGULAR_WEEDING, false)) return
        viewModelScope.launch {
            try {
                chainState.isLoaded.first { it }
                val (clientType, launchTask) = buildLaunchGameOnlyTask(chainState.chain.value, chainState.clientType)
                val task = if (scanProducts) com.aliothmoon.maameow.maa.task.MaaTaskParams(
                    com.aliothmoon.maameow.maa.task.MaaTaskType.INFRAST,
                    """{"scheduled_shift_mode":"scan_drone_products","facility":[]}""",
                ) else launchTask
                compositionService.prepareResources(clientType)
                if (!scanProducts && appSettingsManager.muteOnGameLaunch.value && !gameMuteCoordinator.mute(clientType)) {
                    _effects.send(UiEffect.toast(R.string.bg_toast_mute_failed))
                }
                // 覆盖安装或后台游戏已退出时先走真实登录，避免直接扫描旧虚拟屏黑帧。
                val tasks = if (scanProducts) listOf(launchTask, task) else listOf(task)
                val result = compositionService.start(tasks = tasks, clientType = clientType,
                    profileRunDurationLimitMinutes = null, profileId = chainState.profileId.value)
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
        countdownStore?.resumeRoguelikeAfterPreempt = false
        achievementReporter.reportTaskStopped()
        viewModelScope.launch { compositionService.stop() }
    }
    fun onStartTasksFrom(nodeId: String) {
        launchManualStart(TaskStartContext(mode = TaskStartMode.MANUAL, fromNodeId = nodeId))
    }

    /** 在异步预检之前取得页签所有权，拒绝重复点击与另一页的启动。 */
    private fun launchManualStart(context: TaskStartContext, continuation: Boolean = false) {
        if (!TaskPageRunLock.claim(PanelTab.REGULAR_WEEDING, continuation)) return
        viewModelScope.launch {
            try {
                chainState.isLoaded.first { it }
                val runContext = context.copy(profileId = context.profileId ?: chainState.profileId.value)
                val limit = chainState.activeRunDurationLimitMinutes
                val shiftArmed = armShiftIfEnabled(runContext.profileId) ?: return@launch
                val fightArmed = countdownStore?.let { RegularFightSchedule.armMissing(chainState.chain.value, it) } == true
                val plan = preparePlan(runContext, allowEmpty = shiftArmed || fightArmed || restartingFlow) ?: return@launch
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
    private suspend fun armShiftIfEnabled(profileId: String?): Boolean? {
        val koin = org.koin.core.context.GlobalContext.getOrNull() ?: return false
        val repo = koin.getOrNull<com.aliothmoon.maameow.extension.regular.InfrastTeamRepository>() ?: return false
        val store = koin.getOrNull<com.aliothmoon.maameow.extension.regular.RegularCountdownStore>() ?: return false
        val res = com.aliothmoon.maameow.extension.regular.RegularInfrastShiftPlanner
            .armDailyShiftIfEnabled(application, chainState.chain.value, profileId, repo, store)
        if (res == null) showDialog(application.createStartBlockedDialog(com.aliothmoon.maameow.utils.i18n.uiTextOf(R.string.regular_infrast_shift_no_team)))
        return res
    }

    /** 保留原页面的校验、确认与阻止启动语义；仅定时换班无收菜时放行 NO_EXECUTABLE_TASKS。 */
    private suspend fun preparePlan(
        context: TaskStartContext,
        allowEmpty: Boolean = false,
    ): com.aliothmoon.maameow.domain.usecase.TaskChainPlan? {
        val nodes = if (restartingFlow) RegularPriorityPolicy.filterNodesForRestartFlow(
            chainState.chain.value, countdownStore?.items?.value.orEmpty(),
        ) else chainState.chain.value
        val sorted = RegularPriorityPolicy.sortRegularChainByPriority(nodes)
        startingRoguelike = sorted.any { it.enabled && it.config is RoguelikeConfig }
        if (restartingFlow && sorted.none { it.enabled && it.config !is WakeUpConfig }) {
            _effects.send(UiEffect.toast("当前没有需要立即执行的任务"))
            return null
        }
        return when (val decision = prepareTaskStart(sorted, context)) {
            is TaskStartDecision.Ready -> { pendingStartContext = null; decision.plan }
            is TaskStartDecision.Blocked -> {
                pendingStartContext = null
                if (allowEmpty) com.aliothmoon.maameow.domain.usecase.TaskChainPlan(emptyList(), emptyList(), chainState.clientType, null, false, profileId = context.profileId)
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
        countdownStore?.isRegularRoguelikeRunning = startingRoguelike
        val result = compositionService.start(
            tasks = plan.params, clientType = plan.clientType,
            profileRunDurationLimitMinutes = limit, preflightLogs = plan.logs,
            fallbacks = plan.fallbacks, profileId = plan.profileId,
        )
        if (result is MaaCompositionService.StartResult.Success) {
            // 会话已建立后再记黑匣子，确保正式包也能核验独立配置档。
            sessionLogger.appendToFileOnly("[RegularWeeding] profile=${plan.profileId} tasks=${plan.params.size}")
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
