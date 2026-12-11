package com.aliothmoon.maameow.presentation.view.panel

import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.data.model.TaskChainNode
import com.aliothmoon.maameow.data.model.TaskProfile
import com.aliothmoon.maameow.presentation.components.PanelPromptDialog
import com.aliothmoon.maameow.presentation.state.UiEffect
import com.aliothmoon.maameow.presentation.viewmodel.RegularWeedingViewModel
import com.aliothmoon.maameow.utils.i18n.resolve
import org.koin.compose.koinInject

/** 定期除草的页面入口；复用任务列表及配置样式，编辑和运行使用独立后端。 */
@Composable
fun RegularWeedingPanel(
    canRun: Boolean,
    blocked: Boolean,
    guardedStart: (() -> Unit) -> Unit,
    onShowLogs: () -> Unit,
    wrapDetailInCard: Boolean,
    viewModel: RegularWeedingViewModel = koinInject(),
) {
    val ui by viewModel.state.collectAsStateWithLifecycle()
    val nodes by viewModel.chainState.chain.collectAsStateWithLifecycle()
    val profiles by viewModel.chainState.profiles.collectAsStateWithLifecycle()
    val profileId by viewModel.chainState.profileId.collectAsStateWithLifecycle()
    val loaded by viewModel.chainState.isLoaded.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            if (effect is UiEffect.Toast) {
                Toast.makeText(context, effect.message.resolve(context), Toast.LENGTH_SHORT).show()
            }
        }
    }
    LaunchedEffect(ui.currentTab) {
        if (ui.currentTab == PanelTab.LOG) {
            viewModel.consumeShowLogs()
            onShowLogs()
        }
    }
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalTaskChainState provides viewModel.chainState) {
            if (loaded) RegularWeedingContent(viewModel, ui, nodes, profiles, profileId,
                canRun, blocked, guardedStart, wrapDetailInCard)
        }
        PanelPromptDialog(ui.dialog, viewModel::onDialogDismiss, viewModel::onDialogConfirm)
    }
}

/** 参数与一键长草逐项对应；不复制视觉组件，避免两个页面样式逐渐分叉。 */
@Composable
private fun RegularWeedingContent(
    vm: RegularWeedingViewModel, ui: FloatingPanelState, nodes: List<TaskChainNode>,
    profiles: List<TaskProfile>, profileId: String, canRun: Boolean, blocked: Boolean,
    guardedStart: (() -> Unit) -> Unit, wrapDetailInCard: Boolean,
) {
    val selected = nodes.find { it.id == ui.selectedNodeId }
    TaskListDetailLayout(
        nodes = nodes, selectedNode = selected, selectedNodeId = ui.selectedNodeId,
        isEditMode = ui.isEditMode, isAddingTask = ui.isAddingTask, isProfileMode = ui.isProfileMode,
        profiles = profiles, activeProfileId = profileId, clientType = vm.chainState.clientType,
        onNodeEnabledChange = vm::onNodeEnabledChange, onNodeSelected = vm::onNodeSelected,
        onNodeMove = vm::onNodeMove, onToggleEditMode = vm::onToggleEditMode,
        onToggleAddingTask = vm::onToggleAddingTask, onToggleProfileMode = vm::onToggleProfileMode,
        onConfigChange = { config -> selected?.let { vm.onNodeConfigChange(it.id, config) } },
        onAddNode = vm::onAddNode, onRemoveNode = vm::onRemoveNode,
        onDuplicateNode = vm::onDuplicateNode, onRenameNode = vm::onRenameNode,
        onRunFromNode = { id -> guardedStart { vm.onStartTasksFrom(id) } },
        canRunFromNode = canRun, onSwitchProfile = vm::onSwitchProfile,
        onRenameProfile = vm::onRenameProfile, onDuplicateProfile = vm::onDuplicateProfile,
        onDeleteProfile = vm::onDeleteProfile, onCreateProfile = vm::onCreateProfile,
        onReorderProfile = vm::onReorderProfile,
        onProfileRunDurationLimitChange = vm::onProfileRunDurationLimitChange,
        onProfileRunDurationLimitEnabledChange = vm::onProfileRunDurationLimitEnabledChange,
        modifier = Modifier.fillMaxSize(), wrapDetailInCard = wrapDetailInCard,
        runFromNodeBlocked = blocked,
    )
}
