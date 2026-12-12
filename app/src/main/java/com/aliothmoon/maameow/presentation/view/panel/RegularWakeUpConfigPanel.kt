package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.WakeUpConfig
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.extension.regular.RegularCountdownStore
import com.aliothmoon.maameow.extension.regular.RegularSchedulePolicy
import com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel
import com.aliothmoon.maameow.presentation.components.ITextField
import com.aliothmoon.maameow.presentation.components.SelectableChipGroup
import com.aliothmoon.maameow.presentation.components.consumeAllPointerEvents
import com.aliothmoon.maameow.utils.i18n.wakeUpClientTypeDisplayName
import org.koin.compose.koinInject

/**
 * 定期除草专属「开始唤醒」配置面板：
 * 上半部分与原唤醒一致，下方追加默认定时触发策略（触发时 / 运行期间 / 结束后），
 * 所有定期除草倒计时任务均遵循此处配置。
 */
@Composable
fun RegularWakeUpConfigPanel(
    config: WakeUpConfig,
    onConfigChange: (WakeUpConfig) -> Unit,
    compositionService: MaaCompositionService = koinInject(),
    countdownStore: RegularCountdownStore = koinInject(),
) {
    val context = LocalContext.current
    val state by compositionService.state.collectAsStateWithLifecycle()
    val policy by countdownStore.policy.collectAsStateWithLifecycle()
    val isTaskActive = state == MaaExecutionState.STARTING || state == MaaExecutionState.RUNNING
    val showAccountSwitch = config.clientType in WakeUpConfig.ACCOUNT_SWITCH_CLIENT_TYPES

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp)),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SelectableChipGroup(
            label = stringResource(R.string.panel_wakeup_client_type),
            selectedValue = config.clientType,
            options = WakeUpConfig.CLIENT_TYPES.map { it to context.wakeUpClientTypeDisplayName(it) },
            onSelected = { onConfigChange(config.copy(clientType = it)) },
            enabled = !isTaskActive,
            labelFontWeight = FontWeight.Medium,
        )
        if (showAccountSwitch) {
            RegularWakeUpAccountSection(config, onConfigChange, !isTaskActive)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
        CheckBoxWithLabel(
            checked = config.startGameEnabled,
            onCheckedChange = { onConfigChange(config.copy(startGameEnabled = it)) },
            label = stringResource(R.string.panel_wakeup_launch_game),
        )
        CheckBoxWithLabel(
            checked = config.ignoreStartupWarnings,
            onCheckedChange = { onConfigChange(config.copy(ignoreStartupWarnings = it)) },
            label = stringResource(R.string.panel_wakeup_ignore_startup_warnings),
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
        RegularSchedulePolicySection(policy = policy, onUpdate = countdownStore::updatePolicy)
    }
}

/** 账号切换仅对支持的客户端展示，输入提示复用原页面。 */
@Composable
private fun RegularWakeUpAccountSection(
    config: WakeUpConfig,
    onConfigChange: (WakeUpConfig) -> Unit,
    enabled: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ITextField(
            value = config.accountName,
            onValueChange = { onConfigChange(config.copy(accountName = it)) },
            enabled = enabled,
            label = stringResource(R.string.panel_wakeup_account_switch),
            placeholder = "123****4567",
        )
        Text(
            text = stringResource(R.string.panel_wakeup_account_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
        )
    }
}

/** 定期除草默认定时触发策略：复用原定时模块「触发时 / 运行期间 / 结束后」三组选项及说明文案。 */
@Composable
private fun RegularSchedulePolicySection(
    policy: RegularSchedulePolicy,
    onUpdate: ((RegularSchedulePolicy) -> RegularSchedulePolicy) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.regular_schedule_policy_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
        )
        RegularPolicyTriggerGroup(policy, onUpdate)
        RegularPolicyRunGroup(policy, onUpdate)
        RegularPolicyAfterGroup(policy, onUpdate)
    }
}

/** 触发时策略选项组（含各自说明）。 */
@Composable
private fun RegularPolicyTriggerGroup(
    policy: RegularSchedulePolicy,
    onUpdate: ((RegularSchedulePolicy) -> RegularSchedulePolicy) -> Unit,
) {
    RegularPolicyGroupTitle(R.string.regular_policy_on_trigger)
    CheckBoxWithLabel(
        checked = policy.forceStart,
        onCheckedChange = { v -> onUpdate { it.copy(forceStart = v) } },
        label = stringResource(R.string.schedule_force_start),
        subtitle = stringResource(R.string.schedule_force_start_tip),
    )
    CheckBoxWithLabel(
        checked = policy.silentStartWhenInUse,
        onCheckedChange = { v -> onUpdate { it.copy(silentStartWhenInUse = v) } },
        label = stringResource(R.string.schedule_silent_start),
        subtitle = stringResource(R.string.schedule_silent_start_tip),
    )
}

/** 运行期间策略选项组（含各自说明）。 */
@Composable
private fun RegularPolicyRunGroup(
    policy: RegularSchedulePolicy,
    onUpdate: ((RegularSchedulePolicy) -> RegularSchedulePolicy) -> Unit,
) {
    RegularPolicyGroupTitle(R.string.regular_policy_during_run)
    CheckBoxWithLabel(
        checked = policy.autoScreenSaver,
        onCheckedChange = { v ->
            onUpdate { it.copy(autoScreenSaver = v, hardwareScreenOff = if (v) it.hardwareScreenOff else false) }
        },
        label = stringResource(R.string.schedule_auto_screen_saver),
        subtitle = stringResource(R.string.schedule_auto_screen_saver_tip),
    )
    if (policy.autoScreenSaver) {
        CheckBoxWithLabel(
            checked = policy.hardwareScreenOff,
            onCheckedChange = { v -> onUpdate { it.copy(hardwareScreenOff = v) } },
            label = stringResource(R.string.schedule_hardware_screen_off),
            subtitle = stringResource(R.string.schedule_hardware_screen_off_tip),
            modifier = Modifier.padding(start = 16.dp),
        )
    }
}

/** 任务结束后策略选项组（含各自说明）。 */
@Composable
private fun RegularPolicyAfterGroup(
    policy: RegularSchedulePolicy,
    onUpdate: ((RegularSchedulePolicy) -> RegularSchedulePolicy) -> Unit,
) {
    RegularPolicyGroupTitle(R.string.regular_policy_after_run)
    CheckBoxWithLabel(
        checked = policy.autoSleepAfterTask,
        onCheckedChange = { v ->
            onUpdate { it.copy(autoSleepAfterTask = v, skipAutoSleepIfAwake = if (v) it.skipAutoSleepIfAwake else false) }
        },
        label = stringResource(R.string.schedule_auto_sleep_after_task),
        subtitle = stringResource(R.string.schedule_auto_sleep_tip),
    )
    if (policy.autoSleepAfterTask) {
        CheckBoxWithLabel(
            checked = policy.skipAutoSleepIfAwake,
            onCheckedChange = { v -> onUpdate { it.copy(skipAutoSleepIfAwake = v) } },
            label = stringResource(R.string.schedule_skip_auto_sleep_if_awake),
            subtitle = stringResource(R.string.schedule_skip_auto_sleep_if_awake_tip),
            modifier = Modifier.padding(start = 16.dp),
        )
    }
    RegularCloseGameTimes(policy, onUpdate)
    CheckBoxWithLabel(
        checked = policy.closeGameAfterTask,
        onCheckedChange = { v -> onUpdate { it.copy(closeGameAfterTask = v) } },
        label = stringResource(R.string.schedule_close_game_after_task),
        subtitle = stringResource(R.string.schedule_close_game_tip),
    )
    CheckBoxWithLabel(
        checked = policy.exitAppAfterTask,
        onCheckedChange = { v -> onUpdate { it.copy(exitAppAfterTask = v) } },
        label = stringResource(R.string.schedule_exit_app_after_task),
        subtitle = stringResource(R.string.schedule_exit_app_tip),
    )
}

/** 两个每日时刻仅切换勾选状态，不直接中止游戏或改动任务倒计时。 */
@Composable
private fun RegularCloseGameTimes(
    policy: RegularSchedulePolicy,
    onUpdate: ((RegularSchedulePolicy) -> RegularSchedulePolicy) -> Unit,
) {
    RegularHourMinuteSection(
        title = stringResource(R.string.regular_close_game_enable_time),
        hour = policy.closeGameEnableHour, minute = policy.closeGameEnableMinute,
        minuteStep = 1, minuteMax = 59, enabled = true, locked = false,
        onChange = { h, m -> onUpdate { it.copy(closeGameEnableHour = h,
            closeGameEnableMinute = m, closeGameAppliedBoundary = "") } },
    )
    RegularHourMinuteSection(
        title = stringResource(R.string.regular_close_game_disable_time),
        hour = policy.closeGameDisableHour, minute = policy.closeGameDisableMinute,
        minuteStep = 1, minuteMax = 59, enabled = true, locked = false,
        onChange = { h, m -> onUpdate { it.copy(closeGameDisableHour = h,
            closeGameDisableMinute = m, closeGameAppliedBoundary = "") } },
    )
    val sameTime = policy.closeGameEnableHour == policy.closeGameDisableHour &&
        policy.closeGameEnableMinute == policy.closeGameDisableMinute
    Text(
        stringResource(if (sameTime) R.string.regular_close_game_time_conflict else R.string.regular_close_game_time_hint),
        style = MaterialTheme.typography.bodySmall,
        color = if (sameTime) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** 三组策略使用一致的小标题层级。 */
@Composable
private fun RegularPolicyGroupTitle(titleRes: Int) {
    Text(
        text = stringResource(titleRes),
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp),
    )
}

/**
 * 定时模块互斥蒙版：当定期除草存在至少一条活跃倒计时任务时覆盖整个定时页面及子页面，
 * 吞掉所有触摸事件，确保即使通过特殊路由进入也无法操作定时模块。
 */
@Composable
fun RegularScheduleLockOverlay(
    locked: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!locked) return
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.58f))
            .consumeAllPointerEvents(),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            tonalElevation = 4.dp,
            modifier = Modifier.padding(horizontal = 32.dp),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.regular_schedule_locked_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.regular_schedule_locked_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** 点击红色「定期执行...」按钮后弹出的三选一确认框，支持取消 / 暂停（或恢复继续） / 清空。 */
@Composable
fun RegularCancelCountdownDialog(
    visible: Boolean,
    isPaused: Boolean = false,
    onDismiss: () -> Unit,
    onTogglePause: () -> Unit = {},
    onRestartFlow: () -> Unit = {},
    onConfirm: () -> Unit,
) {
    if (!visible) return
    val titleRes = if (isPaused) R.string.regular_paused_dialog_title else R.string.regular_cancel_countdown_title
    val msgRes = if (isPaused) R.string.regular_paused_dialog_message else R.string.regular_cancel_countdown_message
    val toggleRes = if (isPaused) R.string.regular_dialog_resume else R.string.regular_dialog_pause
    val confirmRes = if (isPaused) R.string.regular_dialog_stop_clear else R.string.common_confirm
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            androidx.compose.material3.Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = { Text(stringResource(titleRes)) },
        text = { Text(stringResource(msgRes)) },
        confirmButton = {
            Column {
                androidx.compose.foundation.layout.Row(modifier = Modifier.fillMaxWidth()) {
                    androidx.compose.material3.TextButton(onClick = onRestartFlow, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.regular_dialog_restart_flow)) }
                    androidx.compose.material3.TextButton(onClick = onTogglePause, modifier = Modifier.weight(1f)) { Text(stringResource(toggleRes)) }
                }
                androidx.compose.foundation.layout.Row(modifier = Modifier.fillMaxWidth()) {
                    androidx.compose.material3.TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.common_cancel)) }
                    androidx.compose.material3.TextButton(onClick = onConfirm, modifier = Modifier.weight(1f)) {
                        Text(stringResource(confirmRes), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
    )
}
