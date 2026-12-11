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
 * 2. 支持 1~2 名基建干员 A → B 交替轮换并定位其所属设施回岗队列；
 * 3. 动态计算菲亚梅塔恢复后的下次触发时间，并避开次日定时换班前 10 分钟窗口。
 */
object RegularFiammettaPlanner {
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

    /** 清洗 OCR 识别出的干员名前缀杂字（如 C清流 → 清流）。 */
    fun normalizeOperatorName(raw: String, ownedNames: List<String>): String {
        val cleaned = RegularInfrastShiftPlanner.cleanName(raw)
        if (cleaned.isEmpty()) return ""
        if (cleaned in ownedNames) return cleaned
        val matched = ownedNames
            .filter { it.length >= 2 && cleaned.endsWith(it) && cleaned.length - it.length <= 2 }
            .maxByOrNull { it.length }
        return matched ?: cleaned
    }

    /** 按 A → B 交替选取本轮目标干员及下一轮游标。 */
    fun pickNextTarget(cfg: InfrastConfig, nextIndex: Int): Pair<String, Int>? {
        val targets = listOf(cfg.regularFiammettaTarget1, cfg.regularFiammettaTarget2)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (targets.isEmpty()) return null
        val safeIdx = ((nextIndex % targets.size) + targets.size) % targets.size
        val nextIdx = (safeIdx + 1) % targets.size
        return targets[safeIdx] to nextIdx
    }

    /** 根据选中干员定位其所属基建房间与优先回岗队列。 */
    fun resolveTargetRoomAndQueue(operatorName: String, teamSnap: InfrastTeamSnapshot): ShiftTarget? {
        val target = RegularInfrastShiftPlanner.cleanName(operatorName)
        if (target.isEmpty()) return null
        for (room in teamSnap.rooms) {
            val sel = teamSnap.selections[room.roomKey]
            val preferredTeam = sel?.primaryQueueIndex?.takeIf { it > 0 }
                ?.let { idx -> room.teams.firstOrNull { it.queueIndex == idx } }
            val matchedTeam = listOfNotNull(preferredTeam).plus(room.teams).firstOrNull { team ->
                team.operators.any { op -> matchesOperator(op, target) }
            } ?: continue
            val sec = RegularInfrastShiftPlanner.resolveSecondaryQueue(
                room,
                sel ?: InfrastRoomSelection(primaryQueueIndex = matchedTeam.queueIndex),
            )
            return ShiftTarget(room.roomKey, room.displayName, matchedTeam.queueIndex, sec)
        }
        return null
    }

    /** 去除识别前缀和空白后比对干员名称，避免格式差异漏配。 */
    private fun matchesOperator(rawOp: String, target: String): Boolean {
        val cleaned = RegularInfrastShiftPlanner.cleanName(rawOp)
        return cleaned == target || (target.length >= 2 && cleaned.endsWith(target) && cleaned.length - target.length <= 2)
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
