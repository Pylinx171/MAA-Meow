package com.aliothmoon.maameow.extension.regular

import kotlinx.coroutines.flow.first
import com.aliothmoon.maameow.extension.regular.RegularInfrastShiftPlanner.computeNextDailyTriggerMs
import com.aliothmoon.maameow.extension.regular.RegularInfrastShiftPlanner.collectSecondaryShiftRooms
import com.aliothmoon.maameow.extension.regular.RegularInfrastShiftPlanner.buildSecondaryShiftItems
import com.aliothmoon.maameow.extension.regular.RegularInfrastShiftPlanner.buildClueExchangeItem

/** 每日基建子项的增量补挂；已有定时与运行状态保持原样。 */
object RegularInfrastSchedule {
    /** 校验并在开启定时换班/菲亚换心情时注册每日 24h 换下与菲亚兜底倒计时；返回 null 表示启用基建但主力队配置无效需拦截。 */
    suspend fun armMissing(
        context: android.content.Context,
        chain: List<com.aliothmoon.maameow.data.model.TaskChainNode>,
        profileId: String?,
        repo: InfrastTeamRepository,
        store: RegularCountdownStore,
    ): Boolean? {
        val infrastNode = chain.firstOrNull {
            it.enabled && it.config is com.aliothmoon.maameow.data.model.InfrastConfig
        } ?: return false
        val cfg = infrastNode.config as com.aliothmoon.maameow.data.model.InfrastConfig
        if (!cfg.regularShiftEnabled && !cfg.regularFiammettaEnabled &&
            !cfg.regularClueReciprocityEnabled && !cfg.regularSecondaryShiftEnabled &&
            !cfg.regularHarvestEnabled && !cfg.regularDroneEnabled
        ) return false

        repo.isLoaded.first { it }
        store.awaitLoaded()
        val snap = repo.snapshotOf(profileId)
        val now = System.currentTimeMillis()
        val toUpsert = periodicItems(cfg, now).toMutableList()
        if (snap.pendingFiammettaReapply == null && !RegularInfrastShiftPlanner.hasValidPrimaryTeams(
                snap.rooms, snap.selections, requireSecondary = cfg.regularShiftEnabled)) return null
        if (cfg.regularShiftEnabled) toUpsert += buildPrimaryItems(context, cfg, snap, store, now, profileId.orEmpty())
        armFiammettaFallbackIfEnabled(cfg, snap, profileId, now)?.let { toUpsert += it }
        if (snap.pendingFiammettaReapply != null) store.replaceModuleActionItems(
            RegularCountdownModule.INFRAST, "FIAMMETTA_SWAP", emptyList(), profileId.orEmpty())
        armClueExchangeIfEnabled(context, cfg, now)?.let { toUpsert += it }
        if (cfg.regularSecondaryShiftEnabled && collectSecondaryShiftRooms(snap.rooms, snap.selections).isNotEmpty()) {
            toUpsert += buildSecondaryShiftItems(cfg, now)
        }
        store.awaitLoaded()
        val existingIds = store.items.value.filter { it.belongsToProfile(profileId) }.mapTo(HashSet()) { it.id }
        val missing = toUpsert.filterNot { it.id in existingIds ||
            (it.id == "INFRAST_SECONDARY_SHIFT_1" && "INFRAST_SECONDARY_SHIFT" in existingIds) }
        if (missing.isNotEmpty()) store.upsertItems(missing.map { it.copy(profileId = profileId.orEmpty()) })
        return toUpsert.isNotEmpty()
    }

    /** 重启时补挂新增收菜/线索轮询；普通首轮完成回调仍会按实际完成时刻校准。 */
    private fun periodicItems(cfg: com.aliothmoon.maameow.data.model.InfrastConfig, now: Long): List<RegularCountdownItem> = buildList {
        if (cfg.regularHarvestEnabled || cfg.regularDroneEnabled) add(RegularCountdownItem(
            id = "INFRAST_HARVEST", module = RegularCountdownModule.INFRAST, slotIndex = 0,
            triggerAtMs = now + cfg.regularHarvestIntervalMinutes.coerceAtLeast(10) * 60_000L,
            recordedAtMs = now, actionType = "HARVEST", label = if (cfg.regularHarvestEnabled) "一键收菜" else "无人机加速",
        ))
        if (cfg.regularClueReciprocityEnabled) add(RegularCountdownItem(
            id = "INFRAST_CLUE_POLL", module = RegularCountdownModule.INFRAST, slotIndex = 2,
            triggerAtMs = now + cfg.regularCluePollIntervalMinutes.coerceAtLeast(10) * 60_000L,
            recordedAtMs = now, actionType = "CLUE_POLL", label = "礼尚往来·轮询",
        ))
    }

    /** 未换回设施独立重扫；已有条目的时间戳由入口过滤保留。 */
    private fun buildPrimaryItems(
        context: android.content.Context,
        cfg: com.aliothmoon.maameow.data.model.InfrastConfig,
        snap: InfrastTeamSnapshot,
        store: RegularCountdownStore,
        now: Long,
        profileId: String,
    ): List<RegularCountdownItem> {
        val toUpsert = mutableListOf<RegularCountdownItem>()
        val pendingOut = snap.pendingShiftOutRooms.filter { key -> key !in snap.pendingShiftBackRooms &&
            snap.rooms.any { it.roomKey == key } }
        val triggerAt = if (pendingOut.isNotEmpty()) now + 10_000L
            else computeNextDailyTriggerMs(cfg.regularShiftHour, cfg.regularShiftMinute, now)
        toUpsert += RegularCountdownItem(
            id = "INFRAST_SHIFT_OUT",
            module = RegularCountdownModule.INFRAST,
            slotIndex = 0,
            triggerAtMs = triggerAt,
            recordedAtMs = now,
            actionType = "SHIFT_OUT",
            label = context.getString(com.aliothmoon.maameow.R.string.regular_infrast_shift_out_label),
            roomKeys = pendingOut,
        )
        // 若存在停定时任务前未换回的设施，恢复定期除草后立即重扫宿舍最新倒计时
        val covered = store.items.value.filter {
            it.module == RegularCountdownModule.INFRAST && it.belongsToProfile(profileId) &&
                (it.actionType == "SHIFT_BACK" || it.actionType == "SHIFT_BACK_RESCAN")
        }.flatMap { it.roomKeys }.toSet()
        val validPending = snap.pendingShiftBackRooms.filter { key -> key !in covered && snap.rooms.any { it.roomKey == key } }
        if (validPending.isNotEmpty()) {
            toUpsert += RegularCountdownItem(
                id = "INFRAST_SHIFT_BACK_RESCAN_${validPending.joinToString("_")}",
                module = RegularCountdownModule.INFRAST,
                slotIndex = 1,
                triggerAtMs = now + 10_000L,
                recordedAtMs = now,
                actionType = "SHIFT_BACK_RESCAN",
                label = "检查宿舍并补换一队",
                roomKeys = validPending,
            )
        }
        return toUpsert
    }

    private fun armClueExchangeIfEnabled(
        context: android.content.Context,
        cfg: com.aliothmoon.maameow.data.model.InfrastConfig,
        now: Long,
    ): RegularCountdownItem? {
        if (!cfg.regularClueReciprocityEnabled) return null
        if (!com.aliothmoon.maameow.extension.ClueReciprocity.isAvailable(context)) return null
        return buildClueExchangeItem(cfg, now)
    }

    private suspend fun armFiammettaFallbackIfEnabled(
        cfg: com.aliothmoon.maameow.data.model.InfrastConfig,
        snap: InfrastTeamSnapshot,
        profileId: String?,
        now: Long,
    ): RegularCountdownItem? {
        if (!cfg.regularFiammettaEnabled) return null
        // 重启丢失倒计时时先恢复回岗；已有回岗条目的时间戳仍由入口保留。
        if (snap.pendingFiammettaReapply != null) return RegularFiammettaPlanner.buildReapplyItem(now)
        val operBoxRepo = org.koin.core.context.GlobalContext.getOrNull()
            ?.getOrNull<com.aliothmoon.maameow.data.repository.OperBoxRepository>() ?: return null
        operBoxRepo.isLoaded.first { it }
        if (!RegularFiammettaPlanner.hasFiammetta(operBoxRepo.snapshotOf(profileId))) return null
        val picked = RegularFiammettaPlanner.pickNextTarget(cfg, snap.fiammettaNextIndex) ?: return null
        val triggerAt = RegularFiammettaPlanner.restoredTriggerMs(cfg, snap, now) ?: return null
        return RegularFiammettaPlanner.buildCountdownItem(triggerAt, now, picked.first)
    }

}
