package com.aliothmoon.maameow.extension.regular

import kotlinx.coroutines.flow.first
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/** 单个房间的定时换班目标（1-based 队列索引）。 */
data class ShiftTarget(
    val roomKey: String,
    val displayName: String,
    val primaryQueue: Int,
    val secondaryQueue: Int,
)

/** 按宿舍容量分批换下的规划结果。 */
data class ShiftOutBatchPlan(
    val batchTargets: List<ShiftTarget>,
    val pendingRoomKeys: List<String>,
)

/** 主队与候选主队分区；人数使用去交集后的唯一干员数量。 */
data class PrimaryCandidatePartition(
    val primaryRoomKeys: List<String>,
    val candidateRoomKeys: List<String>,
    val primaryOpCount: Int,
    val totalOpCount: Int,
)

/**
 * 定期除草「基建定时换班」纯确定性排班与倒计时计算器：
 * 1. 剔除跨队/跨房间复用干员（交集干员）后再按木桶原理计算队伍休息完成时间；
 * 2. 严格遵守「控制中枢一队休息完成后再开始换回」的底线；
 * 3. 超出宿舍总空位时优先让控制中枢进入首批宿舍，剩余设施顺延至下一批。
 */
object RegularInfrastShiftPlanner {
    /** 清洗干员名称空白字符用于匹配。 */
    fun cleanName(raw: String): String = raw.filterNot(Char::isWhitespace)

    /** 去空白；含汉字且以 ASCII 噪声开头时剥离前导 ASCII（如 L至简 -> 至简、1苍苔 -> 苍苔）。 */
    fun normalizeOperatorName(raw: String): String {
        val cleaned = cleanName(raw)
        val firstCjk = cleaned.indexOfFirst { it in '\u4E00'..'\u9FFF' }
        if (firstCjk > 0 && cleaned.substring(0, firstCjk).all { it.code < 0x80 }) {
            return cleaned.substring(firstCjk)
        }
        return cleaned
    }

    /** 归一化后相等，或较短方含 >=4 汉字且为较长方前缀时视为同一干员（防止 夜刀 误配 麒麟R夜刀）。 */
    fun operatorNamesMatch(a: String, b: String): Boolean {
        val na = normalizeOperatorName(a)
        val nb = normalizeOperatorName(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return true
        val shorter = if (na.length <= nb.length) na else nb
        val longer = if (na.length <= nb.length) nb else na
        return shorter.count { it in '\u4E00'..'\u9FFF' } >= 4 && longer.startsWith(shorter)
    }

    /** 判断某设施的指定主力一队去除交集后的有效干员名单；若全员重合则退化保留全队。 */
    fun removeIntersectionOperators(
        room: InfrastRoomTeams,
        primaryQueueIndex: Int,
        allRooms: List<InfrastRoomTeams>,
    ): List<String> {
        val primaryOps = room.teams.firstOrNull { it.queueIndex == primaryQueueIndex }?.operators.orEmpty()
        if (primaryOps.isEmpty()) return emptyList()

        val otherOps = HashSet<String>()
        for (otherRoom in allRooms) {
            for (team in otherRoom.teams) {
                if (otherRoom.roomKey == room.roomKey && team.queueIndex == primaryQueueIndex) continue
                team.operators.forEach { op ->
                    val cleaned = cleanName(op)
                    if (cleaned.isNotEmpty()) otherOps += cleaned
                }
            }
        }
        val unique = primaryOps.filter { cleanName(it) !in otherOps }
        return unique.ifEmpty { primaryOps }
    }

    /** 解析某房间的目标二队索引（2 队自动推导，≥3 队取用户指定或首个非一队）。 */
    fun resolveSecondaryQueue(room: InfrastRoomTeams, selection: InfrastRoomSelection): Int {
        val others = room.teams.map { it.queueIndex }.filter { it != selection.primaryQueueIndex }
        if (others.isEmpty()) return 0
        if (selection.secondaryQueueIndex in others) return selection.secondaryQueueIndex
        return others.first()
    }

    /** 统计当前已勾选主力一队去交集且去重后的实际待休息干员数（与更新数据识别人数一致）。 */
    fun countSelectedRestingOperators(
        rooms: List<InfrastRoomTeams>,
        selections: Map<String, InfrastRoomSelection>,
    ): Int {
        val resting = HashSet<String>()
        for (room in rooms) {
            val sel = selections[room.roomKey] ?: continue
            if (sel.primaryQueueIndex <= 0) continue
            removeIntersectionOperators(room, sel.primaryQueueIndex, rooms).forEach { op ->
                val cleaned = cleanName(op)
                if (cleaned.isNotEmpty()) resting += cleaned
            }
        }
        return resting.size
    }

    /** 启动前校验实际选中的队列，队伍重扫后过期索引不能冒充已完成配置。 */
    fun hasValidPrimaryTeams(
        rooms: List<InfrastRoomTeams>, selections: Map<String, InfrastRoomSelection>,
        requireSecondary: Boolean,
    ): Boolean {
        val selected = rooms.filter { (selections[it.roomKey]?.primaryQueueIndex ?: 0) > 0 }
        return selected.isNotEmpty() && selected.all { room ->
            val selection = selections.getValue(room.roomKey)
            val primary = room.teams.firstOrNull { it.queueIndex == selection.primaryQueueIndex }
            primary?.operators?.any { it.isNotBlank() } == true && (!requireSecondary ||
                room.teams.any { it.queueIndex == resolveSecondaryQueue(room, selection) &&
                    it.operators.any { name -> name.isNotBlank() } })
        }
    }

    /** 控制中枢优先，其余按勾选顺序累计；首次超容量后全部保留为候选。 */
    fun partitionPrimaryAndCandidateRooms(
        rooms: List<InfrastRoomTeams>,
        selections: Map<String, InfrastRoomSelection>,
        selectionOrder: List<String>,
        dormCapacity: Int,
    ): PrimaryCandidatePartition {
        val capacity = dormCapacity.takeIf { it > 0 } ?: 20
        val ordered = rooms.filter { (selections[it.roomKey]?.primaryQueueIndex ?: 0) > 0 }
            .sortedWith(compareBy<InfrastRoomTeams> { !it.roomKey.startsWith("控制中枢") }
                .thenBy { selectionOrder.indexOf(it.roomKey).takeIf { n -> n >= 0 } ?: Int.MAX_VALUE })
        val primary = mutableListOf<String>()
        val candidate = mutableListOf<String>()
        val used = linkedSetOf<String>()
        var primaryCount = 0
        for (room in ordered) {
            val ops = removeIntersectionOperators(room, selections.getValue(room.roomKey).primaryQueueIndex, rooms)
                .map(::cleanName).filter { it.isNotEmpty() }
            used += ops
            if (candidate.isEmpty() && (used.size <= capacity || room.roomKey.startsWith("控制中枢"))) {
                primary += room.roomKey
                primaryCount = used.size
            } else candidate += room.roomKey
        }
        return PrimaryCandidatePartition(primary, candidate, primaryCount, used.size)
    }

    /** 按宿舍总空位规划首批换下与顺延批次（强制优先保证控制中枢进首批）。 */
    fun planShiftOutBatches(
        rooms: List<InfrastRoomTeams>,
        selections: Map<String, InfrastRoomSelection>,
        dormCapacity: Int,
        onlyRoomKeys: Set<String>? = null,
        selectionOrder: List<String> = emptyList(),
    ): ShiftOutBatchPlan {
        val capacity = if (dormCapacity > 0) dormCapacity else 20
        val partition = partitionPrimaryAndCandidateRooms(rooms, selections, selectionOrder, dormCapacity)
        val candidates = rooms.mapNotNull { room ->
            if (onlyRoomKeys != null && room.roomKey !in onlyRoomKeys) return@mapNotNull null
            val sel = selections[room.roomKey] ?: return@mapNotNull null
            if (sel.primaryQueueIndex <= 0) return@mapNotNull null
            val sec = resolveSecondaryQueue(room, sel)
            if (sec <= 0) return@mapNotNull null
            room to ShiftTarget(room.roomKey, room.displayName, sel.primaryQueueIndex, sec)
        }.sortedBy { (partition.primaryRoomKeys + partition.candidateRoomKeys).indexOf(it.first.roomKey) }

        val batch = mutableListOf<ShiftTarget>()
        val pending = mutableListOf<String>()
        val usedOps = HashSet<String>()
        for ((room, target) in candidates) {
            val ops = removeIntersectionOperators(room, target.primaryQueue, rooms)
                .map { cleanName(it) }.filter { it.isNotEmpty() }
            val nextCount = (usedOps + ops).size
            if (onlyRoomKeys == null && room.roomKey in partition.candidateRoomKeys) {
                pending += target.roomKey
            } else if (batch.isEmpty() || (pending.isEmpty() && nextCount <= capacity)) {
                batch += target
                usedOps += ops
            } else {
                pending += target.roomKey
            }
        }
        return ShiftOutBatchPlan(batch, pending)
    }

    /**
     * 根据宿舍 OCR 到的剩余休息秒数，计算已换下房间的分批换回倒计时列表：
     * - 去交集后取队内最大剩余秒数（木桶原理）；
     * - 应用控制中枢底线（早于控制中枢的推迟至与控制中枢同批换回）；
     * - 完整证据附加 2 分钟缓冲，缺证据则 30 分钟后重扫。
     */
    fun computeShiftBackSchedule(
        swappedRoomKeys: List<String>,
        rooms: List<InfrastRoomTeams>,
        selections: Map<String, InfrastRoomSelection>,
        dormRestSeconds: Map<String, Int>,
        nowMs: Long,
        idPrefix: String = "INFRAST_SHIFT_BACK",
        dormFullOperators: Set<String> = emptySet(),
        dormScanOk: Boolean = true,
        operatorReadyAtMs: Map<String, Long> = emptyMap(),
    ): List<RegularCountdownItem> {
        if (swappedRoomKeys.isEmpty()) return emptyList()
        val roomByKey = rooms.associateBy { it.roomKey }
        val roomSecMap = linkedMapOf<String, Int>()
        val fullNames = dormFullOperators.map(::cleanName).toSet()
        for (key in swappedRoomKeys) {
            val room = roomByKey[key] ?: continue
            val primaryIdx = selections[key]?.primaryQueueIndex?.takeIf { it > 0 }
                ?: if (room.teams.any { it.queueIndex == 1 }) 1 else continue
            val ops = removeIntersectionOperators(room, primaryIdx, rooms)
            val seconds = ops.map { op ->
                findRestSeconds(op, dormRestSeconds)
                    ?: 0.takeIf { hasFullMoodMatch(op, fullNames) || isVerifiedReady(op, operatorReadyAtMs, nowMs) }
            }
            // 缺少任一有效主力证据时只能重扫，不能用零秒补齐。
            roomSecMap[key] = if (dormScanOk && seconds.isNotEmpty() && seconds.none { it == null })
                seconds.filterNotNull().max() else -1
        }
        if (roomSecMap.isEmpty()) return emptyList()

        val controlSec = roomSecMap.entries
            .firstOrNull { it.key.startsWith("控制中枢") }
            ?.value ?: 0
        val grouped = linkedMapOf<Int, MutableList<String>>()
        for ((key, sec) in roomSecMap) {
            val effectiveSec = if (sec < 0 || controlSec < 0) -1 else maxOf(sec, controlSec)
            grouped.getOrPut(effectiveSec) { mutableListOf() }.add(key)
        }

        return grouped.entries.sortedBy { it.key }.mapIndexed { idx, (sec, keys) ->
            val names = keys.mapNotNull { roomByKey[it]?.displayName ?: it }.joinToString("、")
            RegularCountdownItem(
                id = "${idPrefix}_$idx",
                module = RegularCountdownModule.INFRAST,
                slotIndex = idx + 1,
                triggerAtMs = if (sec < 0) nowMs + 30 * 60_000L else RegularWaitPolicy.computeTriggerAtMs(nowMs, sec),
                recordedAtMs = nowMs,
                actionType = if (sec < 0) "SHIFT_BACK_RESCAN" else "SHIFT_BACK",
                label = if (sec < 0) "待核实休息($names)" else "换回一队($names)",
                roomKeys = keys,
            )
        }
    }

    /** 按 04:00 切日计算当前游戏日字符串（00:00~03:59 归属前一日，04:00 起归属当日）。 */
    fun currentGameDay(
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String = Instant.ofEpochMilli(nowMs).atZone(zoneId).minusHours(4).toLocalDate().toString()

    /** 合并本次换下、历史未换回及宿舍仍在休息中的主力设施，防止重复换下覆盖丢失换回计划。 */
    fun collectPendingShiftBackRooms(
        swappedRoomKeys: List<String>,
        existingPending: List<String>,
        rooms: List<InfrastRoomTeams>,
        selections: Map<String, InfrastRoomSelection>,
        dormRestSeconds: Map<String, Int>,
    ): List<String> {
        val validKeys = rooms.mapTo(HashSet()) { it.roomKey }
        val result = linkedSetOf<String>()
        swappedRoomKeys.filterTo(result) { it in validKeys }
        existingPending.filterTo(result) { it in validKeys }
        for (room in rooms) {
            val primaryIdx = selections[room.roomKey]?.primaryQueueIndex ?: 0
            if (primaryIdx <= 0 || room.roomKey in result) continue
            val ops = removeIntersectionOperators(room, primaryIdx, rooms)
            if (ops.any { (findRestSeconds(it, dormRestSeconds) ?: -1) > 0 }) {
                result += room.roomKey
            }
        }
        return result.toList()
    }

    /** 按 24 小时制计算下一次每日触发时间戳（今日未过取今日，否则顺延至明日）。 */
    fun computeNextDailyTriggerMs(
        hour: Int,
        minute: Int,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long {
        val safeHour = hour.coerceIn(0, 23)
        val safeMinute = minute.coerceIn(0, 59)
        val nowZoned = Instant.ofEpochMilli(nowMs).atZone(zoneId)
        var target = LocalDateTime.of(nowZoned.toLocalDate(), java.time.LocalTime.of(safeHour, safeMinute))
            .atZone(zoneId)
        if (!target.toInstant().isAfter(Instant.ofEpochMilli(nowMs))) {
            target = target.plusDays(1)
        }
        return target.toInstant().toEpochMilli()
    }

    /** 基建每日调度入口，保留调用点并委托增量补挂。 */
    suspend fun armDailyShiftIfEnabled(
        context: android.content.Context,
        chain: List<com.aliothmoon.maameow.data.model.TaskChainNode>,
        profileId: String?,
        repo: InfrastTeamRepository,
        store: RegularCountdownStore,
    ): Boolean? = RegularInfrastSchedule.armMissing(context, chain, profileId, repo, store)

    /** 解析无人机加速目标房间与（可选）主力一队干员列表；无效配置返回 null。 */
    data class DroneAssistTarget(
        val facility: String,
        val index: Int,
        val primaryOps: List<String>,
    )

    /** 解析有效设施编号；要求主队时缺少主队配置即返回空。 */
    fun resolveDroneTarget(
        roomKey: String,
        rooms: List<InfrastRoomTeams>,
        selections: Map<String, InfrastRoomSelection>,
        primaryOnly: Boolean,
    ): DroneAssistTarget? {
        val parts = roomKey.split('#')
        val base = parts.getOrNull(0)?.trim().orEmpty()
        val seq = parts.getOrNull(1)?.toIntOrNull() ?: return null
        val facility = when (base) {
            "贸易站" -> "Trade"
            "制造站" -> "Mfg"
            else -> return null
        }
        if (seq <= 0) return null
        if (!primaryOnly) return DroneAssistTarget(facility, seq - 1, emptyList())
        val room = rooms.firstOrNull { it.roomKey == roomKey } ?: return null
        val primaryIdx = selections[roomKey]?.primaryQueueIndex ?: 0
        if (primaryIdx <= 0) return null
        val ops = room.teams.firstOrNull { it.queueIndex == primaryIdx }?.operators
            ?.map { cleanName(it) }?.filter { it.isNotEmpty() }.orEmpty()
        if (ops.isEmpty()) return null
        return DroneAssistTarget(facility, seq - 1, ops)
    }

    /** 筛选所有未勾选主力一队且拥有 >=2 支预设队列的基建房间，供「二队换班」轮换使用。 */
    fun collectSecondaryShiftRooms(
        rooms: List<InfrastRoomTeams>,
        selections: Map<String, InfrastRoomSelection>,
    ): List<InfrastRoomTeams> = rooms.filter { room ->
        val primaryIdx = selections[room.roomKey]?.primaryQueueIndex ?: 0
        primaryIdx <= 0 && room.teams.size >= 2
    }

    /** 双时间点独立持久化；回调只滚动刚执行的编号。 */
    fun buildSecondaryShiftItems(
        cfg: com.aliothmoon.maameow.data.model.InfrastConfig,
        nowMs: Long,
        baseNowMs: Long = nowMs,
    ): List<RegularCountdownItem> = buildList {
        val times = listOf(cfg.regularSecondaryShiftHour to cfg.regularSecondaryShiftMinute) +
            if (cfg.regularSecondaryShift2Enabled) listOf(cfg.regularSecondaryShiftHour2 to cfg.regularSecondaryShiftMinute2) else emptyList()
        times.forEachIndexed { index, (hour, minute) ->
            add(RegularCountdownItem(
                id = "INFRAST_SECONDARY_SHIFT_${index + 1}", module = RegularCountdownModule.INFRAST,
                slotIndex = index + 4, triggerAtMs = computeNextDailyTriggerMs(hour, minute, baseNowMs),
                recordedAtMs = nowMs, actionType = "SECONDARY_SHIFT", label = "二队换班时间 ${index + 1}",
            ))
        }
    }

    /** 构造定期除草每日「礼尚往来·开启交流」倒计时项（支持传入 baseNowMs 防同分钟重入）。 */
    fun buildClueExchangeItem(
        cfg: com.aliothmoon.maameow.data.model.InfrastConfig,
        nowMs: Long,
        baseNowMs: Long = nowMs,
    ): RegularCountdownItem = RegularCountdownItem(
        id = "INFRAST_CLUE_EXCHANGE",
        module = RegularCountdownModule.INFRAST,
        slotIndex = 3,
        triggerAtMs = computeNextDailyTriggerMs(cfg.regularClueExchangeHour, cfg.regularClueExchangeMinute, baseNowMs),
        recordedAtMs = nowMs,
        actionType = "CLUE_EXCHANGE",
        label = "礼尚往来·开启交流",
    )

    /** 合并已确认入宿干员的预计回满时间戳，换下/换回时清理对应旧记录，待换回清空时整体归零。 */
    fun mergeOperatorReadyAtMs(
        existing: Map<String, Long>,
        outgoingRoomKeys: List<String>,
        returnedRoomKeys: List<String>,
        remainingPendingBack: List<String>,
        rooms: List<InfrastRoomTeams>,
        selections: Map<String, InfrastRoomSelection>,
        dormRestSeconds: Map<String, Int>,
        dormFullOperators: Set<String>,
        dormScanOk: Boolean,
        nowMs: Long,
    ): Map<String, Long> {
        if (remainingPendingBack.isEmpty()) return emptyMap()
        val merged = existing.toMutableMap()
        val roomByKey = rooms.associateBy { it.roomKey }
        for (key in outgoingRoomKeys + returnedRoomKeys) {
            val room = roomByKey[key] ?: continue
            val primaryIdx = selections[key]?.primaryQueueIndex?.takeIf { it > 0 }
                ?: if (room.teams.any { it.queueIndex == 1 }) 1 else continue
            val ops = removeIntersectionOperators(room, primaryIdx, rooms)
            ops.forEach { op ->
                merged.keys.filter { operatorNamesMatch(it, op) }.forEach { merged.remove(it) }
            }
        }
        if (dormScanOk) {
            dormRestSeconds.forEach { (name, sec) ->
                if (sec > 0) merged[normalizeOperatorName(name)] = nowMs + sec * 1000L
            }
            dormFullOperators.forEach { name ->
                val normalized = normalizeOperatorName(name)
                if (normalized.isNotEmpty()) merged[normalized] = nowMs
            }
        }
        return merged
    }

    /** 收集目标房间主队中已确认入宿且预计回满时间已到的干员名单，供 C++ 核心解除离宿死锁。 */
    fun collectVerifiedReadyOperators(
        rooms: List<InfrastRoomTeams>,
        selections: Map<String, InfrastRoomSelection>,
        targetRoomKeys: Set<String>,
        operatorReadyAtMs: Map<String, Long>,
        nowMs: Long,
    ): List<String> {
        if (operatorReadyAtMs.isEmpty()) return emptyList()
        val ready = linkedSetOf<String>()
        for (room in rooms) {
            if (room.roomKey !in targetRoomKeys) continue
            val primaryIdx = selections[room.roomKey]?.primaryQueueIndex?.takeIf { it > 0 }
                ?: if (room.teams.any { it.queueIndex == 1 }) 1 else continue
            removeIntersectionOperators(room, primaryIdx, rooms).forEach { op ->
                if (isVerifiedReady(op, operatorReadyAtMs, nowMs)) {
                    ready += normalizeOperatorName(op)
                }
            }
        }
        return ready.toList()
    }

    /** 先尝试清洗精确唯一命中，否则仅按归一化前缀规则唯一命中，且秒数必须为正。 */
    private fun findRestSeconds(operatorName: String, restMap: Map<String, Int>): Int? {
        val target = cleanName(operatorName)
        if (target.isEmpty()) return null
        val exact = restMap.entries.singleOrNull { cleanName(it.key) == target }
        if (exact != null) return exact.value.takeIf { it > 0 }
        return restMap.entries.singleOrNull { operatorNamesMatch(it.key, operatorName) }?.value?.takeIf { it > 0 }
    }

    /** 判断干员是否命中宿舍满心情名单（支持 OCR 脏前缀与 >=4 汉字截断）。 */
    private fun hasFullMoodMatch(operatorName: String, fullNames: Set<String>): Boolean {
        val cleaned = cleanName(operatorName)
        return cleaned in fullNames || fullNames.any { operatorNamesMatch(it, operatorName) }
    }

    /** 判断干员是否已确认入宿且预计回满时间戳唯一命中并已到期。 */
    private fun isVerifiedReady(
        operatorName: String,
        operatorReadyAtMs: Map<String, Long>,
        nowMs: Long,
    ): Boolean {
        if (operatorReadyAtMs.isEmpty()) return false
        val cleaned = cleanName(operatorName)
        val matched = operatorReadyAtMs.entries.singleOrNull { cleanName(it.key) == cleaned }
            ?: operatorReadyAtMs.entries.singleOrNull { operatorNamesMatch(it.key, operatorName) }
            ?: return false
        return matched.value > 0L && matched.value <= nowMs
    }
}
