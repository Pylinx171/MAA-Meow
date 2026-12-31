package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.repository.OperBoxSnapshot
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * 定期除草「菲亚换心情」纯确定性排班与调度计算器：
 * 1. 基于干员箱（OperBox）判断玩家是否拥有菲亚梅塔并清洗基建 OCR 干员名；
 * 2. 支持 1~4 名基建干员依次轮换并定位其所属设施回岗队列；
 * 3. 动态计算菲亚梅塔恢复后的下次触发时间，并避开次日定时换班前 10 分钟窗口。
 */
object RegularFiammettaPlanner {
    // 数值越大归属优先级越高，统一用于房间与队友匹配。
    private const val PRIORITY_PRIMARY = 3
    private const val PRIORITY_CANDIDATE = 2
    private const val PRIORITY_SECONDARY = 1
    private const val FIAMMETTA_NAME = "菲亚梅塔"
    private const val FIAMMETTA_ID = "char_300_phenxi"
    private const val SHIFT_AVOID_BUFFER_MS = 10 * 60_000L
    private const val FALLBACK_SHIFT_DURATION_MS = 3 * 3600_000L + 30 * 60_000L
    private const val RETRY_SECONDS = 30 * 60

    /** 判断当前存档是否已拥有菲亚梅塔。 */
    fun hasFiammetta(operBox: OperBoxSnapshot): Boolean =
        operBox.owned.any { it.name == FIAMMETTA_NAME || it.id == FIAMMETTA_ID }

    /** 提取「队伍识别」中的全部基建在用干员并结合干员箱去噪（排除菲亚梅塔自身）。 */
    fun extractBaseOperators(teamSnap: InfrastTeamSnapshot, operBox: OperBoxSnapshot): List<String> {
        val ownedNames = operBox.owned.map { it.name.trim() }.filter { it.isNotEmpty() }.distinct()
        val result = linkedSetOf<String>()
        for (room in teamSnap.rooms) {
            for (team in room.teams) {
                for (raw in team.operators) {
                    val normalized = normalizeOperatorName(raw, ownedNames)
                    if (normalized.isNotEmpty() && normalized != FIAMMETTA_NAME) {
                        result += normalized
                    }
                }
            }
        }
        return result.sorted()
    }

    /** 清洗 OCR 识别出的干员名前缀杂字与超长名截字（如 ESISL月见夜 → 月见夜、愿安洁莉娜 → 予愿安洁莉娜）。 */
    fun normalizeOperatorName(raw: String, ownedNames: List<String>): String {
        val canonical = RegularInfrastShiftPlanner.resolveCanonicalOperatorName(raw, ownedNames)
        if (canonical.isEmpty() || canonical in ownedNames) return canonical
        val matched = ownedNames
            .filter { it.length >= 2 && canonical.endsWith(it) && canonical.length - it.length <= 2 }
            .maxByOrNull { it.length }
        return matched ?: canonical
    }

    /** 清理四个槽位并保持配置顺序去重。 */
    fun configuredTargets(cfg: InfrastConfig): List<String> =
        listOf(cfg.regularFiammettaTarget1, cfg.regularFiammettaTarget2,
            cfg.regularFiammettaTarget3, cfg.regularFiammettaTarget4)
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** 从当前游标开始循环列出全部候选，供核心逐个尝试。 */
    fun orderedCandidates(cfg: InfrastConfig, nextIndex: Int): List<String> {
        val targets = configuredTargets(cfg)
        if (targets.isEmpty()) return emptyList()
        val safeIdx = ((nextIndex % targets.size) + targets.size) % targets.size
        return targets.drop(safeIdx) + targets.take(safeIdx)
    }

    /** 按配置顺序选取本轮目标及下一轮游标。 */
    fun pickNextTarget(cfg: InfrastConfig, nextIndex: Int): Pair<String, Int>? {
        val targets = configuredTargets(cfg)
        if (targets.isEmpty()) return null
        val safeIdx = ((nextIndex % targets.size) + targets.size) % targets.size
        return targets[safeIdx] to (safeIdx + 1) % targets.size
    }

    /** 按实际成功干员推进游标，跳过休息候选时也不会重复成功目标。 */
    fun advanceIndexAfterSwap(cfg: InfrastConfig, swappedOperator: String, fallbackNextIndex: Int): Int {
        val targets = configuredTargets(cfg)
        val cleaned = RegularInfrastShiftPlanner.cleanName(swappedOperator)
        val idx = targets.indexOfFirst { it == cleaned || matchesOperator(cleaned, it) }
        return if (idx >= 0) (idx + 1) % targets.size
        else pickNextTarget(cfg, fallbackNextIndex)?.second ?: fallbackNextIndex
    }

    /** 根据选中干员定位其所属基建房间与优先回岗队列。 */
    fun resolveTargetRoomAndQueue(operatorName: String, teamSnap: InfrastTeamSnapshot): ShiftTarget? {
        val (room, team) = findMatchedRoomAndTeam(operatorName, teamSnap) ?: return null
        val sel = teamSnap.selections[room.roomKey] ?: InfrastRoomSelection(primaryQueueIndex = team.queueIndex)
        val sec = RegularInfrastShiftPlanner.resolveSecondaryQueue(room, sel)
        // 二队目标会成为本次协议主队，源队列回退到原主队，避免同号导致 Core 拒收。
        val sourceQueue = if (sec == team.queueIndex) {
            sel.primaryQueueIndex.takeIf { it != team.queueIndex } ?: 0
        } else sec
        return ShiftTarget(room.roomKey, room.displayName, team.queueIndex, sourceQueue)
    }

    /** 返回同一优先队列的队友，用于宿舍休息阻挡判断，排除目标自身。 */
    fun resolveTargetTeamOperators(operatorName: String, teamSnap: InfrastTeamSnapshot): List<String> {
        val team = findMatchedRoomAndTeam(operatorName, teamSnap)?.second ?: return emptyList()
        val target = RegularInfrastShiftPlanner.cleanName(operatorName)
        return team.operators.map(RegularInfrastShiftPlanner::cleanName)
            .filter { it.isNotEmpty() && !matchesOperator(it, target) }.distinct()
    }

    /** 二队回岗前保护同房间已勾选的一队或候选队；目标自身为主力时不拦截。 */
    fun resolveProtectQueue(operatorName: String, teamSnap: InfrastTeamSnapshot): Int {
        val (room, team) = findMatchedRoomAndTeam(operatorName, teamSnap) ?: return 0
        val roomPrimary = teamSnap.selections[room.roomKey]?.primaryQueueIndex ?: 0
        return if (roomPrimary > 0 && team.queueIndex != roomPrimary) roomPrimary else 0
    }

    /** 全局按一队、候选队、二队归属；同级保持房间顺序并优先检查选中主队。 */
    private fun findMatchedRoomAndTeam(
        operatorName: String, teamSnap: InfrastTeamSnapshot,
    ): Pair<InfrastRoomTeams, InfrastTeamRecord>? {
        val target = RegularInfrastShiftPlanner.cleanName(operatorName)
        if (target.isEmpty()) return null
        val partition = RegularInfrastShiftPlanner.partitionPrimaryAndCandidateRooms(
            teamSnap.rooms, teamSnap.selections, teamSnap.selectionOrder, teamSnap.dormCapacity,
        )
        var best: Pair<InfrastRoomTeams, InfrastTeamRecord>? = null
        var bestPriority = 0
        for (room in teamSnap.rooms) {
            val preferred = teamSnap.selections[room.roomKey]?.primaryQueueIndex
            for (team in room.teams.sortedBy { if (it.queueIndex == preferred) 0 else 1 }) {
                if (team.operators.none { op -> matchesOperator(op, target) }) continue
                val priority = queuePriority(room.roomKey, team.queueIndex, teamSnap, partition)
                if (priority > bestPriority) {
                    best = room to team
                    bestPriority = priority
                }
            }
        }
        return best
    }

    /** 复用换班分区定义优先级，缺失分区时仍保护已勾选的主队。 */
    private fun queuePriority(
        roomKey: String, queueIndex: Int, teamSnap: InfrastTeamSnapshot, partition: PrimaryCandidatePartition,
    ): Int {
        val primaryIdx = teamSnap.selections[roomKey]?.primaryQueueIndex ?: 0
        if (primaryIdx > 0 && queueIndex == primaryIdx) {
            return when (roomKey) {
                in partition.primaryRoomKeys -> PRIORITY_PRIMARY
                in partition.candidateRoomKeys -> PRIORITY_CANDIDATE
                else -> PRIORITY_PRIMARY
            }
        }
        return PRIORITY_SECONDARY
    }

    /** 复用换班统一干员名匹配，并兼容最多两字符前缀杂字，避免格式差异漏配。 */
    private fun matchesOperator(rawOp: String, target: String): Boolean {
        if (RegularInfrastShiftPlanner.operatorNamesMatch(rawOp, target)) return true
        val cleaned = RegularInfrastShiftPlanner.cleanName(rawOp)
        return target.length >= 2 && cleaned.endsWith(target) && cleaned.length - target.length <= 2
    }

    /**
     * 计算下次「菲亚换心情」触发时间戳：
     * - 开启「定时换班」时，仅当恢复完成时间 < 次日换班时间 - 10 分钟才调度；
     * - 否则返回 null（挂起等待次日全部一队换回完成后再执行）。
     */
    fun computeNextFiammettaTriggerMs(
        nowMs: Long,
        restSeconds: Int,
        cfg: InfrastConfig,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        val effectiveSec = if (restSeconds > 0) restSeconds else RETRY_SECONDS
        val candidateMs = RegularWaitPolicy.computeTriggerAtMs(nowMs, effectiveSec)
        if (!cfg.regularShiftEnabled) return candidateMs
        val nextShiftOutMs = RegularInfrastShiftPlanner.computeNextDailyTriggerMs(
            cfg.regularShiftHour,
            cfg.regularShiftMinute,
            nowMs,
            zoneId,
        )
        return if (candidateMs < nextShiftOutMs - SHIFT_AVOID_BUFFER_MS) candidateMs else null
    }

    /** 冷启动优先复用真实恢复时刻，并保留下一次换班前的避让规则。 */
    fun restoredTriggerMs(cfg: InfrastConfig, snap: InfrastTeamSnapshot, nowMs: Long): Long? =
        if (snap.fiammettaRecoverAtMs > nowMs) {
            computeNextFiammettaTriggerMs(nowMs, ((snap.fiammettaRecoverAtMs - nowMs + 999) / 1000).toInt(), cfg)
        } else computeFallbackAfterShiftMs(cfg, snap.hasShiftedOutToday(nowMs), nowMs)

    /** 结合今日是否已换班与换班时间 + 3.5h 窗口，计算菲亚换心情入口触发时刻。 */
    fun computeFallbackAfterShiftMs(
        cfg: InfrastConfig,
        hasShiftedOutToday: Boolean = false,
        nowMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long {
        if (!cfg.regularShiftEnabled) return nowMs + 60_000L
        val nextShiftMs = RegularInfrastShiftPlanner.computeNextDailyTriggerMs(
            cfg.regularShiftHour,
            cfg.regularShiftMinute,
            nowMs,
            zoneId,
        )
        val prevWindowEndMs = Instant.ofEpochMilli(nextShiftMs).atZone(zoneId)
            .minusDays(1).toInstant().toEpochMilli() + FALLBACK_SHIFT_DURATION_MS
        return when {
            hasShiftedOutToday && nowMs < prevWindowEndMs -> prevWindowEndMs
            nowMs + 60_000L < nextShiftMs - SHIFT_AVOID_BUFFER_MS -> nowMs + 60_000L
            else -> nextShiftMs + FALLBACK_SHIFT_DURATION_MS
        }
    }

    /** 配对已完成后的独立回岗倒计时；不受下一名目标或菲亚冷却影响。 */
    fun buildReapplyItem(nowMs: Long, delayMs: Long = 120_000L): RegularCountdownItem =
        RegularCountdownItem("INFRAST_FIAMMETTA_REAPPLY", RegularCountdownModule.INFRAST, 99,
            triggerAtMs = nowMs + delayMs, recordedAtMs = nowMs,
            actionType = "FIAMMETTA_REAPPLY", label = "菲亚目标待回岗")

    /** 构建写入 [RegularCountdownStore] 的菲亚换心情倒计时条目。 */
    fun buildCountdownItem(triggerAtMs: Long, nowMs: Long, targetName: String): RegularCountdownItem =
        RegularCountdownItem(
            id = "INFRAST_FIAMMETTA_SWAP",
            module = RegularCountdownModule.INFRAST,
            slotIndex = 99,
            triggerAtMs = triggerAtMs,
            recordedAtMs = nowMs,
            actionType = "FIAMMETTA_SWAP",
            label = "菲亚换心情($targetName)",
        )
}
