package com.aliothmoon.maameow.presentation.view.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.extension.assets.GachaAssetsSnapshot
import com.aliothmoon.maameow.extension.assets.computeRemainingServerDays
import com.aliothmoon.maameow.presentation.components.textFieldHeightCap

/** 展示月卡与 ID 信息更新礼包倒计时，位于合成玉卡片上方并支持点击手动修正。 */
@Composable
internal fun PackCountdownCard(snap: GachaAssetsSnapshot, onEdit: () -> Unit) {
    val monthlyRem = computeRemainingServerDays(snap.monthlyCardDays, snap.monthlyCardUpdatedAtMs)
    val idPackRem = computeRemainingServerDays(snap.idInfoPackDays, snap.idInfoPackUpdatedAtMs)
    val monthlyText = when {
        monthlyRem == null -> stringResource(R.string.home_assets_countdown_unsynced)
        monthlyRem <= 0 -> stringResource(R.string.home_assets_monthly_inactive)
        else -> stringResource(R.string.home_assets_days_remaining, monthlyRem)
    }
    val idPackText = when {
        idPackRem == null -> stringResource(R.string.home_assets_countdown_unsynced)
        snap.idInfoPackClaimed && idPackRem > 0 ->
            stringResource(R.string.home_assets_id_pack_claimed_days, idPackRem)
        snap.idInfoPackClaimed -> stringResource(R.string.home_assets_id_pack_claimed)
        idPackRem <= 0 -> stringResource(R.string.home_assets_id_pack_expired)
        else -> stringResource(R.string.home_assets_id_pack_days_expire, idPackRem)
    }
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().clickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.home_assets_pack_edit),
                onClick = onEdit,
            ).padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CountdownRow(stringResource(R.string.home_assets_monthly_card), monthlyText)
            HorizontalDivider()
            CountdownRow(stringResource(R.string.home_assets_id_info_pack), idPackText)
        }
    }
}

@Composable
private fun CountdownRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 手动补录或修正月卡剩余天数、ID 信息更新礼包剩余天数及已领取状态。 */
@Composable
internal fun PackCountdownDialog(
    snap: GachaAssetsSnapshot,
    onDismiss: () -> Unit,
    onSave: (monthlyDays: Int?, idPackDays: Int?, idPackClaimed: Boolean) -> Unit,
) {
    val initMonthly = computeRemainingServerDays(snap.monthlyCardDays, snap.monthlyCardUpdatedAtMs)
    val initIdPack = computeRemainingServerDays(snap.idInfoPackDays, snap.idInfoPackUpdatedAtMs)
    var monthlyInput by remember { mutableStateOf(initMonthly?.takeIf { it >= 0 }?.toString().orEmpty()) }
    var idPackInput by remember { mutableStateOf(initIdPack?.takeIf { it >= 0 }?.toString().orEmpty()) }
    var idPackClaimed by remember { mutableStateOf(snap.idInfoPackClaimed) }
    val monthlyVal = if (monthlyInput.isEmpty()) null else monthlyInput.toIntOrNull()?.takeIf { it in 0..3650 }
    val idPackVal = if (idPackInput.isEmpty()) null else idPackInput.toIntOrNull()?.takeIf { it in 0..3650 }
    val valid = (monthlyInput.isEmpty() || monthlyVal != null) && (idPackInput.isEmpty() || idPackVal != null)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.home_assets_pack_edit)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth().textFieldHeightCap(),
                    value = monthlyInput,
                    onValueChange = { if (it.all { c -> c in '0'..'9' }) monthlyInput = it },
                    label = { Text(stringResource(R.string.home_assets_monthly_card_days_hint)) },
                    singleLine = true,
                    isError = monthlyInput.isNotEmpty() && monthlyVal == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth().textFieldHeightCap(),
                    value = idPackInput,
                    onValueChange = { if (it.all { c -> c in '0'..'9' }) idPackInput = it },
                    label = { Text(stringResource(R.string.home_assets_id_pack_days_hint)) },
                    singleLine = true,
                    isError = idPackInput.isNotEmpty() && idPackVal == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.home_assets_id_pack_claimed), Modifier.weight(1f))
                    Switch(checked = idPackClaimed, onCheckedChange = { idPackClaimed = it })
                }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = { onSave(monthlyVal, idPackVal, idPackClaimed) }) {
                Text(stringResource(R.string.home_assets_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.home_assets_cancel)) }
        },
    )
}
