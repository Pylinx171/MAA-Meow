package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.extension.ClueReciprocity
import com.aliothmoon.maameow.extension.regular.RegularCountdownItem
import com.aliothmoon.maameow.extension.regular.RegularCountdownStore
import com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel

/** 定期除草「礼尚往来」独立卡片（开关、双时间框、倒计时与双账本好友列表）。 */
@Composable
internal fun RegularClueReciprocitySection(
    config: InfrastConfig,
    profileId: String?,
    clientType: String,
    locked: Boolean,
    running: Boolean,
    countdownStore: RegularCountdownStore,
    clueItems: List<RegularCountdownItem>,
    nowMs: Long,
    onConfigChange: (InfrastConfig) -> Unit,
    onRunNow: () -> Unit,
) {
    val context = LocalContext.current
    val hasCore = remember(context) { ClueReciprocity.isAvailable(context) }
    val supported = ClueReciprocity.supportsClient(clientType)
    val available = hasCore && supported
    val subtitle = when {
        !hasCore -> stringResource(R.string.pylinx_clue_reciprocity_unavailable)
        !supported -> stringResource(R.string.pylinx_clue_reciprocity_unsupported_client)
        else -> stringResource(R.string.regular_infrast_clue_desc)
    }
    val ledgerRevision by ClueReciprocity.stateRevision.collectAsStateWithLifecycle()
    val ledgerSummary = remember(context, profileId, clientType, ledgerRevision, available) {
        if (available) ClueReciprocity.readLedgerSummary(context, profileId, clientType)
        else ClueReciprocity.ClueLedgerSummary()
    }

    RegularInfrastFeatureCard(title = stringResource(R.string.regular_infrast_card_clue)) {
        ClueReciprocityToggle(config, profileId, locked, available, subtitle, countdownStore, onConfigChange)
        if (available) {
            ClueTimeInputs(config, locked, onConfigChange)
            OutlinedButton(
                onClick = onRunNow,
                enabled = config.regularClueReciprocityEnabled && !running,
            ) {
                Text(stringResource(R.string.regular_infrast_clue_run_now))
            }
            clueItems.forEach { RegularInfrastCountdownBadge(item = it, nowMs = nowMs) }
            ClueLedgerListsRow(ledgerSummary)
        }
    }
}

/** 轮询间隔与每日交流时刻分别保存，锁定时不允许改动。 */
@Composable
private fun ClueTimeInputs(
    config: InfrastConfig,
    locked: Boolean,
    onConfigChange: (InfrastConfig) -> Unit,
) {
    val pollMin = config.regularCluePollIntervalMinutes.coerceIn(10, 23 * 60 + 50)
    val timeEnabled = config.regularClueReciprocityEnabled && !locked
    RegularHourMinuteSection(
        title = stringResource(R.string.regular_infrast_clue_poll_interval),
        hour = pollMin / 60,
        minute = (pollMin % 60 / 10) * 10,
        minuteStep = 10,
        minuteMax = 50,
        enabled = timeEnabled,
        locked = false,
        onChange = { h, m ->
            onConfigChange(config.copy(regularCluePollIntervalMinutes = (h * 60 + m).coerceIn(10, 23 * 60 + 50)))
        },
    )
    RegularHourMinuteSection(
        title = stringResource(R.string.regular_infrast_clue_exchange_time),
        hour = config.regularClueExchangeHour.coerceIn(0, 23),
        minute = config.regularClueExchangeMinute.coerceIn(0, 59),
        minuteStep = 1,
        minuteMax = 59,
        enabled = timeEnabled,
        locked = false,
        onChange = { h, m ->
            onConfigChange(config.copy(regularClueExchangeHour = h, regularClueExchangeMinute = m))
        },
    )
}

/** 并排展示两本账；隐藏姓名保留次数，眼睛按钮描述当前可执行动作。 */
@Composable
internal fun ClueLedgerListsRow(summary: ClueReciprocity.ClueLedgerSummary) {
    val context = LocalContext.current
    val revision by ClueReciprocity.stateRevision.collectAsStateWithLifecycle()
    val hideNames = remember(context, revision) { ClueReciprocity.isFriendNamesHidden(context) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ClueFriendListBox(
                title = stringResource(R.string.regular_infrast_clue_sent_pending_title),
                items = summary.sentPending,
                hideNames = hideNames,
                modifier = Modifier.weight(1f),
            )
            ClueFriendListBox(
                title = stringResource(R.string.regular_infrast_clue_received_pending_title),
                items = summary.receivedUnreciprocated,
                hideNames = hideNames,
                modifier = Modifier.weight(1f),
            )
        }
        IconButton(
            onClick = { ClueReciprocity.setFriendNamesHidden(context, !hideNames) },
            modifier = Modifier.size(32.dp),
        ) {
            Icon(
                painter = painterResource(if (hideNames) R.drawable.ic_eye_closed else R.drawable.ic_eye_open),
                contentDescription = stringResource(
                    if (hideNames) R.string.regular_infrast_clue_show_names else R.string.regular_infrast_clue_hide_names
                ),
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 仅渲染账本数据，好友脱敏格式由协议层统一维护。 */
@Composable
private fun ClueFriendListBox(
    title: String,
    items: List<ClueReciprocity.ClueFriendCount>,
    hideNames: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(text = title, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
        if (items.isEmpty()) {
            Text(
                text = stringResource(R.string.regular_infrast_clue_list_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 120.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items.forEach { entry ->
                    Text(
                        text = ClueReciprocity.formatFriendCountEntry(entry, hideNames),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

/** 取消礼尚往来时同步清理其账本与倒计时，其他模块保持不动。 */
@Composable
private fun ClueReciprocityToggle(
    config: InfrastConfig, profileId: String?, locked: Boolean, available: Boolean, subtitle: String,
    countdownStore: RegularCountdownStore, onConfigChange: (InfrastConfig) -> Unit,
) {
    val context = LocalContext.current
    CheckBoxWithLabel(
        checked = config.regularClueReciprocityEnabled,
        onCheckedChange = { checked ->
            if (locked || !available) return@CheckBoxWithLabel
            if (!checked && config.regularClueReciprocityEnabled) {
                ClueReciprocity.resetLedgers(context, "regular_unchecked")
                countdownStore.clearInfrastClueCountdowns(profileId.orEmpty())
            }
            onConfigChange(config.copy(regularClueReciprocityEnabled = checked))
        },
        label = stringResource(R.string.regular_infrast_clue_enable),
        subtitle = subtitle,
        enabled = available && !locked,
        modifier = Modifier.fillMaxWidth(),
    )
}
