package com.aliothmoon.maameow.presentation.view.settings

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.permission.PermissionState
import com.aliothmoon.maameow.domain.models.OverlayControlMode
import com.aliothmoon.maameow.domain.service.OemPowerHints
import com.aliothmoon.maameow.presentation.components.PageCircularProgressIndicator
import com.aliothmoon.maameow.schedule.service.AutoStartHelper
import com.aliothmoon.maameow.schedule.service.AutoStartTarget
import com.aliothmoon.maameow.theme.MaaAnimatedVisibility
import com.aliothmoon.maameow.theme.OpaqueTheme
import com.aliothmoon.maameow.utils.i18n.overlayControlModeDisplayName
import com.aliothmoon.maameow.utils.i18n.remoteBackendPermissionLabel
/** 权限管理卡片（从原首页迁移至设置页）。 */
@Composable
internal fun HomePermissionCard(
    permissionState: PermissionState,
    isShowAccessibility: Boolean,
    isGranting: Boolean,
    onRequestRemoteAccess: () -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestStorage: () -> Unit,
    onRequestBatteryWhitelist: () -> Unit,
    onRequestAccessibility: () -> Unit,
    onRequestNotification: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var expandedPermissions by remember { mutableStateOf(false) }
    var showOemPowerDialog by remember { mutableStateOf(false) }
    val oemPowerHint = remember { OemPowerHints.current() }
    val contentColor = MaterialTheme.colorScheme.onSurface
    Card(
        modifier = modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        HomePermissionContent(permissionState, isShowAccessibility, isGranting, contentColor,
            expandedPermissions, oemPowerHint != null, { expandedPermissions = !expandedPermissions },
            { showOemPowerDialog = true }, onRequestRemoteAccess, onRequestOverlay, onRequestStorage,
            onRequestBatteryWhitelist, onRequestAccessibility, onRequestNotification)
    }
    if (showOemPowerDialog && oemPowerHint != null) {
        OemPowerHintDialog(context = context, hintRes = oemPowerHint.stringRes) { showOemPowerDialog = false }
    }
}
/** 权限内容保持原有授权顺序；折叠状态只属于此设备区。 */
@Composable
private fun HomePermissionContent(
    permissionState: PermissionState, isShowAccessibility: Boolean, isGranting: Boolean, contentColor: Color,
    expandedPermissions: Boolean, hasOemPowerHint: Boolean, onToggle: () -> Unit, onOpenOemDialog: () -> Unit,
    onRequestRemoteAccess: () -> Unit, onRequestOverlay: () -> Unit, onRequestStorage: () -> Unit,
    onRequestBatteryWhitelist: () -> Unit, onRequestAccessibility: () -> Unit, onRequestNotification: () -> Unit,
) {
    val context = LocalContext.current
    Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
        Text(
            text = stringResource(R.string.home_permission_section),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Medium,
            color = contentColor,
            modifier = Modifier.padding(bottom = 6.dp),
        )
        PermissionRow(
            title = context.remoteBackendPermissionLabel(permissionState.startupBackend),
            granted = permissionState.remoteAccessGranted,
            onClick = onRequestRemoteAccess,
            isLoading = isGranting,
            contentColor = contentColor,
        )
        PermissionExpandToggle(
            expanded = expandedPermissions,
            contentColor = contentColor,
            onToggle = onToggle,
        )
        MaaAnimatedVisibility(visible = expandedPermissions) {
            PermissionExpandedList(
                permissionState = permissionState,
                isShowAccessibility = isShowAccessibility,
                hasOemPowerHint = hasOemPowerHint,
                contentColor = contentColor,
                onRequestOverlay = onRequestOverlay,
                onRequestStorage = onRequestStorage,
                onRequestBatteryWhitelist = onRequestBatteryWhitelist,
                onOpenOemDialog = onOpenOemDialog,
                onRequestAccessibility = onRequestAccessibility,
                onRequestNotification = onRequestNotification,
            )
        }
    }
}
/** 整行可点击并有文本名称，箭头仅作装饰。 */
@Composable
private fun PermissionExpandToggle(expanded: Boolean, contentColor: Color, onToggle: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onToggle)
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(if (expanded) R.string.home_permission_collapse else R.string.home_permission_expand),
            style = MaterialTheme.typography.bodySmall,
            color = contentColor.copy(alpha = 0.7f),
        )
        Icon(
            imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = contentColor.copy(alpha = 0.7f),
        )
    }
}
/** 按原顺序展示可授权项，前台无障碍权限按运行模式门控。 */
@Composable
private fun PermissionExpandedList(
    permissionState: PermissionState,
    isShowAccessibility: Boolean,
    hasOemPowerHint: Boolean,
    contentColor: Color,
    onRequestOverlay: () -> Unit,
    onRequestStorage: () -> Unit,
    onRequestBatteryWhitelist: () -> Unit,
    onOpenOemDialog: () -> Unit,
    onRequestAccessibility: () -> Unit,
    onRequestNotification: () -> Unit,
) {
    Column {
        PermissionRow(stringResource(R.string.home_permission_overlay), permissionState.overlay, onRequestOverlay, contentColor = contentColor)
        PermissionRow(stringResource(R.string.home_permission_storage), permissionState.storage, onRequestStorage, contentColor = contentColor)
        PermissionRow(
            title = stringResource(R.string.home_permission_battery),
            granted = permissionState.batteryWhitelist,
            onClick = onRequestBatteryWhitelist,
            grantedText = stringResource(R.string.home_permission_battery_added),
            extraActionText = if (hasOemPowerHint) stringResource(R.string.home_permission_oem_settings) else null,
            onExtraAction = if (hasOemPowerHint) onOpenOemDialog else null,
            contentColor = contentColor,
        )
        if (isShowAccessibility) {
            PermissionRow(
                title = stringResource(R.string.home_permission_accessibility),
                granted = permissionState.accessibility,
                onClick = onRequestAccessibility,
                ungrantedText = stringResource(
                    if (permissionState.remoteAccessGranted) R.string.home_permission_quick_grant else R.string.home_permission_request,
                ),
                contentColor = contentColor,
            )
        }
        PermissionRow(stringResource(R.string.home_permission_notification), permissionState.notification, onRequestNotification, contentColor = contentColor)
    }
}
/** 已授权或授权中禁用申请，厂商设置作为独立可选入口。 */
@Composable
private fun PermissionRow(
    title: String,
    granted: Boolean,
    onClick: () -> Unit,
    isLoading: Boolean = false,
    grantedText: String = stringResource(R.string.home_permission_granted),
    ungrantedText: String = stringResource(R.string.home_permission_request),
    extraActionText: String? = null,
    onExtraAction: (() -> Unit)? = null,
    contentColor: Color,
) {
    Row(
        modifier = Modifier.fillMaxWidth().height(32.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = contentColor, modifier = Modifier.weight(1f, fill = false))
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (extraActionText != null && onExtraAction != null) {
                TextButton(onClick = onExtraAction, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                    Text(text = extraActionText)
                }
            }
            TextButton(onClick = onClick, enabled = !granted && !isLoading, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                if (isLoading) PageCircularProgressIndicator(size = 16.dp)
                else Text(text = if (granted) grantedText else ungrantedText)
            }
        }
    }
}
/** 厂商保活说明保留应用详情和自启动设置入口。 */
@Composable
private fun OemPowerHintDialog(context: Context, hintRes: Int, onDismiss: () -> Unit) {
    val oemAutoStart = remember(context) { AutoStartHelper.resolveTarget(context) as? AutoStartTarget.Oem }
    OpaqueTheme {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.home_permission_oem_dialog_title)) },
            text = { Text(stringResource(hintRes)) },
            confirmButton = {
                TextButton(onClick = { AutoStartHelper.launch(context, AutoStartTarget.AppDetails); onDismiss() }) {
                    Text(stringResource(R.string.home_permission_oem_app_details))
                }
            },
            dismissButton = {
                Row {
                    if (oemAutoStart != null) {
                        TextButton(onClick = { AutoStartHelper.launch(context, oemAutoStart); onDismiss() }) {
                            Text(stringResource(R.string.home_permission_oem_autostart))
                        }
                    }
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
                }
            },
        )
    }
}
/** 前台模式专属区：分辨率切换、悬浮窗控制模式与悬浮窗开关（从原首页迁移）。 */
@Composable
internal fun HomeForegroundModeSection(
    overlayControlMode: OverlayControlMode,
    isShowControlOverlay: Boolean,
    isLoading: Boolean,
    onChangeTo16x9Resolution: () -> Unit,
    onResetResolution: () -> Unit,
    onControlOverlayModeChanged: (OverlayControlMode) -> Unit,
    onToggleOverlay: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ForegroundResolutionCard(onChangeTo16x9Resolution, onResetResolution)
        ForegroundOverlayModeCard(overlayControlMode, onControlOverlayModeChanged)
        Spacer(modifier = Modifier.height(4.dp))
        ForegroundOverlayToggleButton(isShowControlOverlay, isLoading, onToggleOverlay)
    }
}
/** 前台分辨率操作继续委托既有设备实现。 */
@Composable
private fun ForegroundResolutionCard(onChangeTo16x9Resolution: () -> Unit, onResetResolution: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = stringResource(R.string.home_resolution_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                maxItemsInEachRow = 2,
            ) {
                ResolutionButton(stringResource(R.string.home_resolution_apply_16_9), onChangeTo16x9Resolution, Modifier.weight(1f))
                ResolutionButton(stringResource(R.string.home_resolution_reset), onResetResolution, Modifier.weight(1f))
            }
        }
    }
}
/** 分辨率操作按钮保留单行居中标签。 */
@Composable
private fun ResolutionButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Button(
        onClick = onClick,
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        ),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
    ) {
        Text(text = text, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, maxLines = 1)
    }
}
/** 控制方式在无障碍与悬浮球间切换，不额外申请权限。 */
@Composable
private fun ForegroundOverlayModeCard(
    overlayControlMode: OverlayControlMode,
    onControlOverlayModeChanged: (OverlayControlMode) -> Unit,
) {
    val context = LocalContext.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_overlay_mode_title),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(
                        if (overlayControlMode == OverlayControlMode.ACCESSIBILITY)
                            R.string.home_overlay_mode_accessibility_desc
                        else R.string.home_overlay_mode_floatball_desc,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(context.overlayControlModeDisplayName(overlayControlMode), style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = overlayControlMode == OverlayControlMode.ACCESSIBILITY,
                    onCheckedChange = { isAcc ->
                        onControlOverlayModeChanged(
                            if (isAcc) OverlayControlMode.ACCESSIBILITY else OverlayControlMode.FLOAT_BALL,
                        )
                    },
                )
            }
        }
    }
}
/** 悬浮窗启停期间禁用重复操作，保留原有加载状态。 */
@Composable
private fun ForegroundOverlayToggleButton(
    isShowControlOverlay: Boolean,
    isLoading: Boolean,
    onToggleOverlay: () -> Unit,
) {
    Button(
        onClick = onToggleOverlay,
        modifier = Modifier.fillMaxWidth().height(56.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (isShowControlOverlay) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        ),
        shape = MaterialTheme.shapes.large,
    ) {
        if (isLoading) {
            PageCircularProgressIndicator(size = 20.dp, color = MaterialTheme.colorScheme.onPrimary)
        } else {
            Text(
                text = stringResource(if (isShowControlOverlay) R.string.home_overlay_close else R.string.home_overlay_open),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}
