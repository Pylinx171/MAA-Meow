package com.aliothmoon.maameow.extension.regular

import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.data.repository.OperBoxRepository
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import com.aliothmoon.maameow.extension.ClueReciprocity

/**
 * 基建回调状态处理；仓库和执行会话显式传入，不解析界面状态或组合服务。
 * 每条回调持有固定配置档快照，普通页仅允许更新识别数据，不生成定期倒计时。
 */
class RegularInfrastCallbackHandler(
    private val store: RegularCountdownStore,
    private val repo: InfrastTeamRepository,
    private val operBoxRepo: OperBoxRepository,
    private val logger: MaaSessionLogger,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    /** 由 Router 在串行协程中调用；识别数据通用，定期状态变更必须有定期会话。 */
    suspend fun handle(what: String, details: JSONObject?, session: RegularCallbackRouter.Session) {
        val bound = Bound(session)
        if (what == "RegularInfrastTeamsScanned") { bound.scan(details); return }
        if (!session.isRegular) return
        bound.dispatch(what, details)
    }

    /** 每条事件独立捕获归属，挂起恢复后也不读取其他页面的新配置。 */
    private inner class Bound(
        private val session: RegularCallbackRouter.Session,
    ) {
        /** 所有续排在落盘前绑定捕获的会话档案，纯规划函数无需读取界面状态。 */
        private suspend fun upsert(items: List<RegularCountdownItem>) =
            store.upsertItems(items.map { it.copy(profileId = session.profileId) })

        /** 替换本档案动作，不删除其他档案同名的换回或菲亚任务。 */
        private suspend fun replaceAction(action: String, items: List<RegularCountdownItem>) =
            store.replaceModuleActionItems(RegularCountdownModule.INFRAST, action,
                items.map { it.copy(profileId = session.profileId) }, session.profileId)

        /** 基建分派不承接公招、日志或普通页面的定期副作用。 */
        suspend fun dispatch(what: String, details: JSONObject?) {
            when (what) {
                "RegularInfrastShiftResult" -> handleRegularInfrastShiftResult(details)
                "RegularFiammettaSwapResult" -> handleRegularFiammettaSwapResult(details)
                "RegularClueReciprocityDone" -> handleRegularClueReciprocityDone(details)
                "RegularSecondaryShiftDone" -> handleRegularSecondaryShiftDone(details)
            }
        }
        /** 识别扫描可从两页执行，写入固定配置档。 */
        fun scan(details: JSONObject?) = handleRegularInfrastTeamsScanned(details)
        /** 沿用会话日志入口，不依赖任何界面组件。 */
        private fun append(text: String, level: LogLevel) = logger.append(LogItem(content = text, level = level))
        /** 接收「更新数据 · 队伍识别」回调，将工作区各队干员名单与宿舍空位落盘至对应 Profile。 */
        private fun handleRegularInfrastTeamsScanned(subDetails: JSONObject?) {
            val dormCount = subDetails?.getIntValue("dorm_count") ?: 0
            val dormCapacity = subDetails?.getIntValue("dorm_capacity") ?: (dormCount * 5)
            val dormNames = subDetails?.getJSONArray("dorm_names")
                ?.mapNotNull { it?.toString()?.takeIf { s -> s.isNotBlank() } } ?: emptyList()
            val roomsArr = subDetails?.getJSONArray("rooms") ?: return
            val rooms = buildList {
                for (i in 0 until roomsArr.size) {
                    val roomObj = roomsArr.getJSONObject(i) ?: continue
                    val key = roomObj.getString("room_key") ?: continue
                    val name = roomObj.getString("display_name") ?: key
                    val teamsArr = roomObj.getJSONArray("teams") ?: continue
                    val teams = (0 until teamsArr.size).mapNotNull { j ->
                        val tObj = teamsArr.getJSONObject(j) ?: return@mapNotNull null
                        val ops = tObj.getJSONArray("operators")
                            ?.mapNotNull { it?.toString()?.takeIf { s -> s.isNotBlank() } } ?: emptyList()
                        InfrastTeamRecord(tObj.getIntValue("queue_index"), ops)
                    }
                    add(InfrastRoomTeams(key, name, teams))
                }
            }
            repo.setScanResult(dormCount, dormCapacity, dormNames, rooms, session.profileId)
            append("基建队伍识别完成：${rooms.size} 个设施，${dormCount} 个宿舍（${dormCapacity} 空位）", LogLevel.INFO)
        }

        /** 接收定时换班执行结果，分派 shift_out 算休息时间或 shift_back 顺延/次日调度。 */
        private suspend fun handleRegularInfrastShiftResult(subDetails: JSONObject?) {
            val mode = subDetails?.getString("mode") ?: return
            val snap = repo.snapshotOf(session.profileId)
            val now = nowMillis()
            if (mode == "shift_out") {
                scheduleShiftBackFromResult(subDetails, snap, repo, store, now)
            } else {
                handleShiftBackOrRescanResult(mode, subDetails, snap, repo, store, now)
            }
        }

        /** 根据 shift_out 扫到的宿舍剩余休息时间，合并历史待换回设施并注册倒计时。 */
        private suspend fun scheduleShiftBackFromResult(
            subDetails: JSONObject,
            snap: InfrastTeamSnapshot,
            repo: InfrastTeamRepository,
            store: RegularCountdownStore,
            now: Long,
        ) {
            val swapped = subDetails.getJSONArray("swapped_rooms")
                ?.mapNotNull { it?.toString()?.takeIf { s -> s.isNotBlank() } } ?: emptyList()
            if (swapped.isNotEmpty()) repo.markShiftedOutToday(now, session.profileId)
            val restMap = subDetails.getJSONObject("dorm_rest_times")
                ?.entries?.associate { it.key to ((it.value as? Number)?.toInt() ?: 0) } ?: emptyMap()
            val mergedPending = RegularInfrastShiftPlanner
                .collectPendingShiftBackRooms(swapped, snap.pendingShiftBackRooms, snap.rooms, snap.selections, restMap)
            repo.updatePendingShiftBackRooms(mergedPending, session.profileId)
            val items = RegularInfrastShiftPlanner
                .computeShiftBackSchedule(mergedPending, snap.rooms, snap.selections, restMap, now)
            run {
                replaceAction("SHIFT_BACK_RESCAN", emptyList())
                replaceAction("SHIFT_BACK", items)
                armFiammettaAfterShiftOutIfNeeded(store, now)
            }
            append("基建换下一队完成：本次 ${swapped.size} 间，待换回 ${mergedPending.size} 间，生成 ${items.size} 条倒计时", LogLevel.INFO)
        }

        /** 处理换回或重扫回调：移除已换回设施，仍有未恢复设施时重排倒计时，否则安排次日换班。 */
        private suspend fun handleShiftBackOrRescanResult(
            mode: String,
            subDetails: JSONObject?,
            snap: InfrastTeamSnapshot,
            repo: InfrastTeamRepository,
            store: RegularCountdownStore,
            now: Long,
        ) {
            val swapped = subDetails?.getJSONArray("swapped_rooms")
                ?.mapNotNull { it?.toString()?.takeIf { s -> s.isNotBlank() } }?.toSet() ?: emptySet()
            val candidateSwapped = subDetails?.getJSONArray("candidate_swapped_rooms")
                ?.mapNotNull { it?.toString()?.takeIf { s -> s.isNotBlank() } }.orEmpty()
            val restMap = subDetails?.getJSONObject("dorm_rest_times")
                ?.entries?.associate { it.key to ((it.value as? Number)?.toInt() ?: 0) } ?: emptyMap()
            val baseRemaining = snap.pendingShiftBackRooms.filterNot { it in swapped }
            val candidateKeys = candidateSwapped.filter { it in snap.pendingShiftOutRooms }.distinct()
            val pendingOut = snap.pendingShiftOutRooms.filterNot { it in candidateKeys }
            repo.updatePendingShiftOutRooms(pendingOut, session.profileId)
            val candidateItems = RegularInfrastShiftPlanner
                .computeShiftBackSchedule(candidateKeys, snap.rooms, snap.selections, restMap, now,
                    idPrefix = "INFRAST_SHIFT_BACK_CANDIDATE_${now}")
                .map { it.copy(label = it.label.replace("换回一队", "换回候选主队")) }
            if (candidateItems.isNotEmpty()) run { upsert(candidateItems) }
            val remaining = (baseRemaining + candidateKeys).distinct()
            repo.updatePendingShiftBackRooms(remaining, session.profileId)
            if (mode == "shift_back_rescan" && remaining.isNotEmpty()) {
                val items = RegularInfrastShiftPlanner
                    .computeShiftBackSchedule(remaining, snap.rooms, snap.selections, restMap, now)
                run {
                    replaceAction("SHIFT_BACK_RESCAN", emptyList())
                    replaceAction("SHIFT_BACK", items)
                }
                append("重扫宿舍完成：已换回 ${swapped.size} 间，剩余 ${remaining.size} 间继续休息", LogLevel.INFO)
                return
            }
            if (remaining.isEmpty()) {
                scheduleNextShiftOutAfterBack(snap.copy(pendingShiftOutRooms = pendingOut), repo, store, now)
            }
        }

        /** 若开启菲亚换心情且暂无更早菲亚倒计时，在换下一队后按 3.5h 窗口预约检查宿舍空位。 */
        private suspend fun armFiammettaAfterShiftOutIfNeeded(
            store: RegularCountdownStore,
            now: Long,
        ) {
            val cfg = session.config ?: return
            if (!cfg.regularFiammettaEnabled) return
            if (!RegularFiammettaPlanner.hasFiammetta(operBoxRepo.snapshotOf(session.profileId))) return
            val snap = repo.snapshotOf(session.profileId)
            val picked = RegularFiammettaPlanner.pickNextTarget(cfg, snap.fiammettaNextIndex) ?: return
            val triggerAt = RegularFiammettaPlanner.computeFallbackAfterShiftMs(cfg, true, now)
            upsert(listOf(RegularFiammettaPlanner.buildCountdownItem(triggerAt, now, picked.first)))
        }

        /** 换回一队后若有超容量顺延批次则 2 分钟后顺延换下，否则按 24h 设定注册次日换班。 */
        private suspend fun scheduleNextShiftOutAfterBack(
            snap: InfrastTeamSnapshot,
            repo: InfrastTeamRepository,
            store: RegularCountdownStore,
            now: Long,
        ) {
            val pending = snap.pendingShiftOutRooms
            if (pending.isNotEmpty()) {
                repo.updatePendingShiftOutRooms(emptyList(), session.profileId)
                val nextBatch = RegularCountdownItem(
                    id = "INFRAST_SHIFT_OUT",
                    module = RegularCountdownModule.INFRAST,
                    slotIndex = 0,
                    triggerAtMs = now + 2 * 60_000L,
                    recordedAtMs = now,
                    actionType = "SHIFT_OUT",
                    label = "顺延换下一队",
                    roomKeys = pending,
                )
                run { upsert(listOf(nextBatch)) }
                append("基建换回一队完成，2 分钟后顺延换下剩余 ${pending.size} 个设施", LogLevel.INFO)
                return
            }
            val cfg = session.config ?: return
            val toUpsert = mutableListOf<RegularCountdownItem>()
            if (cfg.regularShiftEnabled) {
                val nextDaily = RegularInfrastShiftPlanner
                    .computeNextDailyTriggerMs(cfg.regularShiftHour, cfg.regularShiftMinute, now)
                toUpsert += RegularCountdownItem(
                    id = "INFRAST_SHIFT_OUT",
                    module = RegularCountdownModule.INFRAST,
                    slotIndex = 0,
                    triggerAtMs = nextDaily,
                    recordedAtMs = now,
                    actionType = "SHIFT_OUT",
                    label = "定时换班(换下)",
                )
            }
            // 当天所有一队换回完成后，2 分钟后自动触发首轮菲亚换心情
            if (cfg.regularFiammettaEnabled) {
                if (RegularFiammettaPlanner
                        .hasFiammetta(operBoxRepo.snapshotOf(session.profileId))
                ) {
                    RegularFiammettaPlanner
                        .pickNextTarget(cfg, snap.fiammettaNextIndex)?.let { (targetName, _) ->
                            repo.updateFiammettaStatus(snap.fiammettaRecoverAtMs, false, session.profileId)
                            toUpsert += RegularFiammettaPlanner
                                .buildCountdownItem(now + 2 * 60_000L, now, targetName)
                        }
                }
            }
            if (toUpsert.isNotEmpty()) run { upsert(toUpsert) }
        }

        /** 接收定期除草「礼尚往来」完成回调，写入下次轮询并按需重排次日线索交流时间。 */
        private suspend fun handleRegularClueReciprocityDone(subDetails: JSONObject?) {
            if (!session.isRegular) return
            val cfg = session.config ?: return
            if (!cfg.regularClueReciprocityEnabled) return

            val allowUnlock = subDetails?.getBooleanValue("allow_unlock") == true
            val intervalMin = cfg.regularCluePollIntervalMinutes.coerceAtLeast(10)
            val now = nowMillis()
            val items = mutableListOf(
                RegularCountdownItem(
                    id = "INFRAST_CLUE_POLL",
                    module = RegularCountdownModule.INFRAST,
                    slotIndex = 2,
                    triggerAtMs = now + intervalMin * 60_000L,
                    recordedAtMs = now,
                    actionType = "CLUE_POLL",
                    label = "礼尚往来",
                )
            )
            val hasExchange = store.items.value.any {
                it.module == RegularCountdownModule.INFRAST && it.profileId == session.profileId &&
                    it.actionType == "CLUE_EXCHANGE"
            }
            if (allowUnlock || !hasExchange) {
                items += RegularInfrastShiftPlanner.buildClueExchangeItem(
                    cfg = cfg,
                    nowMs = now,
                    baseNowMs = if (allowUnlock) now + 60_000L else now,
                )
            }
            run { upsert(items) }
            com.aliothmoon.maameow.extension.ClueReciprocitySync.syncNow()
            ClueReciprocity.notifyLedgerChanged()
        }

        /** 接收「二队换班」完成回调，滚动预约次日同一时刻。 */
        private suspend fun handleRegularSecondaryShiftDone(subDetails: JSONObject?) {
            if (!session.isRegular) return
            val cfg = session.config ?: return
            if (!cfg.regularSecondaryShiftEnabled) return
            val swapped = subDetails?.getJSONArray("swapped_rooms")?.size ?: 0
            val now = nowMillis()
            val triggeredId = store.activeInfrastTrigger?.id
                ?: store.items.value.filter { it.profileId == session.profileId && it.actionType == "SECONDARY_SHIFT" && it.triggerAtMs <= now }
                    .minByOrNull { it.triggerAtMs }?.id
                ?: return
            val next = RegularInfrastShiftPlanner
                .buildSecondaryShiftItems(cfg, now, now + 60_000L)
                .firstOrNull { it.id == triggeredId || (triggeredId == "INFRAST_SECONDARY_SHIFT" && it.slotIndex == 4) }
                ?: return
            run { upsert(listOf(next)) }
            append("二队换班完成：已轮换 $swapped 个非主力基建", LogLevel.INFO)
        }

        /** 处理菲亚换心情回调：成功则按实际目标推进轮换并按恢复时间避开次日换班，未满心情则顺延。 */
        private suspend fun handleRegularFiammettaSwapResult(subDetails: JSONObject?) {
            val cfg = session.config ?: return
            if (!cfg.regularFiammettaEnabled) return

            val status = subDetails?.getString("status") ?: return
            val targetOp = subDetails.getString("target_operator").orEmpty()
            val restSec = subDetails.getIntValue("fiammetta_rest_seconds")
            val snap = repo.snapshotOf(session.profileId)
            val now = nowMillis()
            var nextIndex = snap.fiammettaNextIndex
            if (status == "swapped") {
                nextIndex = RegularFiammettaPlanner
                    .advanceIndexAfterSwap(cfg, targetOp, snap.fiammettaNextIndex)
                repo.updateFiammettaNextIndex(nextIndex, session.profileId)
            }
            val nextTargetName = RegularFiammettaPlanner
                .pickNextTarget(cfg, nextIndex)?.first ?: targetOp
            val retrySec = when (status) {
                "not_found", "dorm_full" -> 1800
                "targets_resting" -> if (restSec > 0) restSec else 1800
                else -> restSec
            }
            val nextTrigger = RegularFiammettaPlanner.computeNextFiammettaTriggerMs(now, retrySec, cfg)
            val recoverAtMs = if (status != "targets_resting" && restSec > 0) now + restSec * 1000L else 0L
            repo.updateFiammettaStatus(recoverAtMs, deferred = nextTrigger == null, profileId = session.profileId)
            val items = nextTrigger?.let {
                listOf(RegularFiammettaPlanner.buildCountdownItem(it, now, nextTargetName))
            } ?: emptyList()
            run {
                replaceAction("FIAMMETTA_SWAP", items)
            }
            val msg = when {
                status == "swapped" && nextTrigger != null -> "菲亚换心情完成（$targetOp），已预约下一轮：$nextTargetName"
                status == "swapped" -> "菲亚换心情完成（$targetOp），恢复时间临近次日换班，已延后至换回后"
                status == "dorm_full" && nextTrigger != null -> "宿舍全员休息中暂无空位，已预约 30 分钟后重试"
                status == "dorm_full" -> "宿舍全员休息且恢复临近次日换班，已延后至换回后"
                status == "targets_resting" && nextTrigger != null -> "目标或队友仍在宿舍休息，已预约最早可用候选恢复后重试"
                status == "targets_resting" -> "目标或队友仍在宿舍休息且临近次日换班，已延后至换回后"
                status == "resting" && nextTrigger != null -> "菲亚梅塔仍在宿舍休息，已顺延至恢复后继续换心情"
                status == "resting" -> "菲亚梅塔仍在宿舍休息且恢复临近次日换班，已延后至换回后"
                else -> "未找到菲亚梅塔或目标干员（$targetOp），已预约稍后重试"
            }
            append(msg, LogLevel.INFO)
        }

    }
}
