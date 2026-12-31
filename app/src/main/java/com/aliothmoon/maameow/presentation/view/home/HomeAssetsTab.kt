package com.aliothmoon.maameow.presentation.view.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.presentation.LocalInputFocusManager
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.repository.DepotSnapshot
import com.aliothmoon.maameow.extension.assets.EffectiveGachaCounts
import com.aliothmoon.maameow.extension.assets.GachaAssetsSnapshot
import com.aliothmoon.maameow.extension.assets.GachaAssetsStore
import com.aliothmoon.maameow.extension.assets.estimateLocalDraws
import com.aliothmoon.maameow.extension.assets.resolveEffectiveCounts
import com.aliothmoon.maameow.presentation.components.ItemIcon
import com.aliothmoon.maameow.presentation.components.textFieldHeightCap

/** 资产页以纵向列表承载卡片；折叠时不创建 WebView，后续资产卡可继续追加。 */
@Composable
fun HomeAssetsTab(
    profileId: String,
    snap: GachaAssetsSnapshot,
    depot: DepotSnapshot,
    store: GachaAssetsStore,
    modifier: Modifier = Modifier,
) {
    val inputFocusManager = LocalInputFocusManager.current
    val counts = resolveEffectiveCounts(snap, depot)
    var editing by remember(profileId) { mutableStateOf(false) }
    var editingPacks by remember(profileId) { mutableStateOf(false) }
    var expanded by remember(profileId) { mutableStateOf(false) }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                text = stringResource(R.string.home_assets_disclaimer),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            PackCountdownCard(snap = snap, onEdit = { editingPacks = true })
        }
        item {
            GachaBudgetCard(counts, snap, expanded, onEdit = { editing = true },
                onToggleExpand = {
                    // 先释放输入目标，再移除网页，避免键盘和焦点滞留。
                    if (expanded) inputFocusManager.clear(force = true)
                    expanded = !expanded
                },
                onSummary = { pool, summary -> store.updateYituliuSummary(profileId, pool, summary) })
        }
    }
    if (editing) {
        GachaInventoryDialog(counts, onDismiss = { editing = false }) { values ->
            store.updateManualCounts(profileId, values[0], values[1], values[3], values[2])
            editing = false
        }
    }
    if (editingPacks) {
        PackCountdownDialog(snap, onDismiss = { editingPacks = false }) { monthly, idPack, claimed ->
            store.updatePackCountdownsManual(profileId, monthly, idPack, claimed)
            editingPacks = false
        }
    }
}

/** 卡片保留库存与预算两行入口，展开时在卡内创建网页，折叠即释放。 */
@Composable
private fun GachaBudgetCard(
    counts: EffectiveGachaCounts,
    snap: GachaAssetsSnapshot,
    expanded: Boolean,
    onEdit: () -> Unit,
    onToggleExpand: () -> Unit,
    onSummary: (String, String) -> Unit,
) {
    val toggleLabel = stringResource(if (expanded) R.string.home_assets_collapse else R.string.home_assets_expand)
    val labels = gachaInventoryLabels()
    val numbers = listOf(counts.orundum, counts.originium, counts.tenTicket, counts.singleTicket)
    val itemIds = listOf("4003", "4002", "7004", "7003")
    val summary = if (snap.yituliuSummary.isNotBlank()) {
        if (snap.yituliuPoolName.isBlank()) snap.yituliuSummary
        else "${snap.yituliuPoolName} · ${snap.yituliuSummary}"
    } else stringResource(R.string.home_assets_local_estimate, estimateLocalDraws(counts))
    Card(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clickable(
                role = Role.Button, onClickLabel = stringResource(R.string.home_assets_edit), onClick = onEdit,
            ).heightIn(min = 56.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            itemIds.forEachIndexed { index, id ->
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center) {
                    ItemIcon(id, Modifier.size(28.dp), contentDescription = labels[index])
                    Text(numbers[index].toString(), maxLines = 1,
                        style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().clickable(
                role = Role.Button, onClickLabel = toggleLabel, onClick = onToggleExpand,
            ).heightIn(min = 48.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(summary, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown, toggleLabel)
        }
        if (expanded) {
            HorizontalDivider()
            YituliuGachaInlinePanel(counts, onCollapse = onToggleExpand, onSummary = onSummary)
        }
    }
}

/** 输入只接受 Int 范围内的非负整数；全部合法后一次保存，避免半份库存。 */
@Composable
private fun GachaInventoryDialog(
    counts: EffectiveGachaCounts,
    onDismiss: () -> Unit,
    onSave: (List<Int>) -> Unit,
) {
    val fields = remember { mutableStateListOf(
        counts.orundum.toString(), counts.originium.toString(),
        counts.tenTicket.toString(), counts.singleTicket.toString(),
    ) }
    val labels = gachaInventoryLabels()
    val values = fields.map { it.toIntOrNull()?.takeIf { value -> value >= 0 } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.home_assets_edit)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                fields.forEachIndexed { index, value ->
                    OutlinedTextField(
                        modifier = Modifier.fillMaxWidth().textFieldHeightCap(),
                        value = value,
                        onValueChange = { input ->
                            if (input.all { it in '0'..'9' }) fields[index] = input
                        },
                        label = { Text(labels[index]) }, singleLine = true,
                        isError = values[index] == null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(enabled = values.all { it != null }, onClick = { onSave(values.filterNotNull()) }) {
                Text(stringResource(R.string.home_assets_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.home_assets_cancel)) }
        },
    )
}

/** 图标无障碍描述与编辑输入使用同一组本地化物品名称。 */
@Composable
private fun gachaInventoryLabels(): List<String> = listOf(
    stringResource(R.string.home_assets_orundum), stringResource(R.string.home_assets_originium),
    stringResource(R.string.home_assets_ten_ticket), stringResource(R.string.home_assets_single_ticket),
)
