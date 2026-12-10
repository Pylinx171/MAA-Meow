package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.repository.OperBoxRepository
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.extension.regular.InfrastRoomSelection
import com.aliothmoon.maameow.extension.regular.InfrastRoomTeams
import com.aliothmoon.maameow.extension.regular.InfrastTeamRepository
import com.aliothmoon.maameow.extension.regular.InfrastTeamSnapshot
import com.aliothmoon.maameow.extension.regular.RegularCountdownItem
import com.aliothmoon.maameow.extension.regular.RegularCountdownModule
import com.aliothmoon.maameow.extension.regular.RegularCountdownStore
import com.aliothmoon.maameow.extension.regular.RegularFiammettaPlanner
import com.aliothmoon.maameow.extension.regular.RegularInfrastShiftPlanner
import com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel
import com.aliothmoon.maameow.presentation.components.INumericField
import kotlinx.coroutines.delay
import org.koin.compose.koinInject

/**
 * 定期除草专用「基建换班」配置面板：
 * 6 张独立公告栏式卡片（一键收菜、无人机加速、礼尚往来、菲亚换心情、主力一队定时换班、二队换班）。
 */
@Composable
fun RegularInfrastConfigPanel(
    config: InfrastConfig,
    onConfigChange: (InfrastConfig) -> Unit,
    clientType: String = "",
    countdownStore: RegularCountdownStore = koinInject(),
    compositionService: MaaCompositionService = koinInject(),
    teamRepository: InfrastTeamRepository = koinInject(),
    operBoxRepository: OperBoxRepository = koinInject(),
    regularViewModel: com.aliothmoon.maameow.presentation.viewmodel.RegularWeedingViewModel = koinInject(),
) {
    val allItems by countdownStore.items.collectAsStateWithLifecycle()
    val execState by compositionService.state.collectAsStateWithLifecycle()
    val infrastItems = remember(allItems) {
        allItems.filter { it.module == RegularCountdownModule.INFRAST }.sortedBy { it.triggerAtMs }
    }
    val locked = (execState != MaaExecutionState.IDLE && execState != MaaExecutionState.ERROR) || infrastItems.isNotEmpty()
    val profileId = LocalTaskChainState.current?.profileId?.collectAsStateWithLifecycle()?.value
    val allSnaps by teamRepository.allSnapshots.collectAsStateWithLifecycle()
    val teamSnap = if (profileId != null) allSnaps[profileId] ?: InfrastTeamSnapshot() else InfrastTeamSnapshot()
    val operBoxSnap by operBoxRepository.snapshot.collectAsStateWithLifecycle()
    val hasFiammetta = remember(operBoxSnap) { RegularFiammettaPlanner.hasFiammetta(operBoxSnap) }
    val baseOperators = remember(teamSnap, operBoxSnap) {
        RegularFiammettaPlanner.extractBaseOperators(teamSnap, operBoxSnap)
    }
    var showDormFullDialog by remember { mutableStateOf(false) }

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val tickActive = infrastItems.isNotEmpty() || (teamSnap.fiammettaRecoverAtMs > nowMs)
    LaunchedEffect(tickActive) {
        while (tickActive) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    if (showDormFullDialog) {
        AlertDialog(
            onDismissRequest = { showDormFullDialog = false },
            title = { Text("候选主队说明") },
            text = { Text("当前所选干员数量已超过宿舍承载能力，继续勾选的队伍将被标记为候选主队") },
            confirmButton = {
                TextButton(onClick = { teamRepository.markCandidateHintShown(profileId); showDormFullDialog = false }) {
                    Text(stringResource(R.string.common_confirm))
                }
            },
        )
    }

    val harvestItems = remember(infrastItems) { infrastItems.filter { it.actionType == "HARVEST" } }
    val clueItems = remember(infrastItems) { infrastItems.filter { it.actionType == "CLUE_POLL" || it.actionType == "CLUE_EXCHANGE" } }
    val fiammettaItems = remember(infrastItems) { infrastItems.filter { it.actionType == "FIAMMETTA_SWAP" } }
    val shiftItems = remember(infrastItems) {
        infrastItems.filter { it.actionType == "SHIFT_OUT" || it.actionType == "SHIFT_BACK" || it.actionType == "SHIFT_BACK_RESCAN" }
    }
    val secondaryItems = remember(infrastItems) { infrastItems.filter { it.actionType == "SECONDARY_SHIFT" } }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (infrastItems.isNotEmpty()) {
            item {
                RegularInfrastCountdownHeader(
                    count = infrastItems.size,
                    onClear = { countdownStore.clearModule(RegularCountdownModule.INFRAST) },
                )
            }
        }
        item {
            RegularHarvestCard(config, locked, harvestItems, nowMs, onConfigChange)
        }
        item {
            RegularDroneSection(config, teamSnap,
                execState != MaaExecutionState.IDLE && execState != MaaExecutionState.ERROR,
                harvestItems, nowMs, onConfigChange, regularViewModel::onScanDroneProducts)
        }
        item {
            RegularClueReciprocitySection(config, profileId, clientType, locked, countdownStore, clueItems, nowMs, onConfigChange)
        }
        if (hasFiammetta) {
            item {
                RegularFiammettaSection(config, teamSnap, baseOperators, locked, fiammettaItems, nowMs, onConfigChange)
            }
        }
        item {
            RegularPrimaryShiftCard(
                config = config,
                profileId = profileId,
                teamSnap = teamSnap,
                locked = locked,
                shiftItems = shiftItems,
                nowMs = nowMs,
                countdownStore = countdownStore,
                teamRepository = teamRepository,
                onDormFull = { showDormFullDialog = true },
                onConfigChange = onConfigChange,
            )
        }
        item {
            RegularSecondaryShiftSection(config, teamSnap, locked, countdownStore, secondaryItems, nowMs, onConfigChange)
        }
    }
}

@Composable
private fun RegularHarvestCard(
    config: InfrastConfig,
    locked: Boolean,
    harvestItems: List<RegularCountdownItem>,
    nowMs: Long,
    onConfigChange: (InfrastConfig) -> Unit,
) {
    RegularInfrastFeatureCard(title = stringResource(R.string.regular_infrast_card_harvest)) {
        CheckBoxWithLabel(
            checked = config.regularHarvestEnabled,
            onCheckedChange = { if (!locked) onConfigChange(config.copy(regularHarvestEnabled = it)) },
            label = stringResource(R.string.regular_infrast_harvest),
            subtitle = stringResource(R.string.regular_infrast_harvest_desc),
            enabled = !locked,
            modifier = Modifier.fillMaxWidth(),
        )
        RegularHourMinuteSection(
            title = stringResource(R.string.regular_infrast_harvest_interval),
            hour = config.regularHarvestIntervalMinutes.coerceIn(10, 23 * 60 + 50) / 60,
            minute = (config.regularHarvestIntervalMinutes.coerceIn(10, 23 * 60 + 50) % 60 / 10) * 10,
            minuteStep = 10,
            minuteMax = 50,
            enabled = (config.regularHarvestEnabled || config.regularDroneEnabled) && !locked,
            locked = locked,
            onChange = { h, m ->
                onConfigChange(config.copy(regularHarvestIntervalMinutes = (h * 60 + m).coerceIn(10, 23 * 60 + 50)))
            },
        )
        harvestItems.forEach { RegularInfrastCountdownBadge(item = it, nowMs = nowMs) }
    }
}

@Composable
private fun RegularPrimaryShiftCard(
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
    val partition = remember(teamSnap) {
        RegularInfrastShiftPlanner.partitionPrimaryAndCandidateRooms(
            teamSnap.rooms, teamSnap.selections, teamSnap.selectionOrder, teamSnap.dormCapacity,
        )
    }
    val usedSlots = partition.primaryOpCount
    val remainingSlots = (teamSnap.dormCapacity - usedSlots).coerceAtLeast(0)

    RegularInfrastFeatureCard(title = stringResource(R.string.regular_infrast_card_shift)) {
        CheckBoxWithLabel(
            checked = config.regularShiftEnabled,
            onCheckedChange = { checked ->
                if (!locked) {
                    if (!checked) {
                        teamRepository.updatePendingShiftBackRooms(emptyList(), profileId)
                        teamRepository.updatePendingShiftOutRooms(emptyList(), profileId)
                        countdownStore.clearInfrastShiftCountdowns()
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
        shiftItems.forEach { RegularInfrastCountdownBadge(item = it, nowMs = nowMs) }
        if (teamSnap.rooms.isEmpty()) {
            Text(
                text = stringResource(R.string.regular_infrast_shift_need_scan),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                text = "主力 ${partition.primaryOpCount} 人 · 候选 ${partition.totalOpCount - partition.primaryOpCount} 人 · 宿舍余位 $remainingSlots/${teamSnap.dormCapacity}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
            )
            teamSnap.rooms.forEach { room ->
                RegularInfrastRoomCard(
                    room = room,
                    candidate = room.roomKey in partition.candidateRoomKeys,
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
}

/** 通用小时:分钟数值选择器（复用于轮询间隔与 24h 每日时刻）。 */
@Composable
internal fun RegularHourMinuteSection(
    title: String,
    hour: Int,
    minute: Int,
    minuteStep: Int,
    minuteMax: Int,
    enabled: Boolean,
    locked: Boolean,
    onChange: (Int, Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        Row(
            modifier = Modifier.alpha(if (enabled) 1f else 0.5f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            INumericField(
                value = hour,
                onValueChange = { if (enabled) onChange(it, minute) },
                minimum = 0,
                maximum = 23,
                valueFormat = "%02d",
                enabled = enabled,
                modifier = Modifier.width(60.dp).height(56.dp),
            )
            Text(":", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            INumericField(
                value = minute,
                onValueChange = { if (enabled) onChange(hour, it) },
                minimum = 0,
                maximum = minuteMax,
                increment = minuteStep,
                valueFormat = "%02d",
                enabled = enabled,
                modifier = Modifier.width(60.dp).height(56.dp),
            )
        }
        if (locked) {
            Text(
                text = stringResource(R.string.regular_infrast_harvest_locked_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 单个设施及其预设队列列表；右侧勾选为主力一队，>=3 队房间可额外指定目标二队。 */
@Composable
private fun RegularInfrastRoomCard(
    room: InfrastRoomTeams,
    candidate: Boolean,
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
                if (isPrimary && candidate) {
                    Text("候选主队", style = MaterialTheme.typography.labelSmall,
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
    }
}
