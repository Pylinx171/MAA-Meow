package com.aliothmoon.maameow.presentation.view.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.extension.ClueReciprocity
import com.aliothmoon.maameow.extension.regular.HomeInfrastCountdownGroups
import com.aliothmoon.maameow.extension.regular.InfrastTeamSnapshot
import com.aliothmoon.maameow.extension.regular.RegularCountdownItem
import com.aliothmoon.maameow.extension.regular.RegularCountdownModule
import com.aliothmoon.maameow.extension.regular.RegularFiammettaPlanner
import com.aliothmoon.maameow.extension.regular.groupInfrastCountdowns
import com.aliothmoon.maameow.extension.regular.isRecruitRefreshFallback
import com.aliothmoon.maameow.extension.regular.mapRecruitSlotCountdowns
import com.aliothmoon.maameow.extension.regular.upcomingCountdownsWithin
import com.aliothmoon.maameow.presentation.view.panel.ClueLedgerListsRow
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
/**
 * 首页「定期除草」倒计时总览面板：
 * 1. 顶部：半小时内即将执行的任务（固定高度可滚动，按剩余时间升序）；
 * 2. 中部：自动公招 2×2 田字格（对应 1~4 号招募位）；
 * 3. 底部：基建相关任务倒计时（按功能分组，无倒计时自动隐藏）。
 */
@Composable
internal fun HomeRegularDashboard(
    items: List<RegularCountdownItem>,
    isPaused: Boolean,
    infrastConfig: InfrastConfig?,
    teamSnap: InfrastTeamSnapshot,
    depotSnap: com.aliothmoon.maameow.data.repository.DepotSnapshot,
    profileId: String?,
    clientType: String,
    nowMs: Long,
) {
    val upcoming = remember(items, nowMs) { upcomingCountdownsWithin(items, nowMs) }
    val recruitSlots = remember(items) { mapRecruitSlotCountdowns(items) }
    val recruitFallback = remember(items) { items.firstOrNull { it.isRecruitRefreshFallback() } }
    val infrastGroups = remember(items) { groupInfrastCountdowns(items) }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HomeDroneWarning(infrastConfig, teamSnap, depotSnap, clientType)
        HomeUpcomingCard(upcoming = upcoming, isPaused = isPaused, nowMs = nowMs)
        HomeRecruitGridCard(slots = recruitSlots, fallbackItem = recruitFallback, isPaused = isPaused, nowMs = nowMs)
        HomeDashboardCard(title = stringResource(R.string.maa_fight)) {
            val fight = items.filter { it.module == RegularCountdownModule.FIGHT }
            if (fight.isEmpty()) Text(stringResource(R.string.home_regular_recruit_idle), style = MaterialTheme.typography.bodySmall)
            fight.forEach { HomeInfrastCountdownRow(it, isPaused, nowMs) }
        }
        val dailyItems = items.filter {
            it.module == RegularCountdownModule.MALL || it.module == RegularCountdownModule.AWARD
        }
        if (dailyItems.isNotEmpty()) {
            HomeDashboardCard(title = "${stringResource(R.string.maa_mall)} / ${stringResource(R.string.maa_award)}") {
                dailyItems.forEach { HomeInfrastCountdownRow(it, isPaused, nowMs) }
            }
        }
        HomeInfrastCountdownsCard(
            groups = infrastGroups,
            isPaused = isPaused,
            infrastConfig = infrastConfig,
            teamSnap = teamSnap,
            profileId = profileId,
            clientType = clientType,
            nowMs = nowMs,
        )
    }
}
/** 每次配置、真实产物、仓库或游戏日变化均重算，警告不写入缓存。 */
@Composable
private fun HomeDroneWarning(
    config: InfrastConfig?, teams: InfrastTeamSnapshot,
    depot: com.aliothmoon.maameow.data.repository.DepotSnapshot, client: String,
) {
    if (config == null) return
    val decision = com.aliothmoon.maameow.extension.regular.RegularDronePlanner.decide(
        config, teams.rooms, depot,
        com.aliothmoon.maameow.data.resource.ServerTimezone.getYjDate(client),
        com.aliothmoon.maameow.data.resource.ServerTimezone.getServerZone(client))
    if (decision.warning == com.aliothmoon.maameow.extension.regular.RegularDronePlanner.Warning.NONE) return
    Surface(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error)) {
        Text(com.aliothmoon.maameow.presentation.view.panel.formatDroneWarning(decision),
            modifier = Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onErrorContainer,
            style = MaterialTheme.typography.bodyMedium)
    }
}
/** 统一展示总览卡片与暂停徽标，使用成对语义颜色。 */
@Composable
private fun HomeDashboardCard(
    title: String,
    badgeText: String? = null,
    isPausedBadge: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                if (!badgeText.isNullOrBlank()) {
                    val bg = if (isPausedBadge) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer
                    val fg = if (isPausedBadge) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = fg,
                        modifier = Modifier.background(bg, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            content()
        }
    }
}
/** 半小时内待执行任务保持固定滚动高度，暂停时仍展示真实计时。 */
@Composable
private fun HomeUpcomingCard(upcoming: List<RegularCountdownItem>, isPaused: Boolean, nowMs: Long) {
    val badge = if (isPaused) stringResource(R.string.home_regular_paused_badge)
    else if (upcoming.isNotEmpty()) "${upcoming.size}"
    else null
    HomeDashboardCard(title = stringResource(R.string.home_regular_upcoming_title), badgeText = badge, isPausedBadge = isPaused) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 68.dp, max = 152.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                .padding(8.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (upcoming.isEmpty()) {
                Text(
                    text = stringResource(R.string.home_regular_upcoming_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                upcoming.forEach { item -> HomeUpcomingRow(item = item, isPaused = isPaused, nowMs = nowMs) }
            }
        }
    }
}
/** 任务行同时展示剩余时间和触发时刻；已到期且暂停时提示等待恢复。 */
@Composable
private fun HomeUpcomingRow(item: RegularCountdownItem, isPaused: Boolean, nowMs: Long) {
    val title = when (item.module) {
        RegularCountdownModule.RECRUIT -> if (item.isRecruitRefreshFallback()) {
            stringResource(R.string.home_regular_recruit_refresh_fallback)
        } else {
            stringResource(R.string.home_regular_recruit_slot_star, item.slotIndex + 1, item.starLevel)
        }
        RegularCountdownModule.FIGHT -> item.label.ifBlank { stringResource(R.string.maa_fight) }
        // 每日槽位标签持久化为旧中文值，展示时按当前界面语言解析，避免把历史数据直接当文案。
        RegularCountdownModule.MALL -> stringResource(R.string.regular_mall_schedule_time_slot, item.slotIndex)
        RegularCountdownModule.AWARD -> stringResource(R.string.regular_award_schedule_time_slot, item.slotIndex)
        RegularCountdownModule.INFRAST -> item.label.ifBlank { stringResource(R.string.regular_infrast_harvest) }
    }
    val remainText = if (isPaused && item.triggerAtMs <= nowMs) {
        stringResource(R.string.home_regular_due_waiting_resume)
    } else {
        formatHomeRemainHms(item.triggerAtMs - nowMs)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.8f), RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        Text(
            text = "$remainText · ${formatHomeClockHm(item.triggerAtMs)}",
            style = MaterialTheme.typography.labelMedium,
            color = if (isPaused && item.triggerAtMs <= nowMs) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
    }
}
/** 四个招募位固定映射为田字格，空位不挤占其他栏位；全空时在底部展示 5 小时刷新巡检兜底。 */
@Composable
private fun HomeRecruitGridCard(
    slots: List<RegularCountdownItem?>,
    fallbackItem: RegularCountdownItem?,
    isPaused: Boolean,
    nowMs: Long,
) {
    HomeDashboardCard(
        title = stringResource(R.string.home_regular_recruit_grid_title),
        badgeText = if (isPaused && fallbackItem != null) stringResource(R.string.home_regular_paused_badge) else null,
        isPausedBadge = isPaused,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HomeRecruitSlotCell(slotIndex = 0, item = slots[0], isPaused = isPaused, nowMs = nowMs, modifier = Modifier.weight(1f))
                HomeRecruitSlotCell(slotIndex = 1, item = slots[1], isPaused = isPaused, nowMs = nowMs, modifier = Modifier.weight(1f))
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HomeRecruitSlotCell(slotIndex = 2, item = slots[2], isPaused = isPaused, nowMs = nowMs, modifier = Modifier.weight(1f))
                HomeRecruitSlotCell(slotIndex = 3, item = slots[3], isPaused = isPaused, nowMs = nowMs, modifier = Modifier.weight(1f))
            }
            if (fallbackItem != null) {
                Column(
                    modifier = Modifier.fillMaxWidth()
                        .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(8.dp)).padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(stringResource(R.string.home_regular_recruit_refresh_fallback),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                    val remaining = if (isPaused && fallbackItem.triggerAtMs <= nowMs) {
                        stringResource(R.string.home_regular_due_waiting_resume)
                    } else formatHomeRemainHms(fallbackItem.triggerAtMs - nowMs)
                    Text(stringResource(R.string.home_regular_recruit_fallback_time, remaining, formatHomeClockHm(fallbackItem.triggerAtMs)),
                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }
        }
    }
}
/** 单个招募位显示星级、触发时间与暂停到期状态。 */
@Composable
private fun HomeRecruitSlotCell(
    slotIndex: Int,
    item: RegularCountdownItem?,
    isPaused: Boolean,
    nowMs: Long,
    modifier: Modifier = Modifier,
) {
    val active = item != null
    val duePaused = item != null && isPaused && item.triggerAtMs <= nowMs
    val bgColor = if (active) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
    Column(
        modifier = modifier.heightIn(min = 84.dp).background(bgColor, RoundedCornerShape(8.dp)).padding(10.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.home_regular_recruit_slot_title, slotIndex + 1),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (item != null) {
                Text("${item.starLevel}★", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
        }
        Text(
            text = when {
                item == null -> stringResource(R.string.home_regular_recruit_idle)
                duePaused -> stringResource(R.string.home_regular_due_waiting_resume)
                else -> formatHomeRemainHms(item.triggerAtMs - nowMs)
            },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = if (duePaused) MaterialTheme.colorScheme.error else if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = if (item != null) formatHomeClockHm(item.triggerAtMs) else "--:--",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
/** 基建计时与线索账本使用同一档案和客户端，不显示其他档案数据。 */
@Composable
private fun HomeInfrastCountdownsCard(
    groups: HomeInfrastCountdownGroups,
    isPaused: Boolean,
    infrastConfig: InfrastConfig?,
    teamSnap: InfrastTeamSnapshot,
    profileId: String?,
    clientType: String,
    nowMs: Long,
) {
    val context = LocalContext.current
    val nextFiammetta = remember(infrastConfig, teamSnap.fiammettaNextIndex) {
        if (infrastConfig?.regularFiammettaEnabled == true) {
            RegularFiammettaPlanner.pickNextTarget(infrastConfig, teamSnap.fiammettaNextIndex)?.first
        } else null
    }
    val hasFiammettaStatus = !nextFiammetta.isNullOrBlank() || (teamSnap.fiammettaRecoverAtMs > nowMs)
    val showClueLists = remember(context, infrastConfig?.regularClueReciprocityEnabled, clientType) {
        infrastConfig?.regularClueReciprocityEnabled == true &&
            ClueReciprocity.isAvailable(context) &&
            ClueReciprocity.supportsClient(clientType)
    }
    val ledgerRevision by ClueReciprocity.stateRevision.collectAsStateWithLifecycle()
    val ledgerSummary = remember(context, profileId, clientType, ledgerRevision, showClueLists) {
        if (showClueLists) ClueReciprocity.readLedgerSummary(context, profileId, clientType)
        else ClueReciprocity.ClueLedgerSummary()
    }
    HomeDashboardCard(title = stringResource(R.string.home_regular_infrast_title)) {
        if (groups.isEmpty && !hasFiammettaStatus && !showClueLists) {
            Text(stringResource(R.string.home_regular_infrast_empty), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@HomeDashboardCard
        }
        HomeInfrastGroupBlock(stringResource(R.string.regular_infrast_card_harvest), groups.harvest, isPaused, nowMs)
        HomeClueGroupBlock(groups.clue, isPaused, showClueLists, ledgerSummary, nowMs)
        HomeFiammettaGroupBlock(groups.fiammetta, isPaused, nextFiammetta, teamSnap, nowMs)
        HomeInfrastGroupBlock(stringResource(R.string.regular_infrast_card_shift), groups.primaryShift, isPaused, nowMs)
        HomeInfrastGroupBlock(stringResource(R.string.regular_infrast_card_secondary_shift), groups.secondaryShift, isPaused, nowMs)
    }
}
/** 线索计时与礼尚往来双列表共用面板脱敏组件。 */
@Composable
private fun HomeClueGroupBlock(
    items: List<RegularCountdownItem>,
    isPaused: Boolean,
    showClueLists: Boolean,
    ledgerSummary: ClueReciprocity.ClueLedgerSummary,
    nowMs: Long,
) {
    if (items.isEmpty() && !showClueLists) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.regular_infrast_card_clue), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        items.forEach { item -> HomeInfrastCountdownRow(item, isPaused, nowMs) }
        if (showClueLists) ClueLedgerListsRow(ledgerSummary)
    }
}
/** 无倒计时的基建分组自动隐藏。 */
@Composable
private fun HomeInfrastGroupBlock(
    title: String,
    items: List<RegularCountdownItem>,
    isPaused: Boolean,
    nowMs: Long,
) {
    if (items.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        items.forEach { item -> HomeInfrastCountdownRow(item, isPaused, nowMs) }
    }
}
/** 菲亚梅塔目标与恢复提示沿用规划器状态，不更改排程。 */
@Composable
private fun HomeFiammettaGroupBlock(
    items: List<RegularCountdownItem>,
    isPaused: Boolean,
    nextTarget: String?,
    teamSnap: InfrastTeamSnapshot,
    nowMs: Long,
) {
    val hasRecover = teamSnap.fiammettaRecoverAtMs > nowMs
    if (items.isEmpty() && nextTarget.isNullOrBlank() && !hasRecover) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.regular_infrast_card_fiammetta), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!nextTarget.isNullOrBlank()) {
            Text(stringResource(R.string.regular_infrast_fiammetta_next_target, nextTarget), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        items.forEach { item -> HomeInfrastCountdownRow(item, isPaused, nowMs) }
        if (teamSnap.fiammettaDeferred || hasRecover) {
            Text(if (teamSnap.fiammettaDeferred) stringResource(R.string.regular_infrast_fiammetta_deferred) else stringResource(R.string.regular_infrast_fiammetta_recovering), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (hasRecover) {
                Text(
                    text = stringResource(R.string.regular_infrast_fiammetta_recover_eta, formatHomeRemainHms(teamSnap.fiammettaRecoverAtMs - nowMs), formatHomeClockHm(teamSnap.fiammettaRecoverAtMs)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
/** 基建任务行仅格式化展示，不消费或重建倒计时。 */
@Composable
private fun HomeInfrastCountdownRow(item: RegularCountdownItem, isPaused: Boolean, nowMs: Long) {
    val remain = if (isPaused && item.triggerAtMs <= nowMs) stringResource(R.string.home_regular_due_waiting_resume)
    else formatHomeRemainHms(item.triggerAtMs - nowMs)
    val itemTitle = item.label.ifBlank { stringResource(R.string.regular_infrast_harvest) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(itemTitle, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f).padding(end = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("$remain · ${formatHomeClockHm(item.triggerAtMs)}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
/** 负剩余时间按零显示，暂停期间不改动原触发时间。 */
private fun formatHomeRemainHms(remainMs: Long): String {
    val remainSec = (remainMs.coerceAtLeast(0L) / 1000L).toInt()
    return "%02d:%02d:%02d".format(remainSec / 3600, (remainSec % 3600) / 60, remainSec % 60)
}
/** 按设备本地时区展示实际触发时刻。 */
@Composable
private fun formatHomeClockHm(epochMs: Long): String = remember(epochMs) {
    Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
}
