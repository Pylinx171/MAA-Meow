package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.data.model.FightConfig
import com.aliothmoon.maameow.data.model.TaskChainNode

/** 每日理智作战双时刻的纯时间规划与增量补挂，绝不覆盖已有活跃倒计时。 */
object RegularFightSchedule {
    fun buildItems(cfg: FightConfig, nowMs: Long, baseNowMs: Long = nowMs): List<RegularCountdownItem> {
        if (!cfg.regularScheduleEnabled) return emptyList()
        val times = listOf(cfg.regularScheduleHour1 to cfg.regularScheduleMinute1) +
            if (cfg.regularSchedule2Enabled) listOf(cfg.regularScheduleHour2 to cfg.regularScheduleMinute2) else emptyList()
        return times.mapIndexed { index, (hour, minute) ->
            RegularCountdownItem(
                id = "FIGHT_SCHEDULE_${index + 1}", module = RegularCountdownModule.FIGHT,
                slotIndex = index + 1, triggerAtMs = RegularInfrastShiftPlanner.computeNextDailyTriggerMs(hour, minute, baseNowMs),
                recordedAtMs = nowMs, actionType = "FIGHT_SCHEDULE", label = "理智作战时间 ${index + 1}",
            )
        }
    }

    /** 等候仓库就绪后仅补缺失编号，不覆盖已存在的活跃作战倒计时。 */
    suspend fun armMissing(chain: List<TaskChainNode>, store: RegularCountdownStore): Boolean {
        val cfg = chain.firstOrNull { it.enabled && it.config is FightConfig }?.config as? FightConfig ?: return false
        store.awaitLoaded()
        val existing = store.items.value.mapTo(HashSet()) { it.id }
        val missing = buildItems(cfg, System.currentTimeMillis()).filterNot { it.id in existing }
        store.upsertItems(missing)
        return cfg.regularScheduleEnabled
    }
}
