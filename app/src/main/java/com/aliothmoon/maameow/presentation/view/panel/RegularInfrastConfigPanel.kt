package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.repository.OperBoxRepository
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.extension.regular.InfrastTeamRepository
import com.aliothmoon.maameow.extension.regular.InfrastTeamSnapshot
import com.aliothmoon.maameow.extension.regular.belongsToProfile
import com.aliothmoon.maameow.extension.regular.RegularCountdownItem
import com.aliothmoon.maameow.extension.regular.RegularCountdownModule
import com.aliothmoon.maameow.extension.regular.RegularCountdownStore
import com.aliothmoon.maameow.extension.regular.RegularFiammettaPlanner
import com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel
import kotlinx.coroutines.delay
import org.koin.compose.koinInject

/** 定期基建配置入口：队伍和干员箱都订阅本页档案，倒计时仅用于锁定与展示。 */
@Composable
fun RegularInfrastConfigPanel(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit, clientType: String = "",
    countdownStore: RegularCountdownStore = koinInject(),
    compositionService: MaaCompositionService = koinInject(),
    teamRepository: InfrastTeamRepository = koinInject(), operBoxRepository: OperBoxRepository = koinInject(),
    regularViewModel: com.aliothmoon.maameow.presentation.viewmodel.RegularWeedingViewModel = koinInject(),
) {
    val allItems by countdownStore.items.collectAsStateWithLifecycle()
    val executingItem by countdownStore.executingItem.collectAsStateWithLifecycle()
    val execState by compositionService.state.collectAsStateWithLifecycle()
    val profileId = LocalTaskChainState.current?.profileId?.collectAsStateWithLifecycle()?.value
    val infrastItems = remember(allItems, profileId) { allItems.filter { it.module == RegularCountdownModule.INFRAST && it.belongsToProfile(profileId) } }
    val locked = execState != MaaExecutionState.IDLE && execState != MaaExecutionState.ERROR
    val allSnaps by teamRepository.allSnapshots.collectAsStateWithLifecycle()
    val teamSnap = allSnaps[profileId] ?: InfrastTeamSnapshot()
    val operFlow = remember(operBoxRepository, profileId) { operBoxRepository.snapshotsFor(profileId.orEmpty()) }
    val operBoxSnap by operFlow.collectAsStateWithLifecycle(profileId?.let(operBoxRepository::snapshotOf)
        ?: com.aliothmoon.maameow.data.repository.OperBoxSnapshot())
    val nowMs = regularInfrastNow(infrastItems.isNotEmpty() || teamSnap.fiammettaRecoverAtMs > System.currentTimeMillis())
    var showCandidateHint by remember(profileId) { mutableStateOf(false) }
    CandidateTeamHintDialog(showCandidateHint, onDismiss = { showCandidateHint = false }, onConfirm = {
        teamRepository.markCandidateHintShown(profileId); showCandidateHint = false
    })
    val running = locked || executingItem?.belongsToProfile(profileId) == true
    RegularInfrastSections(
        config = config,
        clientType = clientType,
        profileId = profileId,
        teamSnap = teamSnap,
        operBoxSnap = operBoxSnap,
        items = infrastItems,
        nowMs = nowMs,
        running = running,
        droneLocked = running || allItems.any { it.belongsToProfile(profileId) },
        store = countdownStore,
        teams = teamRepository,
        onConfigChange = onConfigChange,
        onCandidateHint = { showCandidateHint = true },
        onScan = regularViewModel::onScanDroneProducts,
        onRunClueNow = regularViewModel::onRunClueReciprocityNow,
    )
}

/** 只有需要展示倒计时时才每秒刷新，任务时间仍来自仓库绝对时间。 */
@Composable
private fun regularInfrastNow(active: Boolean): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(active) { while (active) { now = System.currentTimeMillis(); delay(1_000L) } }
    return now
}

/** 首次超过承载能力才提示；仅确认后记忆已读，取消不会静默吞掉提示。 */
@Composable
private fun CandidateTeamHintDialog(visible: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    if (!visible) return
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.regular_infrast_candidate_title)) },
        text = { Text(stringResource(R.string.regular_infrast_candidate_message)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.common_confirm)) } })
}

/** 六张独立卡片按功能分组；本档案有定期任务时无人机配置保持锁定。 */
@Composable
private fun RegularInfrastSections(
    config: InfrastConfig, clientType: String, profileId: String?, teamSnap: InfrastTeamSnapshot,
    operBoxSnap: com.aliothmoon.maameow.data.repository.OperBoxSnapshot,
    items: List<RegularCountdownItem>, nowMs: Long, running: Boolean, droneLocked: Boolean,
    store: RegularCountdownStore, teams: InfrastTeamRepository, onConfigChange: (InfrastConfig) -> Unit,
    onCandidateHint: () -> Unit,
    onScan: () -> Unit,
    onRunClueNow: () -> Unit,
) {
    val groups = com.aliothmoon.maameow.extension.regular.groupInfrastCountdowns(items)
    val locked = running || items.isNotEmpty()
    val baseOperators = remember(teamSnap, operBoxSnap) { RegularFiammettaPlanner.extractBaseOperators(teamSnap, operBoxSnap) }
    LazyColumn(Modifier.fillMaxSize().padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (items.isNotEmpty()) item { RegularInfrastCountdownHeader(items.size) { store.clearModule(RegularCountdownModule.INFRAST, profileId.orEmpty()) } }
        item { RegularHarvestCard(config, locked, groups.harvest, nowMs, onConfigChange) }
        item { RegularDroneSection(config, teamSnap, droneLocked, groups.harvest, nowMs, onConfigChange, onScan) }
        item {
            RegularClueReciprocitySection(
                config = config,
                profileId = profileId,
                clientType = clientType,
                locked = locked,
                running = running,
                countdownStore = store,
                clueItems = groups.clue,
                nowMs = nowMs,
                onConfigChange = onConfigChange,
                onRunNow = onRunClueNow,
            )
        }
        if (RegularFiammettaPlanner.hasFiammetta(operBoxSnap)) item {
            RegularFiammettaSection(config, teamSnap, baseOperators, locked, groups.fiammetta, nowMs, onConfigChange)
        }
        item { RegularPrimaryShiftCard(config, profileId, teamSnap, locked, groups.primaryShift, nowMs,
            store, teams, onCandidateHint, onConfigChange) }
        item { RegularSecondaryShiftSection(config, teamSnap, locked, store, groups.secondaryShift, nowMs, onConfigChange) }
    }
}

/** 收菜开关、轮询间隔与本模块倒计时展示。 */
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

