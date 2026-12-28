package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.model.toolbox.OperBoxOperator
import com.aliothmoon.maameow.data.repository.OperBoxSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 定期除草「菲亚换心情」纯逻辑单元测试：
 * 覆盖持有判定、OCR 前缀清洗、A→B 交替、设施回岗定位与次日换班 10 分钟避让窗。
 */
class RegularFiammettaPlannerTest {
    private fun op(id: String, name: String) = OperBoxOperator(
        id = id,
        name = name,
        rarity = 6,
        elite = 2,
        level = 60,
        potential = 1,
        own = true,
    )

    private val operBoxWithFiammetta = OperBoxSnapshot(
        owned = listOf(
            op("char_300_phenxi", "菲亚梅塔"),
            op("char_102_texas", "德克萨斯"),
            op("char_4019_ncdeer", "九色鹿"),
            op("char_4066_highmo", "海沫"),
        ),
        syncTimeMillis = 1_000L,
    )

    private val teamSnap = InfrastTeamSnapshot(
        dormCount = 4,
        dormCapacity = 20,
        rooms = listOf(
            InfrastRoomTeams(
                roomKey = "贸易站#1",
                displayName = "贸易站 1",
                teams = listOf(
                    InfrastTeamRecord(1, listOf("C德克萨斯", "但书")),
                    InfrastTeamRecord(2, listOf("海沫")),
                ),
            ),
            InfrastRoomTeams(
                roomKey = "加工站#1",
                displayName = "加工站",
                teams = listOf(
                    InfrastTeamRecord(1, listOf("菲亚梅塔", "J九色鹿")),
                ),
            ),
        ),
        selections = mapOf(
            "贸易站#1" to InfrastRoomSelection(primaryQueueIndex = 1),
        ),
    )

    @Test
    /** 仅从已采集干员箱判断是否拥有菲亚梅塔。 */
    fun `hasFiammetta detects ownership from OperBox`() {
        assertTrue(RegularFiammettaPlanner.hasFiammetta(operBoxWithFiammetta))
        assertFalse(RegularFiammettaPlanner.hasFiammetta(OperBoxSnapshot()))
    }

    @Test
    /** 清理识别前缀并排除菲亚梅塔，保留可配对干员。 */
    fun `extractBaseOperators cleans OCR prefix noise and excludes Fiammetta`() {
        val ops = RegularFiammettaPlanner.extractBaseOperators(teamSnap, operBoxWithFiammetta)
        assertTrue("德克萨斯" in ops)
        assertTrue("九色鹿" in ops)
        assertTrue("海沫" in ops)
        assertFalse("菲亚梅塔" in ops)
    }

    @Test
    /** 按配对索引轮换目标并解析其真实所在房间。 */
    fun `pickNextTarget alternates A and B and resolves target room`() {
        val cfg = InfrastConfig(
            regularFiammettaEnabled = true,
            regularFiammettaTarget1 = "德克萨斯",
            regularFiammettaTarget2 = "九色鹿",
        )
        val first = RegularFiammettaPlanner.pickNextTarget(cfg, 0)!!
        assertEquals("德克萨斯", first.first)
        assertEquals(1, first.second)
        val second = RegularFiammettaPlanner.pickNextTarget(cfg, first.second)!!
        assertEquals("九色鹿", second.first)
        assertEquals(0, second.second)

        val room = RegularFiammettaPlanner.resolveTargetRoomAndQueue("德克萨斯", teamSnap)!!
        assertEquals("贸易站#1", room.roomKey)
        assertEquals(1, room.primaryQueue)
    }

    @Test
    /** 二队目标回岗时以原主队作为源队列，主队目标仍沿用原二队。 */
    fun secondaryTargetUsesOriginalPrimaryAsSourceQueue() {
        val snap = teamSnap.copy(selections = mapOf("贸易站#1" to InfrastRoomSelection(1, 2)))
        val secondary = RegularFiammettaPlanner.resolveTargetRoomAndQueue("海沫", snap)!!
        assertEquals("贸易站#1", secondary.roomKey)
        assertEquals(2, secondary.primaryQueue)
        assertEquals(1, secondary.secondaryQueue)
        val primary = RegularFiammettaPlanner.resolveTargetRoomAndQueue("德克萨斯", snap)!!
        assertEquals(1, primary.primaryQueue)
        assertEquals(2, primary.secondaryQueue)
    }

    @Test
    /** 恢复时刻接近换班时顺延，避免短时间内冲突。 */
    fun `computeNextFiammettaTriggerMs avoids next shift within 10 minutes`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = LocalDateTime.of(2026, 12, 8, 12, 0).atZone(zone).toInstant().toEpochMilli()
        val cfg = InfrastConfig(
            regularShiftEnabled = true,
            regularShiftHour = 15,
            regularShiftMinute = 0,
        )
        // 2h 后恢复 = 14:02（含2m缓冲），早于 14:50，允许触发
        val okTrigger = RegularFiammettaPlanner.computeNextFiammettaTriggerMs(now, 2 * 3600, cfg, zone)
        assertEquals(now + 2 * 3600_000L + RegularWaitPolicy.BUFFER_MS, okTrigger)

        // 2h55m 后恢复 = 14:57，落入 15:00 前 10 分钟避让窗，挂起等换回后
        val deferred = RegularFiammettaPlanner.computeNextFiammettaTriggerMs(now, 2 * 3600 + 55 * 60, cfg, zone)
        assertNull(deferred)

        // 未开启定时换班时独立循环不受避让窗限制
        val standalone = RegularFiammettaPlanner.computeNextFiammettaTriggerMs(
            now,
            2 * 3600 + 55 * 60,
            cfg.copy(regularShiftEnabled = false),
            zone,
        )
        assertEquals(now + (2 * 3600 + 55 * 60) * 1000L + RegularWaitPolicy.BUFFER_MS, standalone)
    }

    @Test
    /** 04:00 切换换班所属游戏日。 */
    fun `hasShiftedOutToday resets at 04_00 game day boundary`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val shiftAt1500 = LocalDateTime.of(2026, 12, 8, 15, 0).atZone(zone).toInstant().toEpochMilli()
        val snap = InfrastTeamSnapshot(
            lastShiftOutGameDay = RegularInfrastShiftPlanner.currentGameDay(shiftAt1500, zone),
        )
        val at0359NextDay = LocalDateTime.of(2026, 12, 9, 3, 59).atZone(zone).toInstant().toEpochMilli()
        val at0400NextDay = LocalDateTime.of(2026, 12, 9, 4, 0).atZone(zone).toInstant().toEpochMilli()
        assertTrue(snap.hasShiftedOutToday(at0359NextDay, zone))
        assertFalse(snap.hasShiftedOutToday(at0400NextDay, zone))
    }

    @Test
    /** 当日已换班时按恢复窗口重新安排菲亚梅塔。 */
    fun `computeFallbackAfterShiftMs uses 3_5h window when shifted out today`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val cfg = InfrastConfig(regularShiftEnabled = true, regularShiftHour = 15, regularShiftMinute = 0)
        val at0030 = LocalDateTime.of(2026, 12, 9, 0, 30).atZone(zone).toInstant().toEpochMilli()
        val at1455 = LocalDateTime.of(2026, 12, 8, 14, 55).atZone(zone).toInstant().toEpochMilli()
        val at1600 = LocalDateTime.of(2026, 12, 8, 16, 0).atZone(zone).toInstant().toEpochMilli()
        val at1830 = LocalDateTime.of(2026, 12, 8, 18, 30).atZone(zone).toInstant().toEpochMilli()
        val at1900 = LocalDateTime.of(2026, 12, 8, 19, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(at0030 + 60_000L, RegularFiammettaPlanner.computeFallbackAfterShiftMs(cfg, false, at0030, zone))
        assertEquals(at0030 + 60_000L, RegularFiammettaPlanner.computeFallbackAfterShiftMs(cfg, true, at0030, zone))
        assertEquals(at1830, RegularFiammettaPlanner.computeFallbackAfterShiftMs(cfg, false, at1455, zone))
        assertEquals(at1830, RegularFiammettaPlanner.computeFallbackAfterShiftMs(cfg, true, at1600, zone))
        assertEquals(at1600 + 60_000L, RegularFiammettaPlanner.computeFallbackAfterShiftMs(cfg, false, at1600, zone))
        assertEquals(at1900 + 60_000L, RegularFiammettaPlanner.computeFallbackAfterShiftMs(cfg, true, at1900, zone))
    }

    @Test
    /** 合并本轮换下、既有待换回及仍休息的房间。 */
    fun `collectPendingShiftBackRooms merges swapped existing and resting rooms`() {
        val rooms = listOf(
            InfrastRoomTeams("控制中枢#1", "控制中枢", listOf(InfrastTeamRecord(1, listOf("阿米娅")), InfrastTeamRecord(2, listOf("凯尔希")))),
            InfrastRoomTeams("贸易站#1", "贸易站 1", listOf(InfrastTeamRecord(1, listOf("德克萨斯")), InfrastTeamRecord(2, listOf("海沫")))),
            InfrastRoomTeams("会客室#1", "会客室", listOf(InfrastTeamRecord(1, listOf("陈")), InfrastTeamRecord(2, listOf("红")))),
        )
        val selections = mapOf(
            "控制中枢#1" to InfrastRoomSelection(1, 2),
            "贸易站#1" to InfrastRoomSelection(1, 2),
        )
        val merged = RegularInfrastShiftPlanner.collectPendingShiftBackRooms(
            swappedRoomKeys = listOf("会客室#1"),
            existingPending = listOf("控制中枢#1"),
            rooms = rooms,
            selections = selections,
            dormRestSeconds = mapOf("德克萨斯" to 1200),
        )
        assertEquals(listOf("会客室#1", "控制中枢#1", "贸易站#1"), merged)
    }

    @Test
    /** 二队候选排除主力与无可换队伍的房间。 */
    fun `collectSecondaryShiftRooms excludes primary and single-team rooms`() {
        val rooms = listOf(
            InfrastRoomTeams("控制中枢#1", "控制中枢", listOf(InfrastTeamRecord(1, listOf("阿米娅")), InfrastTeamRecord(2, listOf("凯尔希")))),
            InfrastRoomTeams("制造站#1", "制造站 1", listOf(InfrastTeamRecord(1, listOf("白面鸮")), InfrastTeamRecord(2, listOf("清流")))),
            InfrastRoomTeams("制造站#2", "制造站 2", listOf(InfrastTeamRecord(1, listOf("红云")))),
        )
        val selections = mapOf("控制中枢#1" to InfrastRoomSelection(1, 2))
        val secondary = RegularInfrastShiftPlanner.collectSecondaryShiftRooms(rooms, selections)
        assertEquals(listOf("制造站#1"), secondary.map { it.roomKey })
    }

    @Test
    /** 解析设施编号与主队名单，缺配置时保守返回空。 */
    fun `resolveDroneTarget parses facility index and primary ops`() {
        val rooms = listOf(
            InfrastRoomTeams("贸易站#2", "贸易站 2", listOf(InfrastTeamRecord(1, listOf("但 书", "龙舌兰", "巫恋")))),
        )
        val selections = mapOf("贸易站#2" to InfrastRoomSelection(1, 0))
        val primaryTarget = RegularInfrastShiftPlanner.resolveDroneTarget("贸易站#2", rooms, selections, true)
        assertEquals(RegularInfrastShiftPlanner.DroneAssistTarget("Trade", 1, listOf("但书", "龙舌兰", "巫恋")), primaryTarget)
        assertNull(RegularInfrastShiftPlanner.resolveDroneTarget("贸易站#2", rooms, emptyMap(), true))
        assertEquals(
            RegularInfrastShiftPlanner.DroneAssistTarget("Trade", 1, emptyList()),
            RegularInfrastShiftPlanner.resolveDroneTarget("贸易站#2", rooms, emptyMap(), false),
        )
    }

    @Test
    /** 只将两分钟窗口内的有效倒计时判定为临近任务。 */
    fun `isAnyRegularCountdownWithin checks 2-minute imminent window`() {
        val now = 1_000_000L
        val at1m59s = RegularCountdownItem("A", RegularCountdownModule.INFRAST, 0, triggerAtMs = now + 119_000L, recordedAtMs = now)
        val at2m01s = RegularCountdownItem("B", RegularCountdownModule.RECRUIT, 1, triggerAtMs = now + 121_000L, recordedAtMs = now)
        assertFalse(isAnyRegularCountdownWithin(emptyList(), 2 * 60_000L, now))
        assertFalse(isAnyRegularCountdownWithin(listOf(at2m01s), 2 * 60_000L, now))
        assertTrue(isAnyRegularCountdownWithin(listOf(at2m01s, at1m59s), 2 * 60_000L, now))
    }

    @Test
    /** 已过交流时刻时安排下一次日历日触发。 */
    fun `buildClueExchangeItem schedules next day after trigger`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val cfg = InfrastConfig(regularClueReciprocityEnabled = true, regularClueExchangeHour = 8, regularClueExchangeMinute = 0)
        val at0800 = LocalDateTime.of(2026, 12, 8, 8, 0).atZone(zone).toInstant().toEpochMilli()
        val item = RegularInfrastShiftPlanner.buildClueExchangeItem(cfg, at0800, baseNowMs = at0800 + 60_000L)
        assertEquals("CLUE_EXCHANGE", item.actionType)
        assertTrue(item.triggerAtMs > at0800)

    }

    @Test
    /** 验证倒计时过滤、四公招栏位映射及基建分组的纯数据结果。 */
    fun `home dashboard filters upcoming 30m, recruit 4 slots, and infrast 5 groups`() {
        val now = 10_000_000L
        val duePaused = RegularCountdownItem("R0", RegularCountdownModule.RECRUIT, 0, starLevel = 4, triggerAtMs = now - 5_000L, recordedAtMs = now)
        val in15m = RegularCountdownItem("H", RegularCountdownModule.INFRAST, 0, triggerAtMs = now + 15 * 60_000L, recordedAtMs = now, actionType = "HARVEST")
        val in45m = RegularCountdownItem("R2", RegularCountdownModule.RECRUIT, 2, starLevel = 5, triggerAtMs = now + 45 * 60_000L, recordedAtMs = now)
        val secondary = RegularCountdownItem("S2", RegularCountdownModule.INFRAST, 0, triggerAtMs = now + 25 * 60_000L, recordedAtMs = now, actionType = "SECONDARY_SHIFT")
        val items = listOf(in45m, secondary, in15m, duePaused)

        val upcoming = upcomingCountdownsWithin(items, now)
        assertEquals(listOf("R0", "H", "S2"), upcoming.map { it.id })

        val slots = mapRecruitSlotCountdowns(items)
        assertEquals(4, slots.size)
        assertEquals("R0", slots[0]?.id)
        assertNull(slots[1])
        assertEquals("R2", slots[2]?.id)
        assertNull(slots[3])

        val groups = groupInfrastCountdowns(items)
        assertEquals(listOf("H"), groups.harvest.map { it.id })
        assertEquals(listOf("S2"), groups.secondaryShift.map { it.id })
        assertTrue(groups.clue.isEmpty())
    }


    /** 四槽清理、负游标轮转与级联成功后的游标均只依赖配置。 */
    @Test fun fourSlotsRotateAndAdvanceAfterSkippedTarget() {
        val cfg = InfrastConfig(regularFiammettaTarget1 = " 德克萨斯 ", regularFiammettaTarget2 = "九色鹿",
            regularFiammettaTarget3 = "海沫", regularFiammettaTarget4 = "但书")
        for (count in 1..4) {
            val partial = cfg.copy(regularFiammettaTarget2 = if (count >= 2) "九色鹿" else " ",
                regularFiammettaTarget3 = if (count >= 3) "海沫" else "", regularFiammettaTarget4 = if (count == 4) "但书" else "德克萨斯")
            assertEquals(count, RegularFiammettaPlanner.configuredTargets(partial).size)
        }
        assertEquals(listOf("但书", "德克萨斯", "九色鹿", "海沫"), RegularFiammettaPlanner.orderedCandidates(cfg, -1))
        assertEquals(2, RegularFiammettaPlanner.advanceIndexAfterSwap(cfg, "C九色鹿", 0))
        assertEquals(1, RegularFiammettaPlanner.advanceIndexAfterSwap(cfg, "未知", 0))
        assertEquals(0, RegularFiammettaPlanner.advanceIndexAfterSwap(cfg, "但书", 1))
        assertTrue(RegularFiammettaPlanner.orderedCandidates(InfrastConfig(), 3).isEmpty())
        assertEquals(7, RegularFiammettaPlanner.advanceIndexAfterSwap(InfrastConfig(), "未知", 7))
        assertEquals(listOf("但书"), RegularFiammettaPlanner.resolveTargetTeamOperators("德克萨斯", teamSnap))
        assertTrue(RegularFiammettaPlanner.resolveTargetTeamOperators("未知", teamSnap).isEmpty())
    }

    /** 二队保护同房间主力；跨房间复用按一队、候选队、二队择优归属。 */
    @Test fun queuePriorityProtectsPrimaryAndCandidateTeams() {
        val rooms = listOf(
            InfrastRoomTeams("贸易站#1", "贸易站 1", listOf(
                InfrastTeamRecord(1, listOf("阿米娅", "陈", "星熊", "煌", "推进之王")),
                InfrastTeamRecord(2, listOf("德克萨斯", "海沫")),
            )),
            InfrastRoomTeams("贸易站#2", "贸易站 2", listOf(
                InfrastTeamRecord(1, listOf("九色鹿")),
                InfrastTeamRecord(2, listOf("C德克萨斯", "但书")),
            )),
            InfrastRoomTeams("制造站#1", "制造站 1", listOf(InfrastTeamRecord(1, listOf("清流")))),
        )
        val snap = InfrastTeamSnapshot(dormCapacity = 5, rooms = rooms,
            selections = mapOf("贸易站#1" to InfrastRoomSelection(1, 2), "贸易站#2" to InfrastRoomSelection(2, 1)),
            selectionOrder = listOf("贸易站#1", "贸易站#2"))
        val partition = RegularInfrastShiftPlanner.partitionPrimaryAndCandidateRooms(
            snap.rooms, snap.selections, snap.selectionOrder, snap.dormCapacity)
        assertEquals(listOf("贸易站#2"), partition.candidateRoomKeys)
        assertEquals(1, RegularFiammettaPlanner.resolveProtectQueue("海沫", snap))
        assertEquals(2, RegularFiammettaPlanner.resolveProtectQueue("九色鹿", snap))
        for (name in listOf("阿米娅", "但书", "清流", "未命中", "")) {
            assertEquals(0, RegularFiammettaPlanner.resolveProtectQueue(name, snap))
        }
        for (capacity in listOf(5, 20)) {
            val expanded = snap.copy(dormCapacity = capacity)
            assertEquals("贸易站#2", RegularFiammettaPlanner.resolveTargetRoomAndQueue("德克萨斯", expanded)?.roomKey)
            assertEquals(0, RegularFiammettaPlanner.resolveProtectQueue("德克萨斯", expanded))
            assertEquals(listOf("但书"), RegularFiammettaPlanner.resolveTargetTeamOperators("德克萨斯", expanded))
        }
        val primaryRoom = rooms[0].copy(teams = listOf(
            rooms[0].teams[0].copy(operators = rooms[0].teams[0].operators + "德克萨斯"), rooms[0].teams[1]))
        val primarySnap = snap.copy(rooms = listOf(rooms[1], primaryRoom, rooms[2]))
        assertEquals("贸易站#1", RegularFiammettaPlanner.resolveTargetRoomAndQueue("德克萨斯", primarySnap)?.roomKey)
        assertEquals(0, RegularFiammettaPlanner.resolveProtectQueue("德克萨斯", primarySnap))
        assertEquals("贸易站#2", RegularFiammettaPlanner.resolveTargetRoomAndQueue(
            "德克萨斯", primarySnap.copy(dormCapacity = 20))?.roomKey)
    }

}
