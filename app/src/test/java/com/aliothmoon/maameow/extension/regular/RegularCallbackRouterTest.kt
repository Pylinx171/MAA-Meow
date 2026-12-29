package com.aliothmoon.maameow.extension.regular

import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.model.TaskProfile
import com.aliothmoon.maameow.data.model.TaskChainNode
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 纯内存验证归属、队列与库存成功门控；不冒充真实回调 JSON 回放或设备验收。 */
@OptIn(ExperimentalCoroutinesApi::class)
class RegularCallbackRouterTest {
    private val handler = mockk<RegularInfrastCallbackHandler>(relaxed = true)
    private val logger = mockk<MaaSessionLogger>(relaxed = true)

    /** 显式注入远端参数应用函数，只验证何时调用，不模拟设备识别。 */
    private fun router(scope: CoroutineScope, apply: (Int, String) -> Boolean = { _, _ -> true }) =
        RegularCallbackRouter(mockk(), mockk<TaskChainState>(), mockk(relaxed = true), mockk(relaxed = true),
            handler, logger, scope = scope, applyDrone = apply)

    /** 库存失败不能求值重算器，成功后才读取最新库存且同一登记只刷新一次。 */
    @Test fun depotSuccessRebuildsOnceAndFailureDoesNothing() = runTest {
        var stock = 1
        var builds = 0
        val applied = mutableListOf<String>()
        val router = router(backgroundScope) { _, params -> applied += params; true }
        router.bindSession(RegularCallbackRouter.Session("A", true, InfrastConfig()))
        router.registerDroneRefresh(7) { builds++; "stock=$stock" }
        router.onDepotWritten(false)
        runCurrent()
        assertEquals(0, builds)
        stock = 100
        router.onDepotWritten(true)
        router.onDepotWritten(true)
        runCurrent()
        assertEquals(listOf("stock=100"), applied)
        assertEquals(1, builds)
    }

    /** 会话重置丢弃旧参数登记及已排队事件，不让旧任务写入新页面。 */
    @Test fun resetCancelsQueuedWorkAndDroneRegistrations() = runTest {
        var applies = 0
        val router = router(backgroundScope) { _, _ -> applies++; true }
        router.bindSession(RegularCallbackRouter.Session("A", true, null))
        router.registerDroneRefresh(7) { "old" }
        router.onExtraInfo("RegularInfrastShiftResult", null)
        router.bindSession(RegularCallbackRouter.Session("B", false, null))
        router.onDepotWritten(true)
        runCurrent()
        assertEquals(0, applies)
        coVerify(exactly = 0) { handler.handle(any(), any(), any()) }
    }

    /** 一个事件抛异常后仍处理后续事件，防止单消费者死亡造成静默堆积。 */
    @Test fun callbackFailureDoesNotKillTheWorkerOrReorderLaterEvents() = runTest {
        val seen = mutableListOf<String>()
        coEvery { handler.handle(any(), any(), any()) } coAnswers {
            val what = firstArg<String>()
            seen += what
            if (what == "RegularInfrastShiftResult") error("deterministic failure")
        }
        val router = router(backgroundScope)
        router.bindSession(RegularCallbackRouter.Session("A", true, null))
        assertTrue(router.onExtraInfo("RegularInfrastShiftResult", null))
        assertTrue(router.onExtraInfo("RegularFiammettaSwapResult", null))
        assertTrue(router.onExtraInfo("RegularFiammettaReapplyResult", null))
        assertFalse(router.onExtraInfo("UnrelatedCallback", null))
        runCurrent()
        assertEquals(listOf("RegularInfrastShiftResult", "RegularFiammettaSwapResult", "RegularFiammettaReapplyResult"), seen)
    }
    /** 预检后切到其他档时，仍按捕获的执行档配置生成收菜倒计时。 */
    @Test fun profileBindingDoesNotReadTheNewlyBrowsedChain() = runTest {
        val id = "router-profile-binding-regression"
        val cfg = InfrastConfig(regularHarvestEnabled = true, regularHarvestIntervalMinutes = 17)
        val chain = mockk<TaskChainState>()
        every { chain.profiles } returns MutableStateFlow(listOf(TaskProfile(id, "A",
            listOf(TaskChainNode(name = "基建", config = cfg)))))
        every { chain.isRegularWeeding } returns true
        // 当前浏览链不可读：若错误回退到它，严格 mock 会立即报错。
        val store = mockk<RegularCountdownStore>(relaxed = true)
        val router = RegularCallbackRouter(mockk(), chain, store, mockk(), handler, logger,
            scope = backgroundScope, nowMillis = { 1000L })
        router.bindSession(id)
        router.onExtraInfo("RegularInfrastHarvestDone", null)
        runCurrent()
        coVerify { store.upsertItems(match { it.single().triggerAtMs == 1000L + 17 * 60_000L }) }
    }

    /** 公招四栏均无招募中干员时写入 5 小时刷新巡检兜底；有真实招募栏位时直接替换为栏位倒计时。 */
    @Test fun emptyRecruitSlotsScheduleFiveHourFallbackAndActiveSlotsReplaceIt() = runTest {
        val store = mockk<RegularCountdownStore>(relaxed = true)
        val router = RegularCallbackRouter(mockk(), mockk<TaskChainState>(), store, mockk(), handler, logger,
            scope = backgroundScope, nowMillis = { 10_000L })
        router.bindSession(RegularCallbackRouter.Session("A", true, null))

        router.onExtraInfo("RegularRecruitCountdowns", JSONObject.parseObject("""{"slots":[]}"""))
        runCurrent()
        coVerify {
            store.replaceModuleItems(
                RegularCountdownModule.RECRUIT,
                match { list ->
                    val item = list.singleOrNull() ?: return@match false
                    item.isRecruitRefreshFallback() &&
                        item.slotIndex == -1 &&
                        item.triggerAtMs == 10_000L + RECRUIT_REFRESH_FALLBACK_INTERVAL_MS &&
                        mapRecruitSlotCountdowns(list).all { it == null }
                },
                "A",
            )
        }

        router.onExtraInfo(
            "RegularRecruitCountdowns",
            JSONObject.parseObject("""{"slots":[{"slot":2,"star":4,"remaining_sec":600}]}"""),
        )
        runCurrent()
        coVerify {
            store.replaceModuleItems(
                RegularCountdownModule.RECRUIT,
                match { list ->
                    val item = list.singleOrNull() ?: return@match false
                    !item.isRecruitRefreshFallback() && item.slotIndex == 2 && item.starLevel == 4
                },
                "A",
            )
        }
    }

}
