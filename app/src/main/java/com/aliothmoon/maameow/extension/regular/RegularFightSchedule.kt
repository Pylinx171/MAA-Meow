package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.data.model.FightConfig
import com.aliothmoon.maameow.data.model.TaskChainNode

/** 每日理智作战双时刻的纯时间规划与增量补挂，绝不覆盖已有活跃倒计时。 */
object RegularFightSchedule {
    /** 每个每日时刻携带创建档案；纯策略调用可使用兼容默认值。 */
    fun buildItems(cfg: FightConfig, nowMs: Long, baseNowMs: Long = nowMs, profileId: String = "default"): List<RegularCountdownItem> {
        if (!cfg.regularScheduleEnabled) return emptyList()
        val times = listOf(cfg.regularScheduleHour1 to cfg.regularScheduleMinute1) +
            if (cfg.regularSchedule2Enabled) listOf(cfg.regularScheduleHour2 to cfg.regularScheduleMinute2) else emptyList()
        return times.mapIndexed { index, (hour, minute) ->
            RegularCountdownItem(
                id = "FIGHT_SCHEDULE_${index + 1}", module = RegularCountdownModule.FIGHT,
                slotIndex = index + 1, triggerAtMs = RegularInfrastShiftPlanner.computeNextDailyTriggerMs(hour, minute, baseNowMs),
                profileId = profileId, recordedAtMs = nowMs, actionType = "FIGHT_SCHEDULE", label = "理智作战时间 ${index + 1}",
            )
        }
    }

    /** 等候仓库就绪后仅补缺失编号，不覆盖已存在的活跃作战倒计时。 */
    suspend fun armMissing(chain: List<TaskChainNode>, store: RegularCountdownStore, profileId: String = "default"): Boolean {
        val cfg = chain.firstOrNull { it.enabled && it.config is FightConfig }?.config as? FightConfig ?: return false
        store.awaitLoaded()
        val existing = store.items.value.filter { it.belongsToProfile(profileId) }.mapTo(HashSet()) { it.id }
        val missing = buildItems(cfg, System.currentTimeMillis(), profileId = profileId).filterNot { it.id in existing }
        store.upsertItems(missing)
        return cfg.regularScheduleEnabled
    }
}
