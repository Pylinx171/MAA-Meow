package com.aliothmoon.maameow.presentation.view.panel.fight

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import com.aliothmoon.maameow.R
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.data.model.FightConfig
import com.aliothmoon.maameow.extension.regular.*
import com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel
import com.aliothmoon.maameow.presentation.view.panel.LocalTaskChainState
import com.aliothmoon.maameow.presentation.view.panel.RegularHourMinuteSection
import com.aliothmoon.maameow.presentation.view.panel.RegularInfrastCountdownBadge
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/** 仅在定期除草内展示每日理智启动器；关闭时只清本模块，不影响其他定时。 */
@Composable
internal fun RegularFightScheduleSection(
    config: FightConfig,
    onConfigChange: (FightConfig) -> Unit,
    store: RegularCountdownStore = koinInject(),
) {
    val all by store.items.collectAsStateWithLifecycle()
    val profileId = LocalTaskChainState.current?.profileId?.collectAsStateWithLifecycle()?.value
    val items = all.filter { it.module == RegularCountdownModule.FIGHT && it.belongsToProfile(profileId) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(items.isNotEmpty()) {
        while (items.isNotEmpty()) { now = System.currentTimeMillis(); delay(1_000L) }
    }
    Column {
        CheckBoxWithLabel(checked = config.regularScheduleEnabled, label = stringResource(R.string.regular_fight_schedule_enable),
            onCheckedChange = { enabled ->
                if (!enabled) store.clearModule(RegularCountdownModule.FIGHT, profileId.orEmpty())
                onConfigChange(config.copy(regularScheduleEnabled = enabled))
            })
        RegularFightScheduleTimes(config, onConfigChange)
        items.forEach { RegularInfrastCountdownBadge(it, now) }
    }
}

/** 两个时间点采用相同纯时间语义，第二时间点可单独关闭。 */
@Composable
private fun RegularFightScheduleTimes(config: FightConfig, onConfigChange: (FightConfig) -> Unit) {
    val scope = rememberCoroutineScope()
    val profileId = LocalTaskChainState.current?.profileId?.collectAsStateWithLifecycle()?.value
    val store: RegularCountdownStore = koinInject()
    RegularHourMinuteSection(title = stringResource(R.string.regular_fight_schedule_time_slot, 1), hour = config.regularScheduleHour1,
        minute = config.regularScheduleMinute1, minuteStep = 1, minuteMax = 59,
        enabled = config.regularScheduleEnabled, locked = false,
        onChange = { h, m -> onConfigChange(config.copy(regularScheduleHour1 = h, regularScheduleMinute1 = m)) })
    CheckBoxWithLabel(checked = config.regularSchedule2Enabled, label = stringResource(R.string.regular_fight_schedule_time_slot, 2),
        enabled = config.regularScheduleEnabled, onCheckedChange = { enabled ->
            if (!enabled) scope.launch { store.removeItems(setOf("FIGHT_SCHEDULE_2"), profileId) }
            onConfigChange(config.copy(regularSchedule2Enabled = enabled))
        })
    RegularHourMinuteSection(title = stringResource(R.string.regular_fight_schedule_time_slot, 2), hour = config.regularScheduleHour2,
        minute = config.regularScheduleMinute2, minuteStep = 1, minuteMax = 59,
        enabled = config.regularScheduleEnabled && config.regularSchedule2Enabled, locked = false,
        onChange = { h, m -> onConfigChange(config.copy(regularScheduleHour2 = h, regularScheduleMinute2 = m)) })
}
