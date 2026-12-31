package com.aliothmoon.maameow.extension.regular

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 定期除草「基建定时换班」纯逻辑单元测试：
 * 覆盖去交集、木桶原理、控制中枢底线、宿舍空位分批与 24 小时制定点计算。
 */
class RegularInfrastShiftPlannerTest {
    private val controlRoom = InfrastRoomTeams(
        roomKey = "控制中枢#1",
        displayName = "控制中枢",
        teams = listOf(
            InfrastTeamRecord(1, listOf("三角初华", "若叶睦", "丰川祥子", "八幡海铃", "祐天寺若麦")),
            InfrastTeamRecord(2, listOf("麒麟R夜刀", "火龙S黑角", "八幡海铃", "维什戴尔", "阿斯卡纶")),
        ),
    )

    private val mfg1 = InfrastRoomTeams(
        roomKey = "制造站#1",
        displayName = "制造站 1",
        teams = listOf(
            InfrastTeamRecord(1, listOf("阿罗玛", "清流", "至简")),
            InfrastTeamRecord(2, listOf("史都华德", "斑点", "水月")),
        ),
    )

    private val mfg3 = InfrastRoomTeams(
        roomKey = "制造站#3",
        displayName = "制造站 3",
        teams = listOf(
            InfrastTeamRecord(1, listOf("地灵", "炎熔", "薄绿")),
            InfrastTeamRecord(2, listOf("火神", "泡泡", "贝娜")),
            InfrastTeamRecord(3, listOf("杰西卡", "白面鸮", "铅踝")),
        ),
    )

    @Test
    /** 共享干员不计入双方的实际换班人数。 */
    fun `removeIntersectionOperators excludes shared operator Yahata Umiri`() {
        val allRooms = listOf(controlRoom, mfg1)
        val effective = RegularInfrastShiftPlanner.removeIntersectionOperators(controlRoom, 1, allRooms)
        assertEquals(listOf("三角初华", "若叶睦", "丰川祥子", "祐天寺若麦"), effective)
    }

    @Test
    /** 换回时刻取最慢恢复干员并满足控制中枢下限。 */
    fun `computeShiftBackSchedule applies slowest operator and control center floor`() {
        val rooms = listOf(controlRoom, mfg1, mfg3)
        val selections = mapOf(
            "控制中枢#1" to InfrastRoomSelection(primaryQueueIndex = 1),
            "制造站#1" to InfrastRoomSelection(primaryQueueIndex = 1),
            "制造站#3" to InfrastRoomSelection(primaryQueueIndex = 1, secondaryQueueIndex = 3),
        )
        val restSeconds = mapOf(
            // 八幡海铃为交集干员，即使时间最长也不参与计算
            "八幡海铃" to 7200,
            "三角初华" to 3600,
            "若叶睦" to 1800,
            // 制造站1 早于控制中枢休满（应被推迟到 3600）
            "阿罗玛" to 1200,
            // 制造站3 晚于控制中枢休满（应独立在 5400 换回）
            "地灵" to 5400,
        )
        val now = 1_000_000L
        val schedule = RegularInfrastShiftPlanner.computeShiftBackSchedule(
            swappedRoomKeys = listOf("控制中枢#1", "制造站#1", "制造站#3"),
            rooms = rooms,
            selections = selections,
            dormRestSeconds = restSeconds,
            nowMs = now,
            dormFullOperators = setOf("丰川祥子", "祐天寺若麦", "清流", "至简", "炎熔", "薄绿"),
        )
        assertEquals(2, schedule.size)
        assertEquals(listOf("控制中枢#1", "制造站#1"), schedule[0].roomKeys)
        assertEquals(now + 3600 * 1000L + RegularWaitPolicy.BUFFER_MS, schedule[0].triggerAtMs)
        assertEquals(listOf("制造站#3"), schedule[1].roomKeys)
        assertEquals(now + 5400 * 1000L + RegularWaitPolicy.BUFFER_MS, schedule[1].triggerAtMs)
    }

    @Test
    /** 控制中枢优先，按宿舍剩余容量分批换下。 */
    fun `planShiftOutBatches prioritizes control center and splits over capacity`() {
        val rooms = listOf(mfg1, controlRoom, mfg3)
        val selections = mapOf(
            "控制中枢#1" to InfrastRoomSelection(primaryQueueIndex = 1),
            "制造站#1" to InfrastRoomSelection(primaryQueueIndex = 1),
            "制造站#3" to InfrastRoomSelection(primaryQueueIndex = 1, secondaryQueueIndex = 3),
        )
        // 控制中枢去交集后 4 人 + 制造站1 3 人 = 7 人，上限设为 7，则制造站3 顺延
        val plan = RegularInfrastShiftPlanner.planShiftOutBatches(rooms, selections, dormCapacity = 7)
        assertEquals(listOf("控制中枢#1", "制造站#1"), plan.batchTargets.map { it.roomKey })
        assertEquals(listOf("制造站#3"), plan.pendingRoomKeys)
    }

    @Test
    /** 每日时刻已过后顺延到下一日。 */
    fun `computeNextDailyTriggerMs rolls to next day when time has passed`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = LocalDateTime.of(2026, 12, 8, 10, 0).atZone(zone).toInstant().toEpochMilli()
        val sameDay = RegularInfrastShiftPlanner.computeNextDailyTriggerMs(14, 30, now, zone)
        val nextDay = RegularInfrastShiftPlanner.computeNextDailyTriggerMs(8, 0, now, zone)
        assertTrue(sameDay > now)
        assertEquals(
            LocalDateTime.of(2026, 12, 8, 14, 30).atZone(zone).toInstant().toEpochMilli(),
            sameDay,
        )
        assertEquals(
            LocalDateTime.of(2026, 12, 9, 8, 0).atZone(zone).toInstant().toEpochMilli(),
            nextDay,
        )
    }

    @Test
    /** 按唯一干员统计休息容量，排除交集避免重复扣减。 */
    fun `countSelectedRestingOperators deducts unique non-intersection operators`() {
        val rooms = listOf(controlRoom, mfg1, mfg3)
        // 控制中枢5人含交集1人=4人，制造站1=3人，合计7人
        val selections = mapOf(
            "控制中枢#1" to InfrastRoomSelection(primaryQueueIndex = 1),
            "制造站#1" to InfrastRoomSelection(primaryQueueIndex = 1),
        )
        assertEquals(7, RegularInfrastShiftPlanner.countSelectedRestingOperators(rooms, selections))
    }

    @Test
    /** 换回规划保留未勾选但需要补位的会客室。 */
    fun `computeShiftBackSchedule includes unselected fallback reception room`() {
        val reception = InfrastRoomTeams(
            roomKey = "会客室#1",
            displayName = "会客室",
            teams = listOf(
                InfrastTeamRecord(1, listOf("伊内丝", "伺夜")),
                InfrastTeamRecord(2, listOf("安洁莉娜")),
            ),
        )
        val schedule = RegularInfrastShiftPlanner.computeShiftBackSchedule(
            swappedRoomKeys = listOf("控制中枢#1", "会客室#1"),
            rooms = listOf(controlRoom, reception),
            selections = mapOf("控制中枢#1" to InfrastRoomSelection(primaryQueueIndex = 1)),
            dormRestSeconds = mapOf("三角初华" to 1800, "伊内丝" to 2400),
            nowMs = 1_000_000L,
            dormFullOperators = setOf("若叶睦", "丰川祥子", "祐天寺若麦", "伺夜"),
        )
        assertEquals(2, schedule.size)
        assertEquals(listOf("会客室#1"), schedule[1].roomKeys)
        assertEquals(1_000_000L + 2400 * 1000L + RegularWaitPolicy.BUFFER_MS, schedule[1].triggerAtMs)
    }
    /** 宿舍扫描成功时未出现在休息名单的干员按 0 秒就绪；仅扫描失败才重扫，模糊短名不误配。 */
    @Test fun `scan ok treats non resting operators as ready and scan fail rescans`() {
        val room = InfrastRoomTeams("会客室#1", "会客室", listOf(InfrastTeamRecord(1, listOf("夜刀", "伺夜"))))
        val ready = RegularInfrastShiftPlanner.computeShiftBackSchedule(listOf(room.roomKey), listOf(room),
            emptyMap(), emptyMap(), 1000L).single()
        assertEquals("SHIFT_BACK" to 121_000L, ready.actionType to ready.triggerAtMs)
        val noFalseMatch = RegularInfrastShiftPlanner.computeShiftBackSchedule(listOf(room.roomKey), listOf(room),
            emptyMap(), mapOf("麒麟R夜刀" to 600), 1000L).single()
        assertEquals("SHIFT_BACK" to 121_000L, noFalseMatch.actionType to noFalseMatch.triggerAtMs)
        val invalid = RegularInfrastShiftPlanner.computeShiftBackSchedule(listOf(room.roomKey), listOf(room),
            emptyMap(), emptyMap(), 1000L, dormScanOk = false).single()
        assertEquals("SHIFT_BACK_RESCAN" to 1_801_000L, invalid.actionType to invalid.triggerAtMs)
        val mixed = RegularInfrastShiftPlanner.computeShiftBackSchedule(listOf(room.roomKey), listOf(room),
            emptyMap(), mapOf("夜刀" to 600), 1000L).single()
        assertEquals(721_000L, mixed.triggerAtMs)
    }

    /** 控制中枢仍在休息或扫描失败时，其他已就绪房间仍不能越过底线。 */
    @Test fun `resting or unscanned control center blocks otherwise ready rooms`() {
        val rooms = listOf(controlRoom, mfg1)
        val sels = rooms.associate { it.roomKey to InfrastRoomSelection(1) }
        val scanFail = RegularInfrastShiftPlanner.computeShiftBackSchedule(rooms.map { it.roomKey }, rooms,
            sels, emptyMap(), 0L, dormScanOk = false)
        assertEquals(listOf("SHIFT_BACK_RESCAN"), scanFail.map { it.actionType })
        assertEquals(rooms.map { it.roomKey }, scanFail.single().roomKeys)
        val resting = RegularInfrastShiftPlanner.computeShiftBackSchedule(rooms.map { it.roomKey }, rooms,
            sels, mapOf("三角初华" to 900), 0L, dormScanOk = true)
        assertEquals(listOf("SHIFT_BACK"), resting.map { it.actionType })
        assertEquals(rooms.map { it.roomKey }, resting.single().roomKeys)
        assertEquals(900 * 1000L + RegularWaitPolicy.BUFFER_MS, resting.single().triggerAtMs)
    }

    /** OCR 脏前缀与 >=4 汉字截断可匹配，短名 夜刀 与异格本体 安洁莉娜 绝不误配。 */
    @Test fun `operatorNamesMatch handles ocr noise and prevents short-name false match`() {
        assertTrue(RegularInfrastShiftPlanner.operatorNamesMatch("L至简", "至简"))
        assertTrue(RegularInfrastShiftPlanner.operatorNamesMatch("1苍苔", "苍苔"))
        assertTrue(RegularInfrastShiftPlanner.operatorNamesMatch("ESISL月见夜", "月见夜"))
        assertTrue(RegularInfrastShiftPlanner.operatorNamesMatch("承曦格雷", "承曦格雷伊"))
        assertTrue(RegularInfrastShiftPlanner.operatorNamesMatch("予愿安洁莉娜", "予愿安洁末"))
        assertTrue(RegularInfrastShiftPlanner.operatorNamesMatch("泰拉大陆调查团", "泰拉大陆训"))
        assertEquals(false, RegularInfrastShiftPlanner.operatorNamesMatch("夜刀", "麒麟R夜刀"))
        assertEquals(false, RegularInfrastShiftPlanner.operatorNamesMatch("安洁莉娜", "予愿安洁莉娜"))
        assertEquals("THRM-EX", RegularInfrastShiftPlanner.normalizeOperatorName("THRM-EX"))
        assertEquals("12F", RegularInfrastShiftPlanner.normalizeOperatorName("12F"))
    }

    /** K60 真实队伍识别 8 处异常干员名对照干员表可全部唯一还原，且短名不误配异格。 */
    @Test fun `resolveCanonicalOperatorName cleans K60 real scanned names`() {
        val known = setOf("至简", "苍苔", "月见夜", "夜刀", "麒麟R夜刀", "梓兰", "玫兰莎", "安洁莉娜", "予愿安洁莉娜", "泰拉大陆调查团")
        assertEquals("至简", RegularInfrastShiftPlanner.resolveCanonicalOperatorName("L至简", known))
        assertEquals("苍苔", RegularInfrastShiftPlanner.resolveCanonicalOperatorName("1苍苔", known))
        assertEquals("月见夜", RegularInfrastShiftPlanner.resolveCanonicalOperatorName("ESISL月见夜", known))
        assertEquals("夜刀", RegularInfrastShiftPlanner.resolveCanonicalOperatorName("JESISLA夜刀", known))
        assertEquals("梓兰", RegularInfrastShiftPlanner.resolveCanonicalOperatorName("JESISLA梓兰", known))
        assertEquals("玫兰莎", RegularInfrastShiftPlanner.resolveCanonicalOperatorName("ESIS玫兰莎", known))
        assertEquals("予愿安洁莉娜", RegularInfrastShiftPlanner.resolveCanonicalOperatorName("愿安洁莉娜", known))
        assertEquals("泰拉大陆调查团", RegularInfrastShiftPlanner.resolveCanonicalOperatorName("拉大陆调查团", known))
        assertEquals("安洁莉娜", RegularInfrastShiftPlanner.resolveCanonicalOperatorName("安洁莉娜", known))
    }

    /** 扫描成功且部分队友已离宿、另一房间仍在休息（含 OCR 噪声名）时，不产生待核实重扫。 */
    @Test fun `evicted ready team schedules shift back without rescan loop`() {
        val trade3 = InfrastRoomTeams(
            roomKey = "贸易站#3",
            displayName = "贸易站 3",
            teams = listOf(InfrastTeamRecord(2, listOf("古米", "ESISL月见夜", "空爆"))),
        )
        val rooms = listOf(mfg1, trade3)
        val sels = mapOf(
            "制造站#1" to InfrastRoomSelection(primaryQueueIndex = 1),
            "贸易站#3" to InfrastRoomSelection(primaryQueueIndex = 2),
        )
        val now = 10_000L
        val items = RegularInfrastShiftPlanner.computeShiftBackSchedule(
            swappedRoomKeys = listOf("制造站#1", "贸易站#3"),
            rooms = rooms,
            selections = sels,
            dormRestSeconds = mapOf("月见夜" to 6904),
            nowMs = now,
            dormScanOk = true,
        )
        assertTrue(items.none { it.actionType == "SHIFT_BACK_RESCAN" })
        assertEquals(2, items.size)
        assertEquals(listOf("制造站#1"), items[0].roomKeys)
        assertEquals(now + RegularWaitPolicy.BUFFER_MS, items[0].triggerAtMs)
        assertEquals(listOf("贸易站#3"), items[1].roomKeys)
        assertEquals(now + 6904 * 1000L + RegularWaitPolicy.BUFFER_MS, items[1].triggerAtMs)
    }

}
