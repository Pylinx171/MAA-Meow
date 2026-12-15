package com.aliothmoon.maameow.presentation.view.panel

import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.domain.models.RunMode
import com.aliothmoon.maameow.domain.service.LogChannel
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.extension.regular.RegularCountdownStore
import com.aliothmoon.maameow.presentation.LocalFloatingWindowContext
import com.aliothmoon.maameow.presentation.LocalInputFocusManager
import com.aliothmoon.maameow.presentation.components.PanelPromptDialog
import com.aliothmoon.maameow.presentation.components.LocalPageVisible
import com.aliothmoon.maameow.presentation.components.ResourceLoadingOverlay
import com.aliothmoon.maameow.presentation.components.clearFocusOnBlankTap
import com.aliothmoon.maameow.presentation.components.collectWhilePageVisible
import com.aliothmoon.maameow.presentation.components.rememberPageVisible
import com.aliothmoon.maameow.presentation.state.UiEffect
import com.aliothmoon.maameow.presentation.viewmodel.CopilotViewModel
import com.aliothmoon.maameow.presentation.viewmodel.RegularWeedingViewModel
import com.aliothmoon.maameow.presentation.viewmodel.ExpandedControlPanelViewModel
import com.aliothmoon.maameow.presentation.viewmodel.ToolboxViewModel
import com.aliothmoon.maameow.utils.i18n.resolve
import org.koin.compose.koinInject


/** 悬浮任务面板；页签映射与应用任务页一致，定期除草的配置保持独立。 */
@Composable
fun ExpandedControlPanel(
    modifier: Modifier = Modifier,
    onClose: () -> Unit,
    onHome: () -> Unit = {},
    isLocked: Boolean = false,
    onLockToggle: (Boolean) -> Unit = {},
    viewModel: ExpandedControlPanelViewModel = viewModel(),
    copilotViewModel: CopilotViewModel = viewModel(),
    toolboxViewModel: ToolboxViewModel = koinInject(),
    service: MaaCompositionService = koinInject(),
    appSettings: AppSettingsManager = koinInject(),
) {
    val regularWeeding: RegularWeedingViewModel = koinInject()
    val regularCountdownStore: RegularCountdownStore = koinInject()
    val hasRegularCountdowns by regularCountdownStore.hasActiveCountdowns.collectAsStateWithLifecycle()
    val isRegularPaused by regularCountdownStore.isPaused.collectAsStateWithLifecycle()
    var showCancelRegularConfirm by remember { mutableStateOf(false) }
    var showLaunchGameImminentConfirm by remember { mutableStateOf(false) }
    val uiState by viewModel.state.collectAsStateWithLifecycle()
    val maaState by service.state.collectAsStateWithLifecycle()
    val runOwner by TaskPageRunLock.owner.collectAsStateWithLifecycle()
    val canStartNow = runOwner == null && (maaState == MaaExecutionState.IDLE || maaState == MaaExecutionState.ERROR)
    val runMode by appSettings.runMode.collectAsStateWithLifecycle()
    LaunchedEffect(hasRegularCountdowns, uiState.currentTab) {
        if (hasRegularCountdowns && uiState.currentTab == PanelTab.TASKS) {
            viewModel.onTabChange(PanelTab.REGULAR_WEEDING)
        }
    }

    val nodes by viewModel.chainState.chain.collectAsStateWithLifecycle()
    val profiles by viewModel.chainState.profiles.collectAsStateWithLifecycle()
    val profileId by viewModel.chainState.profileId.collectAsStateWithLifecycle()
    val selectedNode = nodes.find { it.id == uiState.selectedNodeId }
    val clientType = remember(nodes) { viewModel.chainState.clientType }
    val inputFocusManager = LocalInputFocusManager.current
    val context = LocalContext.current

    val pagerState = rememberPagerState(
        initialPage = uiState.currentTab.ordinal,
        pageCount = { PanelTab.entries.size }
    )

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { page ->
            val newTab = PanelTab.entries[page]
            if (newTab != uiState.currentTab) {
                viewModel.onTabChange(newTab)
            }
        }
    }

    LaunchedEffect(uiState.currentTab) {
        if (pagerState.currentPage != uiState.currentTab.ordinal) {
            pagerState.scrollToPage(uiState.currentTab.ordinal)
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is UiEffect.Toast -> Toast.makeText(
                    context,
                    effect.message.resolve(context),
                    if (effect.long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clearFocusOnBlankTap()
    ) {
        Card(
            modifier = Modifier
                .fillMaxSize()
                .shadow(
                    elevation = 4.dp,
                    shape = RoundedCornerShape(4.dp)
                ),
            shape = RoundedCornerShape(4.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(12.dp)
            ) {
                // 标题栏
                PanelHeader(
                    selectedTab = uiState.currentTab,
                    isTabEnabled = { tab ->
                        !TaskPageRunLock.blocked(tab, runOwner) && !(hasRegularCountdowns && tab == PanelTab.TASKS)
                    },
                    onTabSelected = viewModel::onTabChange,
                    isLocked = isLocked,
                    onLockToggle = onLockToggle,
                    onHome = onHome
                )

                // 中间内容区域 - 使用 HorizontalPager
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    userScrollEnabled = false,
                    beyondViewportPageCount = 1
                ) { page ->
                    when (PanelTab.entries[page]) {
                        PanelTab.REGULAR_WEEDING -> RegularWeedingPanel(
                            canRun = canStartNow,
                            blocked = false, guardedStart = { it() },
                            onShowLogs = { viewModel.onTabChange(PanelTab.LOG) }, wrapDetailInCard = false,
                        )
                        PanelTab.TASKS -> { // 一键长草
                            TaskListDetailLayout(
                                nodes = nodes,
                                selectedNode = selectedNode,
                                selectedNodeId = uiState.selectedNodeId,
                                isEditMode = uiState.isEditMode,
                                isAddingTask = uiState.isAddingTask,
                                isProfileMode = uiState.isProfileMode,
                                profiles = profiles,
                                activeProfileId = profileId,
                                clientType = clientType,
                                onNodeEnabledChange = viewModel::onNodeEnabledChange,
                                onNodeSelected = viewModel::onNodeSelected,
                                onNodeMove = viewModel::onNodeMove,
                                onToggleEditMode = viewModel::onToggleEditMode,
                                onToggleAddingTask = viewModel::onToggleAddingTask,
                                onToggleProfileMode = viewModel::onToggleProfileMode,
                                onConfigChange = { config ->
                                    selectedNode?.let { node ->
                                        viewModel.onNodeConfigChange(node.id, config, node.config)
                                    }
                                },
                                onFightStageMove = viewModel::onFightStageMove,
                                onAddNode = viewModel::onAddNode,
                                onRemoveNode = viewModel::onRemoveNode,
                                onDuplicateNode = viewModel::onDuplicateNode,
                                onRenameNode = viewModel::onRenameNode,
                                onRunFromNode = { nodeId ->
                                    inputFocusManager.clear()
                                    viewModel.onStartTasksFrom(nodeId)
                                },
                                canRunFromNode = canStartNow && !uiState.isStartPending,
                                onSwitchProfile = viewModel::onSwitchProfile,
                                onRenameProfile = viewModel::onRenameProfile,
                                onDuplicateProfile = viewModel::onDuplicateProfile,
                                onDeleteProfile = viewModel::onDeleteProfile,
                                onCreateProfile = viewModel::onCreateProfile,
                                onReorderProfile = viewModel::onReorderProfile,
                                onProfileRunDurationLimitChange = viewModel::onProfileRunDurationLimitChange,
                                onProfileRunDurationLimitEnabledChange = viewModel::onProfileRunDurationLimitEnabledChange,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }

                        PanelTab.AUTO_BATTLE -> { // 自动战斗
                            AutoBattlePanel(modifier = Modifier.fillMaxSize())
                        }

                        PanelTab.TOOLS -> { // 小工具
                            CompositionLocalProvider(
                                LocalToolboxFileExporter provides rememberShareToolboxFileExporter()
                            ) {
                                ToolboxPanel(modifier = Modifier.fillMaxSize())
                            }
                        }

                        PanelTab.LOG -> CompositionLocalProvider( // 运行日志
                            LocalPageVisible provides rememberPageVisible(pagerState, page)
                        ) {
                            val activeChannel by viewModel.activeLogChannel.collectWhilePageVisible()
                            var selectedChannel by remember { mutableStateOf(activeChannel) }
                            LaunchedEffect(activeChannel) { selectedChannel = activeChannel }
                            LaunchedEffect(selectedChannel) {
                                if (selectedChannel == LogChannel.REGULAR) viewModel.onRefreshRegularLogDay()
                            }
                            val regularLogs by viewModel.regularLogs.collectWhilePageVisible()
                            val oneClickLogs by viewModel.oneClickLogs.collectWhilePageVisible()
                            LogPanel(
                                logs = if (selectedChannel == LogChannel.REGULAR) regularLogs else oneClickLogs,
                                running = maaState != MaaExecutionState.IDLE &&
                                        maaState != MaaExecutionState.ERROR &&
                                        selectedChannel == activeChannel,
                                onClearLogs = { viewModel.onClearLogs(selectedChannel) },
                                selectedChannel = selectedChannel,
                                onSelectChannel = { selectedChannel = it },
                            )
                        }
                    }
                }

                if (uiState.currentTab == PanelTab.REGULAR_WEEDING || uiState.currentTab == PanelTab.TASKS || uiState.currentTab == PanelTab.AUTO_BATTLE || uiState.currentTab == PanelTab.TOOLS) {
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 6.dp),
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    val regularScheduledActive =
                        uiState.currentTab == PanelTab.REGULAR_WEEDING && hasRegularCountdowns && canStartNow
                    BottomButtons(
                        onClose = { onClose() },
                        onStart = {
                            inputFocusManager.clear()
                            if (regularScheduledActive) {
                                showCancelRegularConfirm = true
                                return@BottomButtons
                            }
                            when (uiState.currentTab) {
                                PanelTab.REGULAR_WEEDING -> regularWeeding.onStartTasks()
                                PanelTab.TASKS -> viewModel.onStartTasks()
                                PanelTab.AUTO_BATTLE -> copilotViewModel.onStart()
                                PanelTab.TOOLS -> toolboxViewModel.onStart()
                                PanelTab.LOG -> Unit
                            }
                        },
                        startEnabled = canStartNow && !uiState.isStartPending,
                        isStarting = maaState == MaaExecutionState.STARTING || uiState.isStartPending,
                        // 准备阶段可能是整段旁路任务，不能一直锁着隐藏
                        canHide = maaState != MaaExecutionState.STARTING,
                        isRegularScheduled = regularScheduledActive,
                        isRegularPaused = isRegularPaused,
                        onLaunchGame = if (regularScheduledActive) {
                            {
                                inputFocusManager.clear()
                                if (regularCountdownStore.hasTaskStartingWithin()) {
                                    showLaunchGameImminentConfirm = true
                                } else {
                                    regularWeeding.onLaunchGameOnly()
                                }
                            }
                        } else null,
                    )
                }
            }
        }

        if (LocalFloatingWindowContext.current && runMode == RunMode.FOREGROUND) {
            ResourceLoadingOverlay()
        }

        PanelPromptDialog(
            uiState.dialog,
            onDismiss = viewModel::onDialogDismiss,
            onConfirm = viewModel::onDialogConfirm,
        )

        RegularCancelCountdownDialog(
            visible = showCancelRegularConfirm,
            isPaused = isRegularPaused,
            onDismiss = { showCancelRegularConfirm = false },
            onTogglePause = {
                showCancelRegularConfirm = false
                regularCountdownStore.setPaused(!isRegularPaused)
            },
            onRestartFlow = {
                showCancelRegularConfirm = false
                regularWeeding.onRestartRegularFlow()
            },
            onConfirm = {
                showCancelRegularConfirm = false
                regularCountdownStore.clearAll()
            },
        )

        if (showLaunchGameImminentConfirm) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showLaunchGameImminentConfirm = false },
                title = { androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(com.aliothmoon.maameow.R.string.regular_launch_game_imminent_title)) },
                text = { androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(com.aliothmoon.maameow.R.string.regular_launch_game_imminent_message)) },
                confirmButton = {
                    androidx.compose.material3.TextButton(
                        onClick = {
                            showLaunchGameImminentConfirm = false
                            regularWeeding.onLaunchGameOnly()
                        },
                    ) { androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(com.aliothmoon.maameow.R.string.common_confirm)) }
                },
                dismissButton = {
                    androidx.compose.material3.TextButton(
                        onClick = { showLaunchGameImminentConfirm = false },
                    ) { androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(com.aliothmoon.maameow.R.string.common_cancel)) }
                },
            )
        }
    }
}
