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
    private val knownOperatorNames: () -> Collection<String> = { emptyList() },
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
                "RegularFiammettaReapplyResult" -> handleRegularFiammettaReapplyResult(details)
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
            val box = operBoxRepo.snapshotOf(session.profileId)
            val known = buildSet {
                knownOperatorNames().forEach { name -> if (name.isNotBlank()) add(name.trim()) }
                box.owned.forEach { op -> if (op.name.isNotBlank()) add(op.name.trim()) }
                box.notOwned.forEach { op -> if (op.name.isNotBlank()) add(op.name.trim()) }
            }
            val cleanedRooms = RegularInfrastShiftPlanner.sanitizeRooms(rooms, known)
            repo.setScanResult(dormCount, dormCapacity, dormNames, cleanedRooms, session.profileId)
            append("基建队伍识别完成：${cleanedRooms.size} 个设施，${dormCount} 个宿舍（${dormCapacity} 空位）", LogLevel.INFO)
        }

        /** 只按已确认结果迁移待办；旧核心缺少证据契约时保留现场并停止自动回岗。 */
        private suspend fun handleRegularInfrastShiftResult(details: JSONObject?) {
            val mode = details?.getString("mode") ?: return
            val snap = repo.snapshotOf(session.profileId)
            val now = nowMillis()
            val swapped = details.getJSONArray("swapped_rooms")?.mapNotNull { it?.toString() }.orEmpty()
            if (details.getIntValue("shift_evidence_version") != 1) {
                repo.updatePendingShiftBackRooms((snap.pendingShiftBackRooms + swapped).distinct(), session.profileId)
                for (action in listOf("SHIFT_OUT", "SHIFT_BACK", "SHIFT_BACK_RESCAN")) replaceAction(action, emptyList())
                append("核心缺少换班证据协议，已保留待办；请更新配套核心后再核实", LogLevel.WARNING)
                return
            }
            val candidates = details.getJSONArray("candidate_swapped_rooms")?.mapNotNull { it?.toString() }.orEmpty()
                .filter { it in snap.pendingShiftOutRooms }
            val outgoing = if (mode == "shift_out") swapped else candidates
            val returned = if (mode == "shift_out") emptyList() else swapped
            val scanOk = details.getBooleanValue("dorm_scan_ok")
            val rest = details.getJSONObject("dorm_rest_times")?.entries.orEmpty()
                .mapNotNull { (name, value) -> value?.toString()?.toIntOrNull()?.takeIf { it > 0 }?.let { name to it } }
                .toMap().takeIf { scanOk }.orEmpty()
            val remaining = RegularInfrastShiftPlanner.collectPendingShiftBackRooms(outgoing,
                snap.pendingShiftBackRooms.filterNot { it in returned }, snap.rooms, snap.selections, rest)
            val pendingOut = snap.pendingShiftOutRooms.filterNot { it in outgoing || it in remaining }
            repo.updatePendingShiftOutRooms(pendingOut, session.profileId)
            repo.updatePendingShiftBackRooms(remaining, session.profileId)
            if (outgoing.isNotEmpty()) repo.markShiftedOutToday(now, session.profileId)
            schedulePendingBack(details, snap.copy(pendingShiftOutRooms = pendingOut), remaining, rest, now)
            if (mode == "shift_out" && outgoing.isNotEmpty()) armFiammettaAfterShiftOutIfNeeded(store, now)
            if (remaining.isEmpty() || pendingOut.isNotEmpty()) scheduleNextShiftOutAfterBack(snap.copy(pendingShiftOutRooms = pendingOut), repo, store, now)
            append("基建换班核验：换下 ${outgoing.size} 间，换回 ${returned.size} 间，待换下 ${pendingOut.size} 间，待核实/换回 ${remaining.size} 间", LogLevel.INFO)
        }

        /** 同一份完整扫描重排本档案待办；切队未知的零秒结果也只能低频核验。 */
        private suspend fun schedulePendingBack(
            details: JSONObject, snap: InfrastTeamSnapshot, remaining: List<String>, rest: Map<String, Int>, now: Long,
        ) {
            val full = details.getJSONArray("dorm_full_operators")?.mapNotNull { it?.toString() }?.toSet().orEmpty()
            val deferred = details.getJSONObject("deferred_rooms")
            val items = RegularInfrastShiftPlanner.computeShiftBackSchedule(remaining, snap.rooms, snap.selections,
                rest, now, dormFullOperators = full, dormScanOk = details.getBooleanValue("dorm_scan_ok") &&
                    snap.pendingShiftOutRooms.none { it.startsWith("控制中枢") })
                .map { item ->
                    if (item.roomKeys.any { deferred?.getString(it) == "queue_unverified" })
                        item.copy(actionType = "SHIFT_BACK_RESCAN", triggerAtMs = now + 30 * 60_000L)
                    else item
                }
            replaceAction("SHIFT_BACK", items.filter { it.actionType == "SHIFT_BACK" })
            replaceAction("SHIFT_BACK_RESCAN", items.filter { it.actionType == "SHIFT_BACK_RESCAN" })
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
            if (snap.pendingFiammettaReapply != null) return
            val picked = RegularFiammettaPlanner.pickNextTarget(cfg, snap.fiammettaNextIndex) ?: return
            val triggerAt = RegularFiammettaPlanner.computeFallbackAfterShiftMs(cfg, true, now)
            upsert(listOf(RegularFiammettaPlanner.buildCountdownItem(triggerAt, now, picked.first)))
        }

        /** 换回一队后若有超容量顺延批次则 30 分钟后核验换下，否则按 24h 设定注册次日换班。 */
        private suspend fun scheduleNextShiftOutAfterBack(
            snap: InfrastTeamSnapshot,
            repo: InfrastTeamRepository,
            store: RegularCountdownStore,
            now: Long,
        ) {
            val pending = snap.pendingShiftOutRooms
            if (pending.isNotEmpty()) {
                val nextBatch = RegularCountdownItem(
                    id = "INFRAST_SHIFT_OUT",
                    module = RegularCountdownModule.INFRAST,
                    slotIndex = 0,
                    triggerAtMs = now + 30 * 60_000L,
                    recordedAtMs = now,
                    actionType = "SHIFT_OUT",
                    label = "顺延换下一队",
                    roomKeys = pending,
                )
                run { upsert(listOf(nextBatch)) }
                append("30 分钟后核验换下剩余 ${pending.size} 个设施", LogLevel.INFO)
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
            if (cfg.regularFiammettaEnabled && snap.pendingFiammettaReapply == null) {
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
            // 明确回报失败时直接退出，避免写入常规周期覆盖执行器的 5 分钟错误重试。
            if (subDetails?.containsKey("ok") == true && !subDetails.getBooleanValue("ok")) return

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
            if (snap.pendingFiammettaReapply != null) return
            if (status == "reapply_failed") {
                recordFiammettaReapply(subDetails, snap, cfg)
                return
            }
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

        /** 配对已消耗时仅推进一次游标，并把回岗作为独立持久化待办。 */
        private suspend fun recordFiammettaReapply(details: JSONObject, snap: InfrastTeamSnapshot, cfg: InfrastConfig) {
            val target = details.getString("target_operator").orEmpty()
            val pending = PendingFiammettaReapply(target, details.getString("room_key").orEmpty(),
                details.getString("display_name").orEmpty(), details.getIntValue("primary_queue"),
                details.getIntValue("protect_queue", RegularFiammettaPlanner.resolveProtectQueue(target, snap)))
            repo.updateFiammettaNextIndex(RegularFiammettaPlanner.advanceIndexAfterSwap(cfg, target, snap.fiammettaNextIndex), session.profileId)
            repo.updatePendingFiammettaReapply(pending, session.profileId)
            val rest = details.getIntValue("fiammetta_rest_seconds")
            if (rest > 0) repo.updateFiammettaStatus(nowMillis() + rest * 1000L, false, session.profileId)
            replaceAction("FIAMMETTA_SWAP", emptyList())
            replaceAction("FIAMMETTA_REAPPLY", listOf(RegularFiammettaPlanner.buildReapplyItem(nowMillis())))
            append("菲亚已配对但回岗失败（$target），2 分钟后仅重试回岗", LogLevel.WARNING)
        }

        /** 只接受本档案同房间结果；失败最多三次，绝不重新执行配对。 */
        private suspend fun handleRegularFiammettaReapplyResult(details: JSONObject?) {
            val snap = repo.snapshotOf(session.profileId)
            val pending = snap.pendingFiammettaReapply ?: return
            if (details?.getString("room_key") != pending.roomKey || !details.containsKey("ok")) return
            val ok = details.getBooleanValue("ok")
            if (!ok && pending.attempts < 3) {
                repo.updatePendingFiammettaReapply(pending.copy(attempts = pending.attempts + 1), session.profileId)
                replaceAction("FIAMMETTA_REAPPLY", listOf(RegularFiammettaPlanner.buildReapplyItem(nowMillis(), 300_000L)))
                append("菲亚回岗未确认（${pending.roomKey}），5 分钟后重试，第 ${pending.attempts + 1}/3 次", LogLevel.WARNING)
                return
            }
            repo.updatePendingFiammettaReapply(null, session.profileId)
            replaceAction("FIAMMETTA_REAPPLY", emptyList())
            append(if (ok) "菲亚目标回岗已确认（${pending.roomKey}）" else "菲亚回岗重试已达 3 次上限（${pending.roomKey}），停止自动回岗，请手动核实",
                if (ok) LogLevel.INFO else LogLevel.WARNING)
            val cfg = session.config ?: return
            val now = nowMillis()
            val next = RegularFiammettaPlanner.pickNextTarget(cfg, snap.fiammettaNextIndex)
            val trigger = if (cfg.regularFiammettaEnabled && snap.fiammettaRecoverAtMs > 0L)
                RegularFiammettaPlanner.restoredTriggerMs(cfg, snap, now) else null
            repo.updateFiammettaStatus(snap.fiammettaRecoverAtMs, trigger == null, session.profileId)
            replaceAction("FIAMMETTA_SWAP", if (trigger != null && next != null)
                listOf(RegularFiammettaPlanner.buildCountdownItem(trigger, now, next.first)) else emptyList())
        }
    }
}
