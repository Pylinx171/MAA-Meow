package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.AwardConfig
import com.aliothmoon.maameow.data.model.MallConfig
import com.aliothmoon.maameow.extension.regular.*
import com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/** 每日双时刻编辑面板的轻量状态快照。 */
private data class DailyScheduleFields(
    val enabled: Boolean, val hour1: Int, val minute1: Int,
    val slot2Enabled: Boolean, val hour2: Int, val minute2: Int,
)

/** 仅在定期除草内展示信用收支每日双时刻定时设置。 */
@Composable
internal fun RegularMallScheduleSection(config: MallConfig, onConfigChange: (MallConfig) -> Unit, store: RegularCountdownStore = koinInject()) {
    val fields = DailyScheduleFields(
        config.regularScheduleEnabled, config.regularScheduleHour1, config.regularScheduleMinute1,
        config.regularSchedule2Enabled, config.regularScheduleHour2, config.regularScheduleMinute2,
    )
    RegularDailyScheduleEditor(
        RegularCountdownModule.MALL, "${RegularDailySchedule.MALL_ID_PREFIX}2",
        R.string.regular_mall_schedule_enable, R.string.regular_mall_schedule_time_slot, fields, store,
    ) { f ->
        onConfigChange(config.copy(
            regularScheduleEnabled = f.enabled, regularScheduleHour1 = f.hour1, regularScheduleMinute1 = f.minute1,
            regularSchedule2Enabled = f.slot2Enabled, regularScheduleHour2 = f.hour2, regularScheduleMinute2 = f.minute2,
        ))
    }
}

/** 仅在定期除草内展示领取奖励每日双时刻定时设置。 */
@Composable
internal fun RegularAwardScheduleSection(config: AwardConfig, onConfigChange: (AwardConfig) -> Unit, store: RegularCountdownStore = koinInject()) {
    val fields = DailyScheduleFields(
        config.regularScheduleEnabled, config.regularScheduleHour1, config.regularScheduleMinute1,
        config.regularSchedule2Enabled, config.regularScheduleHour2, config.regularScheduleMinute2,
    )
    RegularDailyScheduleEditor(
        RegularCountdownModule.AWARD, "${RegularDailySchedule.AWARD_ID_PREFIX}2",
        R.string.regular_award_schedule_enable, R.string.regular_award_schedule_time_slot, fields, store,
    ) { f ->
        onConfigChange(config.copy(
            regularScheduleEnabled = f.enabled, regularScheduleHour1 = f.hour1, regularScheduleMinute1 = f.minute1,
            regularSchedule2Enabled = f.slot2Enabled, regularScheduleHour2 = f.hour2, regularScheduleMinute2 = f.minute2,
        ))
    }
}

/** 通用每日双时刻编辑与倒计时展示；取消勾选时立即清理对应模块的活跃倒计时。 */
@Composable
private fun RegularDailyScheduleEditor(
    module: RegularCountdownModule, slot2Id: String, enableRes: Int, slotRes: Int,
    fields: DailyScheduleFields, store: RegularCountdownStore, onFieldsChange: (DailyScheduleFields) -> Unit,
) {
    val all by store.items.collectAsStateWithLifecycle()
    val profileId = LocalTaskChainState.current?.profileId?.collectAsStateWithLifecycle()?.value
    val items = all.filter { it.module == module && it.belongsToProfile(profileId) }
    val scope = rememberCoroutineScope()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(items.isNotEmpty()) {
        while (items.isNotEmpty()) {
            now = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    Column {
        CheckBoxWithLabel(checked = fields.enabled, label = stringResource(enableRes), onCheckedChange = { checked ->
            if (!checked) store.clearModule(module, profileId.orEmpty())
            onFieldsChange(fields.copy(enabled = checked))
        })
        RegularHourMinuteSection(
            title = stringResource(slotRes, 1), hour = fields.hour1, minute = fields.minute1,
            minuteStep = 1, minuteMax = 59, enabled = fields.enabled, locked = false,
            onChange = { h, m -> onFieldsChange(fields.copy(hour1 = h, minute1 = m)) },
        )
        CheckBoxWithLabel(checked = fields.slot2Enabled, label = stringResource(slotRes, 2), enabled = fields.enabled, onCheckedChange = { checked ->
            if (!checked) scope.launch { store.removeItems(setOf(slot2Id), profileId) }
            onFieldsChange(fields.copy(slot2Enabled = checked))
        })
        RegularHourMinuteSection(
            title = stringResource(slotRes, 2), hour = fields.hour2, minute = fields.minute2,
            minuteStep = 1, minuteMax = 59, enabled = fields.enabled && fields.slot2Enabled, locked = false,
            onChange = { h, m -> onFieldsChange(fields.copy(hour2 = h, minute2 = m)) },
        )
        items.forEach { RegularInfrastCountdownBadge(it, now) }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
    }
}
