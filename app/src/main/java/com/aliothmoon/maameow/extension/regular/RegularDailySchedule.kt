package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.data.model.AwardConfig
import com.aliothmoon.maameow.data.model.MallConfig
import com.aliothmoon.maameow.data.model.TaskChainNode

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

    /** 启动或重启定期除草时，仅补挂缺失的每日信用/领奖倒计时，不覆盖已有条目。 */
    suspend fun armMissing(chain: List<TaskChainNode>, store: RegularCountdownStore, profileId: String = "default"): Boolean {
        store.awaitLoaded()
        val nowMs = System.currentTimeMillis()
        val existing = store.items.value.filter { it.belongsToProfile(profileId) }.mapTo(HashSet()) { it.id }
        val mall = (chain.firstOrNull { it.enabled && it.config is MallConfig }?.config as? MallConfig)?.takeIf { it.regularScheduleEnabled }
        val award = (chain.firstOrNull { it.enabled && it.config is AwardConfig }?.config as? AwardConfig)?.takeIf { it.regularScheduleEnabled }
        val missing = (mall?.let { buildMallItems(it, nowMs, profileId = profileId) }.orEmpty() +
            award?.let { buildAwardItems(it, nowMs, profileId = profileId) }.orEmpty()).filterNot { it.id in existing }
        store.upsertItems(missing)
        return mall != null || award != null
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
        )
    }
}
