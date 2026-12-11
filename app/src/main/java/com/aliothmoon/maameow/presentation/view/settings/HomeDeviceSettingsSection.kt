package com.aliothmoon.maameow.presentation.view.settings

import android.widget.Toast
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.domain.models.OverlayControlMode
import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.domain.models.RunMode
import com.aliothmoon.maameow.manager.PermissionManager
import com.aliothmoon.maameow.presentation.components.AdaptiveTaskPromptDialog
import com.aliothmoon.maameow.presentation.components.BackendReadyFixHost
import com.aliothmoon.maameow.presentation.components.PageCircularProgressIndicator
import com.aliothmoon.maameow.presentation.components.UpdateCard
import com.aliothmoon.maameow.presentation.components.rememberBackendReadyFixState
import com.aliothmoon.maameow.presentation.onboarding.LocalOnboardingState
import com.aliothmoon.maameow.presentation.onboarding.OnboardingTarget
import com.aliothmoon.maameow.presentation.onboarding.onboardingTarget
import com.aliothmoon.maameow.presentation.state.StatusColorType
import com.aliothmoon.maameow.presentation.state.UiEffect
import com.aliothmoon.maameow.presentation.viewmodel.HomeViewModel
import com.aliothmoon.maameow.presentation.viewmodel.UpdateViewModel
import com.aliothmoon.maameow.utils.Misc
import com.aliothmoon.maameow.utils.i18n.UiText
import com.aliothmoon.maameow.utils.i18n.asString
import com.aliothmoon.maameow.utils.i18n.resolve
import com.aliothmoon.maameow.utils.i18n.runModeDisplayName

/**
 * 原首页迁移到「设置 -> 更新管理」上方的设备与服务区块：
 * 包含屏幕/版本/服务状态、运行模式、检查更新、权限管理、后台服务按钮与前台模式操作。
 */
@Composable
internal fun HomeDeviceSettingsSection(
    viewModel: HomeViewModel,
    updateViewModel: UpdateViewModel,
    permissionManager: PermissionManager,
    appSettingsManager: AppSettingsManager,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val permissionState by permissionManager.state.collectAsStateWithLifecycle()
    val resourceVersion by updateViewModel.currentResourceVersion.collectAsStateWithLifecycle()
    val shizukuShortcutEnabled by appSettingsManager.shizukuShortcutEnabled.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val (width, height) = remember(LocalConfiguration.current) { Misc.getScreenSize(context) }
    val backendFix = rememberBackendReadyFixState()
    BackendReadyFixHost(backendFix)
    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            if (effect is UiEffect.Toast) {
                Toast.makeText(
                    context,
                    effect.message.resolve(context),
                    if (effect.long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
    if (uiState.showRunModeUnsupportedDialog) {
        AdaptiveTaskPromptDialog(
            visible = true,
            title = stringResource(R.string.dialog_run_mode_unsupported_title),
            message = uiState.runModeUnsupportedMessage.asString(),
            confirmText = stringResource(R.string.common_i_got_it),
            dismissText = null,
            onConfirm = viewModel::onDismissRunModeUnsupportedDialog,
            onDismissRequest = viewModel::onDismissRunModeUnsupportedDialog,
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HomeDeviceInfo(uiState, width, height, resourceVersion, updateViewModel, viewModel::onRunModeChange,
            viewModel.checkRunModeChangeEnabled())
        HomeDeviceControls(viewModel, permissionState, uiState, shizukuShortcutEnabled) {
            if (permissionState.startupBackend == RemoteBackend.SHIZUKU) backendFix.request(authDirectly = true)
            else viewModel.onRequestRemoteAccess()
        }
    }
}

/** 展示设备、资源与运行模式；更新卡仍沿用原有来源。 */
@Composable
private fun HomeDeviceInfo(
    uiState: com.aliothmoon.maameow.presentation.state.HomeUiState,
    width: Int, height: Int, resourceVersion: String, updateViewModel: UpdateViewModel,
    onRunModeChange: (Boolean) -> Unit, changeEnabled: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenInfoCard(
            modifier = Modifier.deviceOnboardingTarget(OnboardingTarget.SERVICE_STATUS),
            screenWidth = width,
            screenHeight = height,
            resourceVersion = resourceVersion,
            appVersion = updateViewModel.currentAppVersion,
            serviceStatusColor = uiState.serviceStatusColor,
            serviceStatusText = uiState.serviceStatusText,
            serviceStatusLoading = uiState.serviceStatusLoading,
        )
        RunModeCard(
            modifier = Modifier.deviceOnboardingTarget(OnboardingTarget.RUN_MODE),
            runMode = uiState.runMode,
            onRunModeChange = onRunModeChange,
            changeEnabled = changeEnabled,
        )
        UpdateCard(viewModel = updateViewModel)
    }
}

/** 权限与设备操作使用设置页的宿主上下文，不改变授权路径。 */
@Composable
private fun HomeDeviceControls(
    viewModel: HomeViewModel,
    permissionState: com.aliothmoon.maameow.data.permission.PermissionState,
    uiState: com.aliothmoon.maameow.presentation.state.HomeUiState,
    shizukuShortcutEnabled: Boolean,
    onRequestRemoteAccess: () -> Unit,
) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HomePermissionCard(
            modifier = Modifier.onboardingTarget(OnboardingTarget.PERMISSIONS),
            permissionState = permissionState,
            isShowAccessibility = uiState.runMode == RunMode.FOREGROUND && uiState.overlayControlMode == OverlayControlMode.ACCESSIBILITY,
            isGranting = uiState.isGranting,
            onRequestRemoteAccess = onRequestRemoteAccess,
            onRequestOverlay = { viewModel.onRequestOverlay(context) },
            onRequestStorage = { viewModel.onRequestStorage(context) },
            onRequestBatteryWhitelist = { viewModel.onRequestBatteryWhitelist(context) },
            onRequestAccessibility = { viewModel.onRequestAccessibility(context) },
            onRequestNotification = { viewModel.onRequestNotification(context) },
        )
        HomeServiceActionButtons(
            remoteServiceActive = uiState.remoteServiceActive,
            isLoading = uiState.isLoading,
            showShizukuShortcut = permissionState.startupBackend == RemoteBackend.SHIZUKU && shizukuShortcutEnabled,
            onOpenShizuku = viewModel::onOpenShizuku,
            onToggleRemoteService = viewModel::onToggleRemoteService,
        )
        if (uiState.runMode == RunMode.FOREGROUND) {
            HomeForegroundModeSection(
                overlayControlMode = uiState.overlayControlMode,
                isShowControlOverlay = uiState.isShowControlOverlay,
                isLoading = uiState.isLoading,
                onChangeTo16x9Resolution = { viewModel.onChangeTo16x9Resolution(context) },
                onResetResolution = viewModel::onResetResolution,
                onControlOverlayModeChanged = viewModel::onControlOverlayModeChanged,
                onToggleOverlay = {
                    if (uiState.isShowControlOverlay) viewModel.onStopControlOverlay()
                    else viewModel.onStartControlOverlay()
                },
            )
        }
    }
}

/** 集中展示屏幕、资源版本、应用版本和后台服务状态。 */
@Composable
private fun ScreenInfoCard(
    screenWidth: Int,
    screenHeight: Int,
    resourceVersion: String,
    appVersion: String,
    serviceStatusColor: StatusColorType,
    serviceStatusText: UiText,
    serviceStatusLoading: Boolean,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ScreenInfoRow(stringResource(R.string.home_screen_resolution), "$screenWidth × $screenHeight")
            val notInstalled = stringResource(R.string.home_resource_not_installed)
            ScreenInfoRow(
                label = stringResource(R.string.home_resource_version_label),
                value = resourceVersion.ifBlank { notInstalled },
                valueColor = if (resourceVersion.isBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ScreenInfoRow(stringResource(R.string.home_app_version_label), appVersion)
            ServiceStatusRow(serviceStatusColor, serviceStatusText.asString(), serviceStatusLoading)
        }
    }
}

/** 设备信息行允许独立设置值的语义颜色。 */
@Composable
private fun ScreenInfoRow(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = valueColor)
    }
}

/** 服务状态图标、文字与加载指示沿用原有状态映射。 */
@Composable
private fun ServiceStatusRow(
    serviceStatusColor: StatusColorType,
    serviceStatusLabel: String,
    serviceStatusLoading: Boolean,
) {
    val statusColor = when (serviceStatusColor) {
        StatusColorType.PRIMARY -> MaterialTheme.colorScheme.primary
        StatusColorType.WARNING -> Color(0xFFFF9800)
        StatusColorType.ERROR -> MaterialTheme.colorScheme.error
        StatusColorType.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.home_service_status), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(statusColor))
            Text(text = serviceStatusLabel, style = MaterialTheme.typography.bodyMedium, color = statusColor)
            if (serviceStatusLoading) {
                PageCircularProgressIndicator(size = 12.dp, strokeWidth = 1.5.dp, color = statusColor)
            }
        }
    }
}

/** 运行模式切换继续遵守任务运行期间的禁用判定。 */
@Composable
private fun RunModeCard(
    runMode: RunMode,
    onRunModeChange: (Boolean) -> Unit,
    changeEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    Card(
        modifier = modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.home_run_mode_title), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(context.runModeDisplayName(runMode), style = MaterialTheme.typography.bodyMedium)
                Switch(checked = runMode == RunMode.BACKGROUND, enabled = changeEnabled, onCheckedChange = onRunModeChange)
            }
        }
    }
}

/** 后台服务与可选的授权工具入口保持原有启停行为。 */
@Composable
private fun HomeServiceActionButtons(
    remoteServiceActive: Boolean,
    isLoading: Boolean,
    showShizukuShortcut: Boolean,
    onOpenShizuku: () -> Unit,
    onToggleRemoteService: () -> Unit,
) {
    val actionColor = if (remoteServiceActive) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.82f)
    } else {
        MaterialTheme.colorScheme.primary
    }
    val borderColor = if (remoteServiceActive) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
    } else {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
    }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ServiceActionOutlinedButton(
            text = stringResource(if (remoteServiceActive) R.string.home_btn_close_service else R.string.home_btn_open_service),
            icon = Icons.Rounded.Refresh,
            contentColor = actionColor,
            borderColor = borderColor,
            enabled = !isLoading,
            onClick = onToggleRemoteService,
        )
        if (showShizukuShortcut) {
            ServiceActionOutlinedButton(
                text = stringResource(R.string.home_btn_open_shizuku),
                icon = Icons.Rounded.Build,
                contentColor = MaterialTheme.colorScheme.secondary,
                borderColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.55f),
                enabled = !isLoading,
                onClick = onOpenShizuku,
            )
        }
    }
}

/** 设备动作按钮以文字提供无障碍名称，装饰图标不重复朗读。 */
@Composable
private fun ServiceActionOutlinedButton(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentColor: Color,
    borderColor: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        shape = MaterialTheme.shapes.large,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = contentColor),
        border = BorderStroke(1.dp, borderColor),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        enabled = enabled,
    ) {
        Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(modifier = Modifier.size(6.dp))
        Text(text = text, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 2, textAlign = TextAlign.Center)
    }
}

/** 设备区合并为一个列表项后，三步通用引导需滚到该项内部的真实靶点。 */
@Composable
internal fun Modifier.deviceOnboardingTarget(target: OnboardingTarget): Modifier {
    val state = LocalOnboardingState.current
    val requester = remember { BringIntoViewRequester() }
    val isTarget = state?.active == true && state.currentStep.target == target
    LaunchedEffect(isTarget) {
        if (isTarget) {
            withFrameNanos { }
            withFrameNanos { }
            requester.bringIntoView()
        }
    }
    return this.bringIntoViewRequester(requester).onboardingTarget(target)
}
