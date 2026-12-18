package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.extension.regular.InfrastTeamSnapshot
import com.aliothmoon.maameow.extension.regular.RegularCountdownItem
import com.aliothmoon.maameow.extension.regular.RegularFiammettaPlanner
import com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel
import com.aliothmoon.maameow.presentation.components.textFieldHeightCap
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 定期除草「菲亚换心情」独立卡片（开关、四目标选择、下次目标与倒计时/延后状态）。 */
@Composable
internal fun RegularFiammettaSection(
    config: InfrastConfig,
    teamSnap: InfrastTeamSnapshot,
    baseOperators: List<String>,
    locked: Boolean,
    fiammettaItems: List<RegularCountdownItem>,
    nowMs: Long,
    onConfigChange: (InfrastConfig) -> Unit,
) {
    var pickingSlot by remember { mutableStateOf<Int?>(null) }

    FiammettaPicker(config, baseOperators, pickingSlot, onConfigChange) { pickingSlot = null }

    RegularInfrastFeatureCard(title = stringResource(R.string.regular_infrast_card_fiammetta)) {
        CheckBoxWithLabel(
            checked = config.regularFiammettaEnabled,
            onCheckedChange = { if (!locked) onConfigChange(config.copy(regularFiammettaEnabled = it)) },
            label = stringResource(R.string.regular_infrast_fiammetta_enable),
            subtitle = stringResource(R.string.regular_infrast_fiammetta_desc),
            enabled = !locked,
            modifier = Modifier.fillMaxWidth(),
        )
        FiammettaTargets(config, teamSnap, baseOperators, locked, fiammettaItems, nowMs,
            onPick = { pickingSlot = it })
    }

}

/** 展示本页下一目标、延后状态与真实恢复时刻。 */
@Composable
private fun FiammettaStatusFooter(
    config: InfrastConfig,
    teamSnap: InfrastTeamSnapshot,
    fiammettaItems: List<RegularCountdownItem>,
    nowMs: Long,
) {
    val nextTarget = remember(config.regularFiammettaTarget1, config.regularFiammettaTarget2,
        config.regularFiammettaTarget3, config.regularFiammettaTarget4, teamSnap.fiammettaNextIndex) {
        RegularFiammettaPlanner.pickNextTarget(config, teamSnap.fiammettaNextIndex)?.first
    }
    if (!nextTarget.isNullOrBlank()) {
        Text(
            text = stringResource(R.string.regular_infrast_fiammetta_next_target, nextTarget),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    fiammettaItems.forEach { RegularInfrastCountdownBadge(item = it, nowMs = nowMs) }
    if (teamSnap.fiammettaDeferred || teamSnap.fiammettaRecoverAtMs > nowMs) {
        Text(
            text = if (teamSnap.fiammettaDeferred) stringResource(R.string.regular_infrast_fiammetta_deferred) else stringResource(R.string.regular_infrast_fiammetta_recovering),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (teamSnap.fiammettaRecoverAtMs > nowMs) {
            val eta = remember(teamSnap.fiammettaRecoverAtMs) {
                Instant.ofEpochMilli(teamSnap.fiammettaRecoverAtMs)
                    .atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("HH:mm"))
            }
            Text(
                text = stringResource(
                    R.string.regular_infrast_fiammetta_recover_eta,
                    formatRemainHms(teamSnap.fiammettaRecoverAtMs - nowMs),
                    eta,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 紧凑槽位显示空值提示，长干员名以单行省略避免撑破网格。 */
@Composable
private fun FiammettaTargetSelectorButton(
    label: String,
    value: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val display = value.ifBlank { stringResource(R.string.regular_infrast_fiammetta_empty_slot) }
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(
            text = "$label：$display",
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 带实时关键字搜索的基建在用干员选择弹窗。 */
@Composable
private fun SearchableOperatorPickerDialog(
    title: String,
    candidates: List<String>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var keyword by remember { mutableStateOf("") }
    val filtered = remember(candidates, keyword) {
        val q = keyword.trim()
        if (q.isEmpty()) candidates else candidates.filter { it.contains(q, ignoreCase = true) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = keyword,
                    onValueChange = { keyword = it },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.regular_infrast_fiammetta_search_hint)) },
                    modifier = Modifier.fillMaxWidth().textFieldHeightCap(),
                )
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
                    items(filtered, key = { it }) { name ->
                        Text(
                            text = name,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(name) }
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { onSelect("") }) {
                Text(stringResource(R.string.regular_infrast_fiammetta_clear))
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

/** 选择弹窗排除其他三个槽位，避免重复配置目标。 */
@Composable
private fun FiammettaPicker(
    config: InfrastConfig, baseOperators: List<String>, slotToPick: Int?,
    onConfigChange: (InfrastConfig) -> Unit, onDismiss: () -> Unit,
) {
    val slot = slotToPick?.takeIf { it in 1..4 } ?: return
    val targets = listOf(config.regularFiammettaTarget1, config.regularFiammettaTarget2,
        config.regularFiammettaTarget3, config.regularFiammettaTarget4)
    val excluded = targets.filterIndexed { index, _ -> index != slot - 1 }.map { it.trim() }
    val candidates = remember(baseOperators, excluded) { baseOperators.filterNot { it.trim() in excluded } }
    val titles = listOf(R.string.regular_infrast_fiammetta_target1, R.string.regular_infrast_fiammetta_target2,
        R.string.regular_infrast_fiammetta_target3, R.string.regular_infrast_fiammetta_target4)
    SearchableOperatorPickerDialog(
        title = stringResource(titles[slot - 1]), candidates = candidates,
        onSelect = { chosen ->
            onConfigChange(when (slot) {
                1 -> config.copy(regularFiammettaTarget1 = chosen)
                2 -> config.copy(regularFiammettaTarget2 = chosen)
                3 -> config.copy(regularFiammettaTarget3 = chosen)
                else -> config.copy(regularFiammettaTarget4 = chosen)
            })
            onDismiss()
        },
        onDismiss = onDismiss,
    )
}

/** 四目标与冷却状态分别展示；锁定时可查看但不能重新选择。 */
@Composable
private fun FiammettaTargets(
    config: InfrastConfig, teamSnap: InfrastTeamSnapshot, baseOperators: List<String>, locked: Boolean,
    fiammettaItems: List<RegularCountdownItem>, nowMs: Long, onPick: (Int) -> Unit,
) {
        if (config.regularFiammettaEnabled) {
            if (baseOperators.isEmpty()) {
                Text(
                    text = stringResource(R.string.regular_infrast_shift_need_scan),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val targets = listOf(config.regularFiammettaTarget1, config.regularFiammettaTarget2,
                    config.regularFiammettaTarget3, config.regularFiammettaTarget4)
                val labels = listOf(R.string.regular_infrast_fiammetta_slot1, R.string.regular_infrast_fiammetta_slot2,
                    R.string.regular_infrast_fiammetta_slot3, R.string.regular_infrast_fiammetta_slot4)
                repeat(2) { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        repeat(2) { col ->
                            val index = row * 2 + col
                            FiammettaTargetSelectorButton(
                                label = stringResource(labels[index]), value = targets[index], enabled = !locked,
                                onClick = { onPick(index + 1) }, modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            FiammettaStatusFooter(config, teamSnap, fiammettaItems, nowMs)
        }
}
