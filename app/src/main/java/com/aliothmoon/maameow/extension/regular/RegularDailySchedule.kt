package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.data.model.AwardConfig
import com.aliothmoon.maameow.data.model.MallConfig
import com.aliothmoon.maameow.data.model.TaskChainNode
import com.aliothmoon.maameow.data.model.TaskParamProvider
import com.aliothmoon.maameow.data.preferences.TaskChainState
import kotlinx.coroutines.flow.first

/**
 * 信用收支与领取奖励的每日双时刻定时规划、增量补挂与执行门禁。
 * 默认 10:00 与 20:00，均默认勾选；取消勾选时不触发定时。
 */
object RegularDailySchedule {
    const val MALL_ID_PREFIX = "MALL_SCHEDULE_"
    const val AWARD_ID_PREFIX = "AWARD_SCHEDULE_"

    /** 构造信用收支每日定时倒计时；关闭总开关返回空列表。 */
    fun buildMallItems(cfg: MallConfig, nowMs: Long, baseNowMs: Long = nowMs, profileId: String = "default"): List<RegularCountdownItem> {
        if (!cfg.regularScheduleEnabled) return emptyList()
        val slots = listOf(cfg.regularScheduleHour1 to cfg.regularScheduleMinute1) +
            if (cfg.regularSchedule2Enabled) listOf(cfg.regularScheduleHour2 to cfg.regularScheduleMinute2) else emptyList()
        return buildSlotItems(MALL_ID_PREFIX, RegularCountdownModule.MALL, "MALL_SCHEDULE", "信用收支时间", slots, nowMs, baseNowMs, profileId)
    }

    /** 构造领取奖励每日定时倒计时；关闭总开关返回空列表。 */
    fun buildAwardItems(cfg: AwardConfig, nowMs: Long, baseNowMs: Long = nowMs, profileId: String = "default"): List<RegularCountdownItem> {
        if (!cfg.regularScheduleEnabled) return emptyList()
        val slots = listOf(cfg.regularScheduleHour1 to cfg.regularScheduleMinute1) +
            if (cfg.regularSchedule2Enabled) listOf(cfg.regularScheduleHour2 to cfg.regularScheduleMinute2) else emptyList()
        return buildSlotItems(AWARD_ID_PREFIX, RegularCountdownModule.AWARD, "AWARD_SCHEDULE", "领取奖励时间", slots, nowMs, baseNowMs, profileId)
    }

    /** 恢复当前档及已有倒计时所属档；不自动启动从未使用的其他档案。 */
    suspend fun sync(store: RegularCountdownStore, state: TaskChainState, forceRecompute: Boolean, resumeProfileId: String?) {
        store.awaitLoaded()
        state.isLoaded.first { it }
        val activeProfileId = state.profileId.value
        val profileIds = (listOfNotNull(activeProfileId, resumeProfileId, store.executingItem.value?.profileId) +
            store.items.value.map { it.profileId }).map {
            it.takeUnless { id -> id.isBlank() || id == "default" } ?: activeProfileId
        }.distinct()
        for (profileId in profileIds) {
            store.reconcileDaily(profileId, forceRecompute, resumeProfileId == profileId) {
                val chain = state.profiles.value.firstOrNull { it.id == profileId }?.chain.orEmpty()
                buildItems(chain, System.currentTimeMillis(), profileId)
            }
        }
    }

    /** 每个模块沿用首个启用节点；槽位特征包含节点，避免替换节点后复用旧时刻。 */
    fun buildItems(chain: List<TaskChainNode>, nowMs: Long, profileId: String): List<RegularCountdownItem> =
        chain.filter { it.enabled }.distinctBy { it.config::class }.flatMap { node ->
            scheduleItems(node.config, nowMs, profileId).map {
                it.copy(dailyScheduleKey = "${node.id}:${it.dailyScheduleKey}")
            }
        }.distinctBy { it.id }

    /** 未修改的槽位保留过期积压及失败重试；旧记录首次对账仅补记特征。 */
    fun reconcileItems(existing: List<RegularCountdownItem>, desired: List<RegularCountdownItem>, forceRecompute: Boolean = false): List<RegularCountdownItem> =
        desired.map { target ->
            existing.firstOrNull { it.id == target.id && matches(it, target) && !forceRecompute }
                ?.copy(dailyScheduleKey = target.dailyScheduleKey, profileId = target.profileId) ?: target
        }

    /** 执行和写回均以最新配置校验槽位，旧时分或已取消槽位不再放行。 */
    fun currentItem(item: RegularCountdownItem, chain: List<TaskChainNode>, nowMs: Long): RegularCountdownItem? =
        buildItems(chain, nowMs, item.profileId).firstOrNull { it.id == item.id && matches(item, it) }

    /** 仅实际调整每日开关或时分才解除清空抑制，普通购物/领奖选项不复活定时。 */
    fun resumesAfterEdit(before: TaskParamProvider, after: TaskParamProvider): Boolean {
        val desired = scheduleItems(after, 0L, "default").map { it.dailyScheduleKey }
        return desired.isNotEmpty() && desired != scheduleItems(before, 0L, "default").map { it.dailyScheduleKey }
    }

    /** 旧记录无特征时采用当前配置；已迁移记录必须严格匹配。 */
    fun matches(item: RegularCountdownItem, target: RegularCountdownItem): Boolean =
        item.dailyScheduleKey.isEmpty() || item.dailyScheduleKey == target.dailyScheduleKey

    /** 从两类配置构建每日计划，不牵涉其他模块。 */
    private fun scheduleItems(config: TaskParamProvider, nowMs: Long, profileId: String): List<RegularCountdownItem> = when (config) {
        is MallConfig -> buildMallItems(config, nowMs, profileId = profileId)
        is AwardConfig -> buildAwardItems(config, nowMs, profileId = profileId)
        else -> emptyList()
    }

    /** 开启每日定时且非闹钟触发时跳过本次立即执行，交由每日闹钟独立触发。 */
    fun shouldDeferToSchedule(
        module: RegularCountdownModule,
        scheduleEnabled: Boolean,
        store: RegularCountdownStore? = org.koin.core.context.GlobalContext.getOrNull()?.getOrNull(),
    ): Boolean = scheduleEnabled && store?.activeDailyTrigger?.module != module

    /** 按双时刻列表生成倒计时条目，复用每日次日滚动算法。 */
    private fun buildSlotItems(
        idPrefix: String, module: RegularCountdownModule, actionType: String, labelPrefix: String,
        slots: List<Pair<Int, Int>>, nowMs: Long, baseNowMs: Long, profileId: String,
    ): List<RegularCountdownItem> = slots.mapIndexed { index, (hour, minute) ->
        RegularCountdownItem(
            id = "$idPrefix${index + 1}", module = module, slotIndex = index + 1,
            triggerAtMs = RegularInfrastShiftPlanner.computeNextDailyTriggerMs(hour, minute, baseNowMs),
            recordedAtMs = nowMs, actionType = actionType, label = "$labelPrefix ${index + 1}", profileId = profileId,
            dailyScheduleKey = "${hour.coerceIn(0, 23)}:${minute.coerceIn(0, 59)}",
        )
    }
}

/** 每日墙上时钟任务与游戏内相对倒计时分开处理。 */
fun RegularCountdownItem.isDailySchedule(): Boolean =
    module == RegularCountdownModule.MALL || module == RegularCountdownModule.AWARD
