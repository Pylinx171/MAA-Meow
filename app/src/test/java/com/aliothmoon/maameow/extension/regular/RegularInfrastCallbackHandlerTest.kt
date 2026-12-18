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

}
