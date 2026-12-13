package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.presentation.components.textFieldHeightCap
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.extension.regular.*

/** 无人机主备设施配置：编辑不改现有倒计时；执行期间锁定，扫描只读取产物。 */
@Composable
internal fun RegularDroneSection(
    config: InfrastConfig, teamSnap: InfrastTeamSnapshot, locked: Boolean,
    harvestItems: List<RegularCountdownItem>, nowMs: Long,
    onConfigChange: (InfrastConfig) -> Unit, onScan: () -> Unit,
) {
    val rooms = teamSnap.rooms.filter { it.roomKey.startsWith("贸易站#") || it.roomKey.startsWith("制造站#") }
    RegularInfrastFeatureCard(title = stringResource(R.string.regular_infrast_card_drone)) {
        com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel(
            checked = config.regularDroneEnabled,
            onCheckedChange = { onConfigChange(config.copy(regularDroneEnabled = it)) },
            label = stringResource(R.string.regular_infrast_drone_enable), enabled = !locked,
        )
        com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel(
            checked = config.regularDronePrimaryOnly,
            onCheckedChange = { onConfigChange(config.copy(regularDronePrimaryOnly = it)) },
            label = stringResource(R.string.regular_infrast_drone_primary_only),
            enabled = config.regularDroneEnabled && !locked,
        )
        DroneFacilityField(stringResource(R.string.regular_infrast_drone_target_label),
            RegularDronePlanner.targetRoomKey(config, rooms), config.regularDroneTargetThreshold,
            rooms, config.regularDroneEnabled && !locked,
            { onConfigChange(config.copy(regularDroneTargetRoomKey = it)) },
            { onConfigChange(config.copy(regularDroneTargetThreshold = it)) })
        DroneFacilityField(stringResource(R.string.regular_drone_fallback),
            config.regularDroneFallbackRoomKey, config.regularDroneFallbackThreshold,
            rooms, config.regularDroneEnabled && !locked,
            { onConfigChange(config.copy(regularDroneFallbackRoomKey = it)) },
            { onConfigChange(config.copy(regularDroneFallbackThreshold = it)) })
        OutlinedButton(onClick = onScan, enabled = !locked) {
            Text(stringResource(R.string.regular_drone_rescan))
        }
        Text(stringResource(R.string.regular_infrast_drone_follow_hint), style = MaterialTheme.typography.bodySmall)
        harvestItems.forEach { RegularInfrastCountdownBadge(item = it, nowMs = nowMs) }
    }
}

/** 主备选择使用同一个明确字段，阈值只对贸易站展示和生效。 */
@Composable
private fun DroneFacilityField(
    label: String, key: String, threshold: Int, rooms: List<InfrastRoomTeams>, enabled: Boolean,
    onRoom: (String) -> Unit, onThreshold: (Int) -> Unit,
) {
    var choosing by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) choosing = false }
    if (choosing) AlertDialog(
        onDismissRequest = { choosing = false }, title = { Text(label) },
        text = { Column {
            rooms.forEach { room -> TextButton(enabled = enabled, onClick = { if (enabled) onRoom(room.roomKey); choosing = false }) { Text(room.displayName) } }
            if (rooms.isEmpty()) Text(stringResource(R.string.regular_infrast_shift_need_scan))
        } },
        confirmButton = { TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.common_cancel)) } },
    )
    OutlinedButton(onClick = { choosing = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text("$label：${rooms.firstOrNull { it.roomKey == key }?.displayName ?: key}")
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.regular_drone_product,
            droneProductLabel(rooms.firstOrNull { it.roomKey == key }?.product.orEmpty())),
            modifier = Modifier.weight(1f).padding(top = 12.dp), style = MaterialTheme.typography.bodySmall)
        if (key.startsWith("贸易站#")) {
            DroneThresholdField(key, threshold, enabled, onThreshold, Modifier.weight(1f))
        }
    }
}

/** 编辑过程中保留本地文本和光标；失焦后才以已保存值校正空输入。 */
@Composable
private fun DroneThresholdField(
    key: String, threshold: Int, enabled: Boolean, onThreshold: (Int) -> Unit, modifier: Modifier,
) {
    var text by remember(key) { mutableStateOf(threshold.toString()) }
    var focused by remember(key) { mutableStateOf(false) }
    LaunchedEffect(threshold, focused) {
        if (!focused) text = threshold.toString()
    }
    OutlinedTextField(value = text, onValueChange = { value ->
        if (value.all { it.isDigit() } && value.length <= 9) {
            text = value
            value.toIntOrNull()?.let(onThreshold)
        }
    }, label = { Text(stringResource(R.string.regular_drone_threshold)) },
        enabled = enabled, singleLine = true,
        modifier = modifier.textFieldHeightCap().onFocusChanged { focused = it.isFocused },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}

/** 产物标识由 Core 返回；未知值统一提示待识别，不展示协议术语。 */
@Composable
internal fun droneProductLabel(product: String): String = stringResource(when (product) {
    "Money", "PureGold" -> R.string.regular_drone_gold
    "SyntheticJade", "OriginStone" -> R.string.regular_drone_shard
    "CombatRecord" -> R.string.regular_drone_record
    "Chip" -> R.string.regular_drone_chip
    else -> R.string.regular_drone_unknown
})

/** 用决策携带的真实设施、产物和库存渲染三语警告，避免用户猜测缺货位置。 */
@Composable
internal fun formatDroneWarning(decision: RegularDronePlanner.Decision): String = when (decision.warning) {
    RegularDronePlanner.Warning.DEPOT -> stringResource(R.string.regular_drone_depot_due)
    RegularDronePlanner.Warning.PRODUCT -> stringResource(R.string.regular_drone_product_due, decision.targetRoomName)
    RegularDronePlanner.Warning.CHANGE_PRODUCT -> stringResource(R.string.regular_drone_change_product,
        decision.targetRoomName, droneProductLabel(decision.targetProduct), decision.currentStock,
        decision.threshold, decision.fallbackRoomName, droneProductLabel(decision.fallbackProduct))
    RegularDronePlanner.Warning.LOW_STOCK -> stringResource(R.string.regular_drone_low_stock,
        decision.targetRoomName, droneProductLabel(decision.targetProduct), decision.currentStock, decision.threshold)
    RegularDronePlanner.Warning.NONE -> ""
}
