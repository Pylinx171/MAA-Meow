package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.data.model.*
import com.aliothmoon.maameow.utils.JsonUtils
import org.junit.Assert.*
import org.junit.Test
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.Before
import org.junit.After

/** 综合核对日程滚动、优先级与重启过滤；全部使用内存配置和固定时刻。 */
class RegularComprehensivePolicyTest {
    /** 参数测试不执行 Android 日志，只验证确定性的 JSON 协议。 */
    @Before fun silenceAndroidLogging() {
        mockkStatic(android.util.Log::class)
        every { android.util.Log.i(any(), any()) } returns 0
    }

    /** 即使断言失败也恢复静态日志，避免影响其他测试类。 */
    @After fun restoreAndroidLogging() = unmockkStatic(android.util.Log::class)

    /** 仅为人数分区策略构造内存队伍，不模拟真实识别结果。 */
    private fun room(key: String, count: Int) = InfrastRoomTeams(key, key, listOf(
        InfrastTeamRecord(1, (1..count).map { "$key-$it" }),
        InfrastTeamRecord(2, listOf("$key-替补")),
    ))

    /** 候选主队只在首次超过二十人时分区，容量不足时不挤回已选主队。 */
    @Test fun `candidate partition honors control then selection and never fills gaps after overflow`() {
        val rooms = listOf(room("会客室#1", 2), room("制造站#1", 3), room("控制中枢#1", 5))
        val selected = rooms.associate { it.roomKey to InfrastRoomSelection(1) }
        val order = listOf("制造站#1", "会客室#1")
        val part = RegularInfrastShiftPlanner.partitionPrimaryAndCandidateRooms(rooms, selected, order, 7)
        assertEquals(listOf("控制中枢#1"), part.primaryRoomKeys)
        assertEquals(listOf("制造站#1", "会客室#1"), part.candidateRoomKeys)
        assertEquals(5, part.primaryOpCount)
        assertEquals(10, part.totalOpCount)
        val plan = RegularInfrastShiftPlanner.planShiftOutBatches(rooms, selected, 7, selectionOrder = order)
        assertEquals(part.primaryRoomKeys, plan.batchTargets.map { it.roomKey })
        assertEquals(part.candidateRoomKeys, plan.pendingRoomKeys)
        assertTrue(RegularInfrastShiftPlanner.collectSecondaryShiftRooms(rooms, selected).isEmpty())
        val legacy = JsonUtils.common.decodeFromString<InfrastTeamSnapshot>("{}")
        assertTrue(legacy.selectionOrder.isEmpty())
        assertFalse(legacy.hasShownCandidateHint)
    }

    /** 十八人后勾三人整队进入候选，主力保留十八人和两个可补位空位。 */
    @Test fun `eighteen plus three keeps whole overflowing team as candidate`() {
        val rooms = listOf(room("控制中枢#1", 5), room("贸易站#1", 3), room("贸易站#2", 3),
            room("制造站#1", 3), room("制造站#2", 3), room("办公室#1", 1), room("制造站#3", 3))
        val selections = rooms.associate { it.roomKey to InfrastRoomSelection(1) }
        val order = rooms.map { it.roomKey }
        val part = RegularInfrastShiftPlanner.partitionPrimaryAndCandidateRooms(rooms, selections, order, 20)
        assertEquals(18, part.primaryOpCount)
        assertEquals(2, 20 - part.primaryOpCount)
        assertEquals(listOf("制造站#3"), part.candidateRoomKeys)
        val plan = RegularInfrastShiftPlanner.planShiftOutBatches(rooms, selections, 20, selectionOrder = order)
        assertEquals(rooms.dropLast(1).map { it.roomKey }, plan.batchTargets.map { it.roomKey })
        assertEquals(part.candidateRoomKeys, plan.pendingRoomKeys)
    }

    /** 空选择、空干员、过期队列和缺备用均拒绝；不换班时允许单队设施。 */
    @Test fun `primary preflight rejects missing and stale selections`() {
        val rooms = listOf(room("制造站#1", 3))
        val chosen = mapOf("制造站#1" to InfrastRoomSelection(1))
        assertFalse(RegularInfrastShiftPlanner.hasValidPrimaryTeams(rooms, emptyMap(), false))
        assertFalse(RegularInfrastShiftPlanner.hasValidPrimaryTeams(rooms, mapOf("制造站#1" to InfrastRoomSelection(9)), false))
        assertTrue(RegularInfrastShiftPlanner.hasValidPrimaryTeams(rooms, chosen, true))
        val single = rooms.map { it.copy(teams = it.teams.take(1)) }
        assertFalse(RegularInfrastShiftPlanner.hasValidPrimaryTeams(single, chosen, true))
        assertTrue(RegularInfrastShiftPlanner.hasValidPrimaryTeams(single, chosen, false))
        val blank = rooms.map { it.copy(teams = listOf(InfrastTeamRecord(1, listOf(" ")))) }
        assertFalse(RegularInfrastShiftPlanner.hasValidPrimaryTeams(blank, chosen, false))
    }

    /** 候选换回使用独立条目，恢复时刻取最慢队员而非平均值。 */
    @Test fun `candidate return uses independent ids and slowest recovery`() {
        val rooms = listOf(room("会客室#1", 2))
        val items = RegularInfrastShiftPlanner.computeShiftBackSchedule(listOf("会客室#1"), rooms,
            mapOf("会客室#1" to InfrastRoomSelection(1)), mapOf("会客室#1-1" to 500, "会客室#1-2" to 900),
            10_000L, "INFRAST_SHIFT_BACK_CANDIDATE_10000")
        assertEquals(1_030_000L, items.single().triggerAtMs)
        assertEquals("INFRAST_SHIFT_BACK_CANDIDATE_10000_0", items.single().id)
    }

    /** 二队两时刻独立滚动，取消第二时刻不改变第一时刻。 */
    @Test fun `secondary slots roll only fired id and second slot can be disabled`() {
        val cfg = InfrastConfig()
        val now = java.time.LocalDate.of(2026, 12, 9).atTime(6, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val first = RegularInfrastShiftPlanner.buildSecondaryShiftItems(cfg, now)
        assertEquals(listOf("INFRAST_SECONDARY_SHIFT_1", "INFRAST_SECONDARY_SHIFT_2"), first.map { it.id })
        val next = RegularInfrastShiftPlanner.buildSecondaryShiftItems(cfg, first[0].triggerAtMs, first[0].triggerAtMs + 60_000L)
        assertTrue(next[0].triggerAtMs > first[0].triggerAtMs)
        assertEquals(first[1].triggerAtMs, next[1].triggerAtMs)
        assertEquals(1, RegularInfrastShiftPlanner.buildSecondaryShiftItems(cfg.copy(regularSecondaryShift2Enabled = false), 0).size)
    }

    /** 冷启动沿用已识别恢复时刻，不凭延后标志重造冷却。 */
    @Test fun `fiammetta cold restore uses real timestamp without deferred flag`() {
        val now = 100_000L
        val snap = InfrastTeamSnapshot(fiammettaRecoverAtMs = now + 3_600_000L, fiammettaDeferred = false)
        assertEquals(now + 3_720_000L, RegularFiammettaPlanner.restoredTriggerMs(InfrastConfig(), snap, now))
    }

    /** 作战两时刻独立滚动，关闭定时后不产生任务。 */
    @Test fun `fight launcher has independent enabled slots and daily rollover`() {
        assertTrue(RegularFightSchedule.buildItems(FightConfig(), 0).isEmpty())
        val cfg = FightConfig(regularScheduleEnabled = true)
        val now = java.time.LocalDate.of(2026, 12, 9).atTime(6, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val items = RegularFightSchedule.buildItems(cfg, now)
        assertEquals(listOf("FIGHT_SCHEDULE_1", "FIGHT_SCHEDULE_2"), items.map { it.id })
        val next = RegularFightSchedule.buildItems(cfg, items[0].triggerAtMs, items[0].triggerAtMs + 60_000L)
        assertTrue(next[0].triggerAtMs > items[0].triggerAtMs)
        assertEquals(items[1].triggerAtMs, next[1].triggerAtMs)
        assertEquals(1, RegularFightSchedule.buildItems(cfg.copy(regularSchedule2Enabled = false), 0).size)
    }

    /** 固定业务优先级先于到期先后，肉鸽始终让出高优模块。 */
    @Test fun `priority queue drains recruit then infrastructure then fight before rogue`() {
        val nodes = listOf(TaskChainNode(name = "肉鸽", config = RoguelikeConfig()),
            TaskChainNode(name = "作战", config = FightConfig()), TaskChainNode(name = "唤醒", config = WakeUpConfig()),
            TaskChainNode(name = "基建", config = InfrastConfig()), TaskChainNode(name = "公招", config = RecruitConfig()))
        assertEquals(listOf("唤醒", "公招", "基建", "作战", "肉鸽"),
            RegularPriorityPolicy.sortRegularChainByPriority(nodes).map { it.name })
        val due = listOf(RegularCountdownModule.FIGHT, RegularCountdownModule.INFRAST, RegularCountdownModule.RECRUIT)
            .mapIndexed { i, module -> RegularCountdownItem("$i", module, i, triggerAtMs = i.toLong(), recordedAtMs = 0) }
        assertEquals(RegularCountdownModule.RECRUIT, RegularPriorityPolicy.nextDue(due, 3)?.module)
        assertNull(RegularPriorityPolicy.nextDue(due, -1))
        RegularCountdownModule.entries.forEach { module ->
            assertTrue(RegularPriorityPolicy.canPreemptRoguelike(true, module))
            assertFalse(RegularPriorityPolicy.canPreemptRoguelike(false, module))
        }
    }

    /** 重启仅过滤已有倒计时模块，保留新勾选任务及唤醒。 */
    @Test fun `restart keeps newly checked tasks and skips modules already tracked`() {
        val nodes = listOf(TaskChainNode(name = "肉鸽", config = RoguelikeConfig()),
            TaskChainNode(name = "作战", config = FightConfig()), TaskChainNode(name = "唤醒", config = WakeUpConfig()),
            TaskChainNode(name = "基建", config = InfrastConfig()), TaskChainNode(name = "奖励", config = AwardConfig()))
        val active = listOf(RegularCountdownItem("fight", RegularCountdownModule.FIGHT, 1, triggerAtMs = 1, recordedAtMs = 0),
            RegularCountdownItem("infrast", RegularCountdownModule.INFRAST, 1, triggerAtMs = 2, recordedAtMs = 0))
        val filtered = RegularPriorityPolicy.filterNodesForRestartFlow(nodes, active)
        assertEquals(listOf("唤醒", "奖励", "肉鸽"), RegularPriorityPolicy.sortRegularChainByPriority(filtered).map { it.name })
    }
    /** 默认跨夜窗口在边界精确切换，并始终保留下一日事件。 */
    @Test fun `close game boundaries switch at 23 and 07 in local time`() {
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        fun at(hour: Int, minute: Int = 0) = java.time.LocalDate.of(2026, 12, 12)
            .atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
        val cfg = RegularSchedulePolicy()
        for ((time, expected) in listOf(at(0) to true, at(6, 59) to true,
            at(7) to false, at(22, 59) to false, at(23) to true)) {
            val events = cfg.closeGameBoundaries(time, zone)
            assertEquals(expected, events.last { it.first <= time }.second)
            assertTrue(events.first { it.first > time }.first > time)
        }
        assertTrue(cfg.copy(closeGameDisableHour = 23).closeGameBoundaries(at(12), zone).isEmpty())
        val daytime = cfg.copy(closeGameEnableHour = 7, closeGameDisableHour = 23)
        assertTrue(daytime.closeGameBoundaries(at(12), zone).last { it.first <= at(12) }.second)
    }

    /** 信用收支与领取奖励默认 10:00/20:00 双勾选，取消勾选不触发且次日独立滚动。 */
    @Test fun `mall and award default to 10 and 20 and skip when unchecked`() {
        val zone = java.time.ZoneId.systemDefault()
        val morning = java.time.LocalDate.of(2026, 12, 25).atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
        val mallCfg = MallConfig()
        val awardCfg = AwardConfig()
        assertTrue(mallCfg.regularScheduleEnabled && mallCfg.regularSchedule2Enabled)
        assertTrue(awardCfg.regularScheduleEnabled && awardCfg.regularSchedule2Enabled)
        assertEquals(10 to 20, mallCfg.regularScheduleHour1 to mallCfg.regularScheduleHour2)
        assertEquals(10 to 20, awardCfg.regularScheduleHour1 to awardCfg.regularScheduleHour2)

        val mallItems = RegularDailySchedule.buildMallItems(mallCfg, morning)
        val awardItems = RegularDailySchedule.buildAwardItems(awardCfg, morning)
        assertEquals(listOf("MALL_SCHEDULE_1", "MALL_SCHEDULE_2"), mallItems.map { it.id })
        assertEquals(listOf("AWARD_SCHEDULE_1", "AWARD_SCHEDULE_2"), awardItems.map { it.id })

        val nextMall = RegularDailySchedule.buildMallItems(mallCfg, mallItems[0].triggerAtMs, mallItems[0].triggerAtMs + 60_000L)
        assertTrue(nextMall[0].triggerAtMs > mallItems[0].triggerAtMs)
        assertEquals(mallItems[1].triggerAtMs, nextMall[1].triggerAtMs)

        assertTrue(RegularDailySchedule.buildMallItems(mallCfg.copy(regularScheduleEnabled = false), morning).isEmpty())
        assertTrue(RegularDailySchedule.buildAwardItems(awardCfg.copy(regularScheduleEnabled = false), morning).isEmpty())
        assertEquals(1, RegularDailySchedule.buildMallItems(mallCfg.copy(regularSchedule2Enabled = false), morning).size)
        assertEquals(1, RegularDailySchedule.buildAwardItems(awardCfg.copy(regularSchedule2Enabled = false), morning).size)

        val nodes = listOf(TaskChainNode(name = "信用", config = mallCfg), TaskChainNode(name = "领奖", config = awardCfg))
        val active = listOf(mallItems.first(), awardItems.first())
        assertTrue(RegularPriorityPolicy.filterNodesForRestartFlow(nodes, active).isEmpty())
        assertEquals(RegularCountdownModule.MALL, RegularPriorityPolicy.nextDue(listOf(awardItems[0], mallItems[0]), mallItems[0].triggerAtMs)?.module)
        assertTrue(RegularDailySchedule.shouldDeferToSchedule(RegularCountdownModule.MALL, true, null))
        assertFalse(RegularDailySchedule.shouldDeferToSchedule(RegularCountdownModule.MALL, false, null))
    }

    /** 待回岗期间仍安全补床；菲亚待办只恢复队列，不重复配对。 */
    @Test fun pendingReturnsProtectDormsAndPrioritizeReapply() {
        val repo = mockk<InfrastTeamRepository>()
        val ctx = mockk<TaskParamContext>(relaxed = true)
        every { ctx.infrastTeamRepository } returns repo
        every { ctx.profileId } returns "regular"
        every { ctx.clientType } returns "Official"
        every { ctx.depotRepository.snapshotOf("regular") } returns com.aliothmoon.maameow.data.repository.DepotSnapshot()
        val task = RegularInfrastTask(InfrastConfig(regularFiammettaTarget1 = "德克萨斯"))
        val pending = PendingFiammettaReapply("德克萨斯", "贸易站#1", "贸易站1", 2, 1)
        val base = InfrastTeamSnapshot()
        for (snap in listOf(base, base.copy(pendingShiftBackRooms = listOf("控制中枢#1")),
            base.copy(pendingFiammettaReapply = pending))) {
            every { repo.snapshotOf("regular") } returns snap
            val harvest = com.alibaba.fastjson2.JSON.parseObject(task.buildHarvestWithOptionalDroneParams(ctx).params)
            assertTrue(harvest.getBooleanValue("fill_empty_only"))
            assertFalse(harvest.getBooleanValue("skip_dorm_refill"))
            val fiammetta = com.alibaba.fastjson2.JSON.parseObject(task.buildFiammettaSwapParams(ctx).single().params)
            if (snap.pendingFiammettaReapply == null) {
                assertEquals("fiammetta_swap", fiammetta.getString("scheduled_shift_mode"))
                assertTrue(fiammetta.getBooleanValue("fill_empty_only"))
                assertFalse(fiammetta.getBooleanValue("skip_dorm_refill"))
                assertTrue(task.buildFiammettaSwapParams(ctx, reapplyOnly = true).isEmpty())
            } else {
                assertEquals("fiammetta_reapply", fiammetta.getString("scheduled_shift_mode"))
                assertTrue(fiammetta.getBooleanValue("fill_empty_only"))
                assertFalse(fiammetta.containsKey("candidates"))
                val target = fiammetta.getJSONObject("target_room")
                assertEquals(pending.roomKey, target.getString("room_key"))
                assertEquals(2, target.getIntValue("primary_queue"))
                assertEquals(1, target.getIntValue("protect_queue"))
                assertEquals(task.buildFiammettaSwapParams(ctx), task.buildFiammettaSwapParams(ctx, reapplyOnly = true))
            }
        }
    }

    /** K60 18:30 宿舍2住户属于待回岗主队；按所选主队保护，不误用默认队列。 */
    @Test fun pendingPrimaryOperatorsAreProtectedDuringFiammettaPairing() {
        val room = InfrastRoomTeams("制造站#2", "制造站2",
            listOf(InfrastTeamRecord(1, listOf("娜仁图亚")), InfrastTeamRecord(2, listOf("砾", "1苍苔", "夜烟"))))
        val snap = InfrastTeamSnapshot(rooms = listOf(room), pendingShiftBackRooms = listOf(room.roomKey),
            selections = mapOf(room.roomKey to InfrastRoomSelection(primaryQueueIndex = 2)))
        val task = RegularInfrastTask(InfrastConfig(regularFiammettaTarget1 = "砾"))
        assertEquals(listOf("砾", "1苍苔", "夜烟"), task.protectedDormOperators(snap))
        assertTrue(task.protectedDormOperators(snap.copy(pendingShiftBackRooms = emptyList())).isEmpty())
        val ctx = mockk<TaskParamContext>(relaxed = true) {
            every { profileId } returns "regular"
            every { infrastTeamRepository } returns mockk { every { snapshotOf("regular") } returns snap }
        }
        val pairing = com.alibaba.fastjson2.JSON.parseObject(task.buildFiammettaSwapParams(ctx).single().params)
        assertEquals(listOf("砾", "1苍苔", "夜烟"), pairing.getJSONArray("protected_dorm_ops").toList())
        val shift = task.buildShiftParamsJson("shift_back", snap, listOf(ShiftTarget(room.roomKey, room.displayName, 2, 1)))
        assertTrue(com.alibaba.fastjson2.JSON.parseObject(shift.toString()).getBooleanValue("fill_empty_only"))
    }

    /** 独立动作与旧配对动作均优先读取待回岗；已清待办的独立触发不能重新配对。 */
    @Test fun reapplyActionRoutesWithoutPairing() {
        val store = mockk<RegularCountdownStore>()
        val repo = mockk<InfrastTeamRepository>()
        val ctx = mockk<TaskParamContext>(relaxed = true)
        every { ctx.infrastTeamRepository } returns repo
        every { ctx.profileId } returns "regular"
        every { repo.snapshotOf("regular") } returns InfrastTeamSnapshot(
            pendingFiammettaReapply = PendingFiammettaReapply("德克萨斯", "贸易站#1", "贸易站1", 2))
        org.koin.core.context.startKoin { modules(org.koin.dsl.module { single { store } }) }
        try {
            val task = RegularInfrastTask(InfrastConfig())
            for (trigger in listOf(RegularFiammettaPlanner.buildReapplyItem(0),
                RegularFiammettaPlanner.buildCountdownItem(0, 0, "海沫"))) {
                every { store.activeInfrastTrigger } returns trigger
                val params = com.alibaba.fastjson2.JSON.parseObject(task.toTaskParams(ctx).single().params)
                assertEquals("fiammetta_reapply", params.getString("scheduled_shift_mode"))
            }
            every { store.activeInfrastTrigger } returns RegularFiammettaPlanner.buildReapplyItem(0)
            every { repo.snapshotOf("regular") } returns InfrastTeamSnapshot()
            assertTrue(task.toTaskParams(ctx).isEmpty())
        } finally {
            org.koin.core.context.stopKoin()
        }
    }

    /** 主目标与候选均带有效名单及完整队伍预留人数，重扫也不漏发候选。 */
    @Test fun `shift protocol carries the same evidence for direct and candidate targets`() {
        val meeting = room("会客室#1", 2)
        val snap = InfrastTeamSnapshot(rooms = listOf(meeting), selections = mapOf(meeting.roomKey to InfrastRoomSelection(1)),
            pendingShiftOutRooms = listOf(meeting.roomKey))
        val target = ShiftTarget(meeting.roomKey, meeting.displayName, 1, 2)
        val params = RegularInfrastTask(InfrastConfig()).buildShiftParamsJson("shift_back_rescan", snap, listOf(target))
        val parsed = com.alibaba.fastjson2.JSON.parseObject(params.toString())
        val direct = parsed.getJSONArray("targets").getJSONObject(0)
        val candidate = parsed.getJSONArray("candidate_targets").getJSONObject(0)
        assertEquals(direct, candidate)
        assertEquals(2, direct.getIntValue("op_count"))
        assertEquals(meeting.teams.first().operators, direct.getJSONArray("primary_ops").toList())
    }

}
