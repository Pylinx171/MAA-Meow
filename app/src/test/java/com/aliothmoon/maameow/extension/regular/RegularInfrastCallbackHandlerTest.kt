package com.aliothmoon.maameow.extension.regular

import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.repository.OperBoxRepository
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import io.mockk.Called
import io.mockk.coVerify
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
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
            "RegularClueReciprocityDone", "RegularSecondaryShiftDone")) {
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

    /** 部分成功与候选成功都只迁移已确认房间，重复回报也不能丢待办或生成零秒回岗。 */
    @Test fun confirmedOutgoingAndDeferredRoomsRemainRecoverable() = runTest {
        for (mode in listOf("shift_out", "shift_back")) {
            arrangeShiftState()
            val details = com.alibaba.fastjson2.JSON.parseObject("""{"mode":"$mode","shift_evidence_version":1,
                "dorm_scan_ok":true,"dorm_rest_times":{},"deferred_rooms":{"贸易站#3":"capacity_insufficient"},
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

    /** 复现中枢剩 110s -> 2 分钟后离开宿舍：放行换回并在确认回岗后清空 readyAtMs。 */
    @Test fun leftDormAfterVerifiedRestUnblocksShiftBackAndClearsState() = runTest {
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
        every { repo.updateOperatorReadyAtMs(any(), "regular") } answers {
            shiftSnapshot = shiftSnapshot.copy(operatorReadyAtMs = firstArg())
        }
        coEvery { store.replaceModuleActionItems(any(), any(), any(), "regular") } coAnswers {
            shiftItems[secondArg()] = thirdArg()
        }
        coEvery { store.upsertItems(any()) } coAnswers {
            firstArg<List<RegularCountdownItem>>().groupBy { it.actionType }.forEach { (action, items) -> shiftItems[action] = items }
        }
        val scan1 = com.alibaba.fastjson2.JSON.parseObject("""{"mode":"shift_back_rescan","shift_evidence_version":1,
            "dorm_scan_ok":true,"dorm_rest_times":{"三角初华":110,"若叶睦":110},"dorm_full_operators":[],
            "swapped_rooms":[],"candidate_swapped_rooms":[]}""")
        handler.handle("RegularInfrastShiftResult", scan1, shiftSession)
        assertEquals(now + 110_000L, shiftSnapshot.operatorReadyAtMs["三角初华"])
        assertEquals(now + 110_000L + RegularWaitPolicy.BUFFER_MS, shiftItems.getValue("SHIFT_BACK").single().triggerAtMs)

        // 2 分钟后菲亚清出宿舍：既不在 resting 也不在 full，但到期时间已到
        now += 120_000L
        val scan2 = com.alibaba.fastjson2.JSON.parseObject("""{"mode":"shift_back","shift_evidence_version":1,
            "dorm_scan_ok":true,"dorm_rest_times":{},"dorm_full_operators":[],
            "swapped_rooms":[],"candidate_swapped_rooms":[]}""")
        handler.handle("RegularInfrastShiftResult", scan2, shiftSession)
        assertEquals(now + RegularWaitPolicy.BUFFER_MS, shiftItems.getValue("SHIFT_BACK").single().triggerAtMs)
        assertTrue(shiftItems.getValue("SHIFT_BACK_RESCAN").isEmpty())

        // 确认换回后清空待办与到期记录
        scan2["swapped_rooms"] = listOf(center.roomKey)
        handler.handle("RegularInfrastShiftResult", scan2, shiftSession)
        assertTrue(shiftSnapshot.pendingShiftBackRooms.isEmpty())
        assertTrue(shiftSnapshot.operatorReadyAtMs.isEmpty())
    }

}
