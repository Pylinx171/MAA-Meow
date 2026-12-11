package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.extension.regular.InfrastTeamSnapshot
import com.aliothmoon.maameow.extension.regular.RegularCountdownItem
import com.aliothmoon.maameow.extension.regular.RegularCountdownStore
import com.aliothmoon.maameow.extension.regular.RegularInfrastShiftPlanner
import com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel

/** 定期除草「二队定时换班」独立卡片：定时轮换未勾选主力一队的基建房间。 */
@Composable
internal fun RegularSecondaryShiftSection(
    config: InfrastConfig,
    teamSnap: InfrastTeamSnapshot,
    locked: Boolean,
    countdownStore: RegularCountdownStore,
    countdownItems: List<RegularCountdownItem>,
    nowMs: Long,
    onConfigChange: (InfrastConfig) -> Unit,
) {
    val profileId = LocalTaskChainState.current?.profileId?.collectAsStateWithLifecycle()?.value
    val targetRooms = remember(teamSnap.rooms, teamSnap.selections) {
        RegularInfrastShiftPlanner.collectSecondaryShiftRooms(teamSnap.rooms, teamSnap.selections)
    }

    RegularInfrastFeatureCard(title = stringResource(R.string.regular_infrast_card_secondary_shift)) {
        CheckBoxWithLabel(
            checked = config.regularSecondaryShiftEnabled,
            onCheckedChange = { checked ->
                if (locked) return@CheckBoxWithLabel
                if (!checked) countdownStore.clearInfrastSecondaryShiftCountdowns(profileId.orEmpty())
                onConfigChange(config.copy(regularSecondaryShiftEnabled = checked))
            },
            label = stringResource(R.string.regular_infrast_secondary_shift_enable),
            subtitle = stringResource(R.string.regular_infrast_secondary_shift_desc),
            enabled = !locked,
            modifier = Modifier.fillMaxWidth(),
        )
        SecondaryShiftTimes(config, locked, onConfigChange)
        Text(
            text = if (targetRooms.isEmpty()) {
                stringResource(R.string.regular_infrast_secondary_shift_rooms_empty)
            } else {
                stringResource(
                    R.string.regular_infrast_secondary_shift_rooms_summary,
                    targetRooms.joinToString("、") { it.displayName },
                )
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        countdownItems.forEach { RegularInfrastCountdownBadge(item = it, nowMs = nowMs) }
    }
}

/** 二队两个每日时刻独立配置，第二时刻可关闭，不覆盖第一时刻。 */
@Composable
private fun SecondaryShiftTimes(config: InfrastConfig, locked: Boolean, onConfigChange: (InfrastConfig) -> Unit) {
        RegularHourMinuteSection(
            title = stringResource(R.string.regular_secondary_shift_time_slot, 1),
            hour = config.regularSecondaryShiftHour.coerceIn(0, 23),
            minute = config.regularSecondaryShiftMinute.coerceIn(0, 59),
            minuteStep = 1,
            minuteMax = 59,
            enabled = config.regularSecondaryShiftEnabled && !locked,
            locked = false,
            onChange = { h, m ->
                onConfigChange(config.copy(regularSecondaryShiftHour = h, regularSecondaryShiftMinute = m))
            },
        )
        CheckBoxWithLabel(
            checked = config.regularSecondaryShift2Enabled,
            onCheckedChange = { enabled ->
                onConfigChange(config.copy(regularSecondaryShift2Enabled = enabled))
            },
            label = stringResource(R.string.regular_secondary_shift_time_slot, 2),
            enabled = config.regularSecondaryShiftEnabled && !locked,
        )
        RegularHourMinuteSection(
            title = stringResource(R.string.regular_secondary_shift_time_slot, 2), hour = config.regularSecondaryShiftHour2,
            minute = config.regularSecondaryShiftMinute2, minuteStep = 1, minuteMax = 59,
            enabled = config.regularSecondaryShiftEnabled && config.regularSecondaryShift2Enabled && !locked,
            locked = false, onChange = { h, m ->
                onConfigChange(config.copy(regularSecondaryShiftHour2 = h, regularSecondaryShiftMinute2 = m))
            },
        )
}
