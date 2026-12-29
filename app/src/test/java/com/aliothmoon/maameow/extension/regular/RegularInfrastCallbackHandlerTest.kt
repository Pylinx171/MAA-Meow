package com.aliothmoon.maameow.extension.regular

import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.data.repository.OperBoxRepository
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import io.mockk.Called
import io.mockk.coVerify
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import com.aliothmoon.maameow.utils.JsonUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 只回归纯内存门控和双时刻状态，不将构造的数据标记为真实设备回调样本。 */
class RegularInfrastCallbackHandlerTest {
    private val store = mockk<RegularCountdownStore>(relaxed = true)
    private val repo = mockk<InfrastTeamRepository>(relaxed = true)
    private val logger = mockk<MaaSessionLogger>(relaxed = true)
    private var now = 1_000_000L
    private val handler = RegularInfrastCallbackHandler(store, repo, mockk<OperBoxRepository>(), logger) { now }

    /** 普通页面在解析定期数据前返回，不能因收到同名事件就写入倒计时。 */
    @Test fun ordinaryPageRejectsAllRegularStateTransitions() = runTest {
        val unreadable = mockk<JSONObject>()
        val session = RegularCallbackRouter.Session("ordinary", false, InfrastConfig())
        for (what in listOf("RegularInfrastShiftResult", "RegularFiammettaSwapResult",
            "RegularClueReciprocityDone", "RegularSecondaryShiftDone", "RegularFiammettaReapplyResult")) {
            handler.handle(what, unreadable, session)
        }
        verify { listOf(store, repo, unreadable) wasNot Called }
    }

    /** 每次只滚动实际执行的二队编号，不能覆盖另一时刻的既有条目。 */
    @Test fun secondaryTimesRollIndependently() = runTest {
        val cfg = InfrastConfig(regularSecondaryShiftEnabled = true, regularSecondaryShift2Enabled = true)
        val original = RegularInfrastShiftPlanner.buildSecondaryShiftItems(cfg, now).map { it.copy(profileId = "regular") }
        val state = original.associateBy { it.profileId to it.id }.toMutableMap()
        coEvery { store.upsertItems(any()) } coAnswers {
            firstArg<List<RegularCountdownItem>>().forEach { state[it.profileId to it.id] = it }
        }
        val session = RegularCallbackRouter.Session("regular", true, cfg)
        for (trigger in original) {
            now = trigger.triggerAtMs
            every { store.activeInfrastTrigger } returns trigger
            val other = state.getValue("regular" to original.first { it.id != trigger.id }.id)
            handler.handle("RegularSecondaryShiftDone", null, session)
            assertEquals(other, state.getValue(other.profileId to other.id))
            assertEquals(2, state.size)
            assertTrue(state.getValue(trigger.profileId to trigger.id).triggerAtMs > trigger.triggerAtMs)
        }
        assertTrue(state.values.all { it.actionType == "SECONDARY_SHIFT" })
    }
    /** 全部目标休息时预约最早解锁时间，不把目标休息误记为菲亚恢复。 */
    @Test fun restingTargetsScheduleOrDeferWithoutFiammettaRecovery() = runTest {
        every { repo.snapshotOf("regular") } returns InfrastTeamSnapshot()
        for (seconds in listOf(600, 0, 86400)) {
            val cfg = InfrastConfig(regularFiammettaEnabled = true, regularFiammettaTarget1 = "德克萨斯",
                regularShiftEnabled = seconds == 86400)
            val expected = RegularFiammettaPlanner.computeNextFiammettaTriggerMs(now, if (seconds > 0) seconds else 1800, cfg)
            val details = JSONObject().apply {
                put("status", "targets_resting"); put("target_operator", "德克萨斯"); put("fiammetta_rest_seconds", seconds)
            }
            handler.handle("RegularFiammettaSwapResult", details, RegularCallbackRouter.Session("regular", true, cfg))
            verify { repo.updateFiammettaStatus(0L, expected == null, "regular") }
            coVerify { store.replaceModuleActionItems(RegularCountdownModule.INFRAST, "FIAMMETTA_SWAP",
                match { items -> if (expected == null) items.isEmpty() else items.single().triggerAtMs == expected }, "regular") }
        }
    }

    private val meeting = InfrastRoomTeams("会客室#1", "会客室", listOf(InfrastTeamRecord(1, listOf("伊内丝", "伺夜"))))
    private val trade = InfrastRoomTeams("贸易站#3", "贸易站3", listOf(InfrastTeamRecord(1, listOf("古米"))))
    private var shiftSnapshot = InfrastTeamSnapshot()
    private val shiftItems = mutableMapOf<String, List<RegularCountdownItem>>()
    private val shiftSession = RegularCallbackRouter.Session("regular", true,
        InfrastConfig(regularShiftEnabled = true, regularFiammettaEnabled = false))

    /** 仅记录内存待办与排程变化，不模拟界面、识别器或设备。 */
    private fun arrangeShiftState() {
        shiftSnapshot = InfrastTeamSnapshot(rooms = listOf(meeting, trade),
            selections = mapOf(meeting.roomKey to InfrastRoomSelection(1), trade.roomKey to InfrastRoomSelection(1)),
            pendingShiftOutRooms = listOf(meeting.roomKey, trade.roomKey))
        every { repo.snapshotOf("regular") } answers { shiftSnapshot }
        every { repo.updatePendingShiftOutRooms(any(), "regular") } answers {
            shiftSnapshot = shiftSnapshot.copy(pendingShiftOutRooms = firstArg())
        }
        every { repo.updatePendingShiftBackRooms(any(), "regular") } answers {
            shiftSnapshot = shiftSnapshot.copy(pendingShiftBackRooms = firstArg())
        }
        coEvery { store.replaceModuleActionItems(any(), any(), any(), "regular") } coAnswers {
            shiftItems[secondArg()] = thirdArg()
        }
        coEvery { store.upsertItems(any()) } coAnswers {
            firstArg<List<RegularCountdownItem>>().groupBy { it.actionType }.forEach { (action, items) -> shiftItems[action] = items }
        }
    }

    private val paired = PendingFiammettaReapply("德克萨斯", "贸易站#3", "贸易站3", 2, 1)
    private val fiammettaSession = RegularCallbackRouter.Session("regular", true,
        InfrastConfig(regularFiammettaEnabled = true, regularFiammettaTarget1 = "德克萨斯", regularFiammettaTarget2 = "海沫"))

    /** 仓库与倒计时只模拟内存状态写入，序列化使用真实快照协议。 */
    private fun arrangeFiammettaState(pending: PendingFiammettaReapply? = paired) {
        arrangeShiftState()
        shiftSnapshot = shiftSnapshot.copy(pendingFiammettaReapply = pending,
            fiammettaNextIndex = if (pending == null) 0 else 1, fiammettaRecoverAtMs = now + 3_600_000L)
        every { repo.updatePendingFiammettaReapply(any(), "regular") } answers {
            shiftSnapshot = shiftSnapshot.copy(pendingFiammettaReapply = firstArg())
        }
        every { repo.updateFiammettaNextIndex(any(), "regular") } answers {
            shiftSnapshot = shiftSnapshot.copy(fiammettaNextIndex = firstArg())
        }
        every { repo.updateFiammettaStatus(any(), any(), "regular") } answers {
            shiftSnapshot = shiftSnapshot.copy(fiammettaRecoverAtMs = firstArg(), fiammettaDeferred = secondArg())
        }
    }

    /** 配对失败落盘完整回岗协议，重复回调不再推进游标或重置重试次数。 */
    @Test fun pairedButNotReappliedPersistsIndependentRecovery() = runTest {
        arrangeFiammettaState(null)
        val details = JSONObject.of("status", "reapply_failed", "target_operator", paired.targetOperator,
            "room_key", paired.roomKey, "display_name", paired.displayName, "primary_queue", 2,
            "protect_queue", 1, "fiammetta_rest_seconds", 1200)
        repeat(2) { handler.handle("RegularFiammettaSwapResult", details, fiammettaSession) }
        assertEquals(paired, shiftSnapshot.pendingFiammettaReapply)
        assertEquals(1, shiftSnapshot.fiammettaNextIndex)
        assertEquals(now + 1_200_000L, shiftSnapshot.fiammettaRecoverAtMs)
        assertEquals(shiftSnapshot, JsonUtils.common.decodeFromString<InfrastTeamSnapshot>(JsonUtils.common.encodeToString(shiftSnapshot)))
        assertTrue(shiftItems.getValue("FIAMMETTA_SWAP").isEmpty())
        val retry = shiftItems.getValue("FIAMMETTA_REAPPLY").single()
        assertEquals("INFRAST_FIAMMETTA_REAPPLY", retry.id)
        assertEquals(now + 120_000L, retry.triggerAtMs)
        assertEquals("regular", retry.profileId)
        verify(exactly = 1) { repo.updateFiammettaNextIndex(1, "regular") }
    }

    /** 只接受同房间结果；回岗成功清待办并按剩余真实冷却预约下一名。 */
    @Test fun reappliedTargetClearsPendingAndRestoresSwap() = runTest {
        arrangeFiammettaState()
        handler.handle("RegularFiammettaReapplyResult", JSONObject.of("ok", true, "room_key", "会客室#1"), fiammettaSession)
        assertEquals(paired, shiftSnapshot.pendingFiammettaReapply)
        repeat(2) { handler.handle("RegularFiammettaReapplyResult", JSONObject.of("ok", true, "room_key", paired.roomKey), fiammettaSession) }
        assertEquals(null, shiftSnapshot.pendingFiammettaReapply)
        assertTrue(shiftItems.getValue("FIAMMETTA_REAPPLY").isEmpty())
        val next = shiftItems.getValue("FIAMMETTA_SWAP").single()
        assertEquals(now + 3_600_000L + RegularWaitPolicy.BUFFER_MS, next.triggerAtMs)
        assertTrue(next.label.contains("海沫"))
        verify(exactly = 0) { repo.updateFiammettaNextIndex(any(), any()) }
    }

    /** 三次独立回岗失败后封顶，清待办并明确警告，不重复消耗配对。 */
    @Test fun reapplyFailuresStopAfterThreeAttempts() = runTest {
        arrangeFiammettaState()
        for (attempt in 1..3) {
            handler.handle("RegularFiammettaReapplyResult", JSONObject.of("ok", false, "room_key", paired.roomKey), fiammettaSession)
            if (attempt < 3) {
                assertEquals(attempt + 1, shiftSnapshot.pendingFiammettaReapply?.attempts)
                assertEquals(now + 300_000L, shiftItems.getValue("FIAMMETTA_REAPPLY").single().triggerAtMs)
                assertTrue(shiftItems["FIAMMETTA_SWAP"].isNullOrEmpty())
            }
            now += 300_000L
        }
        assertEquals(null, shiftSnapshot.pendingFiammettaReapply)
        assertTrue(shiftItems.getValue("FIAMMETTA_REAPPLY").isEmpty())
        assertEquals(1, shiftItems.getValue("FIAMMETTA_SWAP").size)
        verify { logger.append(match<LogItem> { it.level == LogLevel.WARNING && it.content.contains("3 次上限") }) }
        verify(exactly = 0) { repo.updateFiammettaNextIndex(any(), any()) }
    }

    /** 部分成功与候选成功都只迁移已确认房间；扫描失败时生成重扫而不是丢待办。 */
    @Test fun confirmedOutgoingAndDeferredRoomsRemainRecoverable() = runTest {
        for (mode in listOf("shift_out", "shift_back")) {
            arrangeShiftState()
            val details = com.alibaba.fastjson2.JSON.parseObject("""{"mode":"$mode","shift_evidence_version":1,
                "dorm_scan_ok":false,"dorm_rest_times":{},"deferred_rooms":{"贸易站#3":"capacity_insufficient"},
                "swapped_rooms":[],"candidate_swapped_rooms":[]}""")
            details[if (mode == "shift_out") "swapped_rooms" else "candidate_swapped_rooms"] = listOf(meeting.roomKey)
            repeat(2) { handler.handle("RegularInfrastShiftResult", details, shiftSession) }
            assertEquals(listOf(trade.roomKey), shiftSnapshot.pendingShiftOutRooms)
            assertEquals(listOf(meeting.roomKey), shiftSnapshot.pendingShiftBackRooms)
            assertTrue(shiftItems.getValue("SHIFT_BACK").isEmpty())
            assertEquals(now + 30 * 60_000L, shiftItems.getValue("SHIFT_BACK_RESCAN").single().triggerAtMs)
            assertEquals(listOf(trade.roomKey), shiftItems.getValue("SHIFT_OUT").single().roomKeys)
            assertTrue(shiftItems.values.flatten().all { it.profileId == "regular" })
        }
    }

    /** 明确满心情允许零秒，切队失败仍重扫；仅确认回岗后才移除待换回房间。 */
    @Test fun fullMoodAndUnverifiedReturnHaveDifferentTransitions() = runTest {
        arrangeShiftState()
        val details = com.alibaba.fastjson2.JSON.parseObject("""{"mode":"shift_out","shift_evidence_version":1,
            "dorm_scan_ok":true,"dorm_rest_times":{},"dorm_full_operators":["伊内丝","伺夜"],
            "swapped_rooms":["会客室#1"]}""")
        handler.handle("RegularInfrastShiftResult", details, shiftSession)
        assertEquals(now + RegularWaitPolicy.BUFFER_MS, shiftItems.getValue("SHIFT_BACK").single().triggerAtMs)
        details["mode"] = "shift_back"
        details["swapped_rooms"] = emptyList<String>()
        details["deferred_rooms"] = JSONObject.of(meeting.roomKey, "queue_unverified")
        handler.handle("RegularInfrastShiftResult", details, shiftSession)
        assertTrue(shiftItems.getValue("SHIFT_BACK").isEmpty())
        assertEquals(listOf(meeting.roomKey), shiftSnapshot.pendingShiftBackRooms)
        details["swapped_rooms"] = listOf(meeting.roomKey)
        handler.handle("RegularInfrastShiftResult", details, shiftSession)
        assertTrue(shiftSnapshot.pendingShiftBackRooms.isEmpty())
        assertEquals(listOf(trade.roomKey), shiftSnapshot.pendingShiftOutRooms)
    }

    /** 旧核心没有证据契约时保留双向待办，清除自动操作而不是向旧重扫旁路继续发命令。 */
    @Test fun legacyCoreHoldsPendingWithoutAutomaticReturn() = runTest {
        arrangeShiftState()
        handler.handle("RegularInfrastShiftResult", JSONObject.of("mode", "shift_out",
            "swapped_rooms", listOf(meeting.roomKey)), shiftSession)
        assertEquals(listOf(meeting.roomKey, trade.roomKey), shiftSnapshot.pendingShiftOutRooms)
        assertEquals(listOf(meeting.roomKey), shiftSnapshot.pendingShiftBackRooms)
        assertTrue(shiftItems.values.all { it.isEmpty() })
    }

    /** 中枢干员离开宿舍且宿舍扫描成功时直接放行换回，确认回岗后清空待办。 */
    @Test fun leftDormAfterRestUnblocksShiftBackAndClearsState() = runTest {
        val center = InfrastRoomTeams("控制中枢#1", "控制中枢",
            listOf(InfrastTeamRecord(1, listOf("三角初华", "若叶睦"))))
        shiftSnapshot = InfrastTeamSnapshot(
            rooms = listOf(center),
            selections = mapOf(center.roomKey to InfrastRoomSelection(1)),
            pendingShiftBackRooms = listOf(center.roomKey),
        )
        every { repo.snapshotOf("regular") } answers { shiftSnapshot }
        every { repo.updatePendingShiftOutRooms(any(), "regular") } answers {
            shiftSnapshot = shiftSnapshot.copy(pendingShiftOutRooms = firstArg())
        }
        every { repo.updatePendingShiftBackRooms(any(), "regular") } answers {
            shiftSnapshot = shiftSnapshot.copy(pendingShiftBackRooms = firstArg())
        }
        coEvery { store.replaceModuleActionItems(any(), any(), any(), "regular") } coAnswers {
            shiftItems[secondArg()] = thirdArg()
        }
        coEvery { store.upsertItems(any()) } coAnswers {
            firstArg<List<RegularCountdownItem>>().groupBy { it.actionType }.forEach { (action, items) -> shiftItems[action] = items }
        }
        val scan = com.alibaba.fastjson2.JSON.parseObject("""{"mode":"shift_back_rescan","shift_evidence_version":1,
            "dorm_scan_ok":true,"dorm_rest_times":{},"dorm_full_operators":[],
            "swapped_rooms":[],"candidate_swapped_rooms":[]}""")
        handler.handle("RegularInfrastShiftResult", scan, shiftSession)
        assertEquals(now + RegularWaitPolicy.BUFFER_MS, shiftItems.getValue("SHIFT_BACK").single().triggerAtMs)
        assertTrue(shiftItems.getValue("SHIFT_BACK_RESCAN").isEmpty())

        // 确认换回后清空待办
        scan["swapped_rooms"] = listOf(center.roomKey)
        handler.handle("RegularInfrastShiftResult", scan, shiftSession)
        assertTrue(shiftSnapshot.pendingShiftBackRooms.isEmpty())
    }

    /** 礼尚往来明确失败（ok=false）时不得写入常规轮询，保留执行器的 5 分钟错误重试。 */
    @Test fun failedClueReciprocityDoesNotOverwriteRetrySchedule() = runTest {
        val cfg = InfrastConfig(regularClueReciprocityEnabled = true, regularCluePollIntervalMinutes = 180)
        val session = RegularCallbackRouter.Session("regular", true, cfg)
        handler.handle(
            "RegularClueReciprocityDone",
            JSONObject.of("allow_unlock", false, "ok", false),
            session,
        )
        coVerify(exactly = 0) { store.upsertItems(any()) }
    }

}
