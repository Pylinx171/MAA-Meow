package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.RecruitConfig
import com.aliothmoon.maameow.extension.regular.belongsToProfile
import com.aliothmoon.maameow.extension.regular.RegularCountdownItem
import com.aliothmoon.maameow.extension.regular.RegularCountdownModule
import com.aliothmoon.maameow.extension.regular.RegularCountdownStore
import com.aliothmoon.maameow.extension.regular.isRecruitRefreshFallback
import com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel
import com.aliothmoon.maameow.presentation.components.INumericField
import com.aliothmoon.maameow.presentation.components.RecruitTimeSelector
import kotlinx.coroutines.delay
import org.koin.compose.koinInject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 定期除草公招详情：独立平铺布局，并在各星级确认时间下方展示不可编辑的栏位倒计时。 */
@Composable
fun RegularRecruitConfigPanel(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit,
    countdownStore: RegularCountdownStore = koinInject(),
) {
    val allItems by countdownStore.items.collectAsStateWithLifecycle()
    val profileId = LocalTaskChainState.current?.profileId?.collectAsStateWithLifecycle()?.value
    val recruitItems = remember(allItems, profileId) {
        allItems.filter { it.module == RegularCountdownModule.RECRUIT && it.belongsToProfile(profileId) }.sortedBy { it.triggerAtMs }
    }
    val fallbackItems = remember(recruitItems) { recruitItems.filter { it.isRecruitRefreshFallback() } }
    val slotItems = remember(recruitItems) { recruitItems.filterNot { it.isRecruitRefreshFallback() } }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(recruitItems.isNotEmpty()) {
        while (recruitItems.isNotEmpty()) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (recruitItems.isNotEmpty()) {
            item {
                RegularRecruitCountdownHeader(
                    count = recruitItems.size,
                    onClear = { countdownStore.clearModule(RegularCountdownModule.RECRUIT, profileId.orEmpty()) },
                )
            }
        }
        if (fallbackItems.isNotEmpty()) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    fallbackItems.forEach { item -> RegularCountdownBadge(item = item, nowMs = nowMs) }
                }
            }
        }
        item { CheckBoxWithLabel(config.refreshLevel3,
            { onConfigChange(config.copy(refreshLevel3 = it)) },
            stringResource(R.string.regular_recruit_refresh)) }
        item { CheckBoxWithLabel(config.forceRefresh,
            { if (config.refreshLevel3) onConfigChange(config.copy(forceRefresh = it)) },
            stringResource(R.string.regular_recruit_force_refresh), enabled = config.refreshLevel3) }
        item { CheckBoxWithLabel(config.useExpedited,
            { onConfigChange(config.copy(useExpedited = it)) },
            stringResource(R.string.regular_recruit_expedited)) }
        item { RegularRecruitCount(config, onConfigChange) }
        item { RegularRecruitLevel(config, onConfigChange, 3, slotItems.filter { it.starLevel == 3 }, nowMs) }
        item { RegularRecruitLevel(config, onConfigChange, 4, slotItems.filter { it.starLevel == 4 }, nowMs) }
        item { RegularRecruitLevel(config, onConfigChange, 5, slotItems.filter { it.starLevel == 5 }, nowMs) }
    }
}

/** 沿用原次数框的输入限制和提示，按指定顺序显示标题、输入框、说明。 */
@Composable
private fun RegularRecruitCount(config: RecruitConfig, onConfigChange: (RecruitConfig) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.regular_recruit_count), style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium)
        INumericField(config.maxRecruitTimes, { onConfigChange(config.copy(maxRecruitTimes = it)) },
            minimum = 0, modifier = Modifier.fillMaxWidth(0.5f).height(56.dp))
        Text(stringResource(R.string.panel_recruit_max_times_desc), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 三个星级的同类控件复用一段布局；五星保持原协议固定九小时、禁止编辑，下方展示不可编辑倒计时。 */
@Composable
private fun RegularRecruitLevel(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit,
    level: Int,
    countdowns: List<RegularCountdownItem>,
    nowMs: Long,
) {
    val selected = when (level) { 3 -> config.chooseLevel3; 4 -> config.chooseLevel4; else -> config.chooseLevel5 }
    val label = when (level) { 3 -> R.string.panel_recruit_choose_level3
        4 -> R.string.panel_recruit_choose_level4; else -> R.string.panel_recruit_choose_level5 }
    val minutes = when (level) { 3 -> config.chooseLevel3Hour * 60 + config.chooseLevel3Min
        4 -> config.chooseLevel4Hour * 60 + config.chooseLevel4Min; else -> 540 }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CheckBoxWithLabel(selected, { checked -> onConfigChange(when (level) {
            3 -> config.copy(chooseLevel3 = checked); 4 -> config.copy(chooseLevel4 = checked)
            else -> config.copy(chooseLevel5 = checked)
        }) }, stringResource(label))
        RecruitTimeSelector(minutes, { total -> onConfigChange(when (level) {
            3 -> config.copy(chooseLevel3Hour = total / 60, chooseLevel3Min = total % 60)
            4 -> config.copy(chooseLevel4Hour = total / 60, chooseLevel4Min = total % 60)
            else -> config
        }) }, enabled = selected && level != 5)
        if (countdowns.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                countdowns.forEach { item ->
                    RegularCountdownBadge(item = item, nowMs = nowMs)
                }
            }
        }
    }
}

/** 倒计时汇总仅清本模块，避免误删其他基建或作战任务。 */
@Composable
private fun RegularRecruitCountdownHeader(count: Int, onClear: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = stringResource(R.string.regular_recruit_countdown_summary, count),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        TextButton(onClick = onClear, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
            Text(text = stringResource(R.string.regular_recruit_countdown_clear), style = MaterialTheme.typography.labelSmall)
        }
    }
}

/** 单条只读倒计时展示（不可编辑，已包含 2 分钟安全缓冲）。 */
@Composable
private fun RegularCountdownBadge(item: RegularCountdownItem, nowMs: Long) {
    val remainSec = ((item.triggerAtMs - nowMs).coerceAtLeast(0L) / 1000L).toInt()
    val remainText = "%02d:%02d:%02d".format(remainSec / 3600, (remainSec % 3600) / 60, remainSec % 60)
    val triggerText = remember(item.triggerAtMs) {
        Instant.ofEpochMilli(item.triggerAtMs)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("HH:mm"))
    }
    val badgeText = if (item.isRecruitRefreshFallback()) {
        stringResource(R.string.regular_recruit_refresh_fallback_item, remainText, triggerText)
    } else {
        stringResource(R.string.regular_recruit_countdown_item, item.slotIndex + 1, remainText, triggerText)
    }
    Text(
        text = badgeText,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(0.75f)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}
