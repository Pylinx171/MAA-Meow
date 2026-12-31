package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import com.aliothmoon.maameow.extension.regular.InfrastRoomSelection
import com.aliothmoon.maameow.extension.regular.InfrastRoomTeams
import com.aliothmoon.maameow.extension.regular.InfrastTeamRepository
import com.aliothmoon.maameow.extension.regular.InfrastTeamSnapshot
import com.aliothmoon.maameow.extension.regular.RegularCountdownItem
import com.aliothmoon.maameow.extension.regular.RegularCountdownStore
import com.aliothmoon.maameow.extension.regular.RegularInfrastShiftPlanner
import com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel
import org.koin.compose.koinInject

/** 主力一队换班、候选队提示与预设队列选择；配置修改始终写入捕获的档案。 */
@Composable
internal fun RegularPrimaryShiftCard(
    config: InfrastConfig,
    profileId: String?,
    teamSnap: InfrastTeamSnapshot,
    locked: Boolean,
    shiftItems: List<RegularCountdownItem>,
    nowMs: Long,
    countdownStore: RegularCountdownStore,
    teamRepository: InfrastTeamRepository,
    onDormFull: () -> Unit,
    onConfigChange: (InfrastConfig) -> Unit,
) {
    val resourceDataManager: ResourceDataManager = koinInject()
    val knownOperators by resourceDataManager.operators.collectAsState()
    LaunchedEffect(teamSnap.syncTimeMillis, knownOperators.size, profileId) {
        if (teamSnap.rooms.isNotEmpty() && knownOperators.isNotEmpty()) {
            teamRepository.sanitizeStoredOperators(knownOperators.values.map { it.name }, profileId)
        }
    }
    val partition = remember(teamSnap) {
        RegularInfrastShiftPlanner.partitionPrimaryAndCandidateRooms(
            teamSnap.rooms, teamSnap.selections, teamSnap.selectionOrder, teamSnap.dormCapacity,
        )
    }
    val usedSlots = partition.primaryOpCount
    val remainingSlots = (teamSnap.dormCapacity - usedSlots).coerceAtLeast(0)

    RegularInfrastFeatureCard(title = stringResource(R.string.regular_infrast_card_shift)) {
        RegularPrimaryShiftOptions(config, profileId, locked, countdownStore, teamRepository, onConfigChange)
        shiftItems.forEach { RegularInfrastCountdownBadge(item = it, nowMs = nowMs) }
        RegularPrimaryRooms(teamSnap, profileId, locked, partition, remainingSlots, teamRepository, onDormFull)
    }
}

/** 开关与时间各自保留原数据语义；取消定时仅清理本页换班任务。 */
@Composable
private fun RegularPrimaryShiftOptions(
    config: InfrastConfig, profileId: String?, locked: Boolean,
    countdownStore: RegularCountdownStore, teamRepository: InfrastTeamRepository,
    onConfigChange: (InfrastConfig) -> Unit,
) {
        CheckBoxWithLabel(
            checked = config.regularShiftEnabled,
            onCheckedChange = { checked ->
                if (!locked) {
                    if (!checked) {
                        teamRepository.updatePendingShiftBackRooms(emptyList(), profileId)
                        teamRepository.updatePendingShiftOutRooms(emptyList(), profileId)
                        countdownStore.clearInfrastShiftCountdowns(profileId.orEmpty())
                    }
                    onConfigChange(config.copy(regularShiftEnabled = checked))
                }
            },
            label = stringResource(R.string.regular_infrast_shift_enable),
            subtitle = stringResource(R.string.regular_infrast_shift_desc),
            enabled = !locked,
            modifier = Modifier.fillMaxWidth(),
        )
        RegularHourMinuteSection(
            title = stringResource(R.string.regular_infrast_shift_time),
            hour = config.regularShiftHour.coerceIn(0, 23),
            minute = config.regularShiftMinute.coerceIn(0, 59),
            minuteStep = 1,
            minuteMax = 59,
            enabled = config.regularShiftEnabled && !locked,
            locked = false,
            onChange = { h, m -> onConfigChange(config.copy(regularShiftHour = h, regularShiftMinute = m)) },
        )
}

/** 按已识别的主队/候选分区展示房间，不以界面顺序重算执行优先级。 */
@Composable
private fun RegularPrimaryRooms(
    teamSnap: InfrastTeamSnapshot, profileId: String?, locked: Boolean,
    partition: com.aliothmoon.maameow.extension.regular.PrimaryCandidatePartition, remainingSlots: Int,
    teamRepository: InfrastTeamRepository, onDormFull: () -> Unit,
) {
    if (teamSnap.rooms.isEmpty()) {
        Text(
            text = stringResource(R.string.regular_infrast_shift_need_scan),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        Text(
            text = stringResource(R.string.regular_infrast_primary_summary, partition.primaryOpCount,
                partition.totalOpCount - partition.primaryOpCount, remainingSlots, teamSnap.dormCapacity),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium,
        )
        teamSnap.rooms.forEach { room ->
            RegularInfrastRoomCard(
                room = room,
                candidateIndex = partition.candidateRoomKeys.indexOf(room.roomKey) + 1,
                selection = teamSnap.selections[room.roomKey] ?: InfrastRoomSelection(),
                enabled = !locked,
                onSelectionChange = { updated ->
                    if (updated.primaryQueueIndex > 0 && teamSnap.dormCapacity > 0) {
                        val nextUsed = RegularInfrastShiftPlanner.countSelectedRestingOperators(
                            teamSnap.rooms,
                            teamSnap.selections + (room.roomKey to updated),
                        )
                        if (nextUsed > teamSnap.dormCapacity && !teamSnap.hasShownCandidateHint) onDormFull()
                    }
                    teamRepository.updateSelection(room.roomKey, updated, profileId)
                },
            )
        }
    }
}
/** 候选编号沿用规划器顺序；右侧勾选主力，三队以上可另选目标二队。 */
@Composable
private fun RegularInfrastRoomCard(
    room: InfrastRoomTeams,
    candidateIndex: Int,
    selection: InfrastRoomSelection,
    enabled: Boolean,
    onSelectionChange: (InfrastRoomSelection) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(text = room.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        room.teams.forEach { team ->
            RegularInfrastTeamRow(room, team, candidateIndex, selection, enabled, onSelectionChange)
        }
    }
}

/** 每行的主队勾选与二队选择互斥；候选标记只改变展示、不改队伍 ID。 */
@Composable
private fun RegularInfrastTeamRow(
    room: InfrastRoomTeams, team: com.aliothmoon.maameow.extension.regular.InfrastTeamRecord,
    candidateIndex: Int, selection: InfrastRoomSelection, enabled: Boolean,
    onSelectionChange: (InfrastRoomSelection) -> Unit,
) {
    val isPrimary = selection.primaryQueueIndex == team.queueIndex
    val isSecondary = selection.secondaryQueueIndex == team.queueIndex
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = stringResource(R.string.regular_infrast_shift_queue_prefix, team.queueIndex) +
                team.operators.joinToString(", "),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f).padding(end = 6.dp),
        )
        if (isPrimary && candidateIndex > 0) {
            Text(stringResource(R.string.regular_infrast_candidate_tag, candidateIndex), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.background(MaterialTheme.colorScheme.secondaryContainer,
                    RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 3.dp))
        }
        if (room.teams.size >= 3 && selection.primaryQueueIndex > 0 && !isPrimary) {
            FilterChip(
                selected = isSecondary,
                enabled = enabled,
                onClick = {
                    onSelectionChange(
                        selection.copy(secondaryQueueIndex = if (isSecondary) 0 else team.queueIndex)
                    )
                },
                label = { Text(stringResource(R.string.regular_infrast_shift_secondary_tag), style = MaterialTheme.typography.labelSmall) },
            )
        }
        Checkbox(
            checked = isPrimary,
            enabled = enabled,
            onCheckedChange = { checked ->
                val nextPrimary = if (checked) team.queueIndex else 0
                val nextSec = if (selection.secondaryQueueIndex == nextPrimary) 0 else selection.secondaryQueueIndex
                onSelectionChange(InfrastRoomSelection(nextPrimary, nextSec))
            },
        )
    }
}
