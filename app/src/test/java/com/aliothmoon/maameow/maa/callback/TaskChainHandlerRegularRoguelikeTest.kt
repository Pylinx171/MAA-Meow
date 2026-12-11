package com.aliothmoon.maameow.maa.callback

import android.content.Context
import android.content.res.Resources
import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.service.FightDropsRefresher
import com.aliothmoon.maameow.extension.regular.RegularCountdownStore
import io.mockk.*
import org.junit.Assert.*
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

/** 直接驱动节点生命周期入口验证标志；不将内存事件视为设备回调黄金样本。 */
class TaskChainHandlerRegularRoguelikeTest {
    /** 同一条链先跑公招/基建不置位，真正进入肉鸽才置位，完成后立即复位。 */
    @Test fun markerTracksActualRoguelikeNodeOnly() {
        MaaStringRes.clearCacheForTest()
        val owner = mockk<TaskChainState> { every { isRegularWeeding } returns true }
        var running = false
        var boundProfile: String? = null
        val store = mockk<RegularCountdownStore>(relaxed = true)
        every { store.isRegularRoguelikeRunning } answers { running }
        every { store.isRegularRoguelikeRunning = any() } answers { running = firstArg() }
        every { store.regularRoguelikeProfileId = any() } answers { boundProfile = firstArg() }
        mockkObject(TaskChainState.Companion)
        every { TaskChainState.ownerOfProfile("A") } returns owner
        startKoin { modules(module { single { store } }) }
        try {
            val handler = handler("A")
            for (task in listOf("Recruit", "Infrast")) {
                handler.onTaskChainStart(JSONObject.of("taskid", 1, "taskchain", task))
                assertFalse(running)
            }
            val rogue = JSONObject.of("taskid", 2, "taskchain", "Roguelike")
            handler.onTaskChainStart(rogue)
            assertTrue(running)
            assertEquals("A", boundProfile)
            handler.onTaskChainCompleted(rogue)
            assertFalse(running)
            assertNull(boundProfile)
            every { owner.isRegularWeeding } returns false
            handler.onTaskChainStart(rogue)
            assertFalse(running)
        } finally {
            stopKoin()
            unmockkObject(TaskChainState.Companion)
            MaaStringRes.clearCacheForTest()
        }
    }

    /** 外部日志与成就仅用记录替身，任务节点识别和状态钩子走真实实现。 */
    private fun handler(profileId: String): TaskChainHandler {
        val resources = mockk<Resources> {
            every { getIdentifier(any(), any(), any()) } returns 0
        }
        val context = mockk<Context> {
            every { this@mockk.resources } returns resources
            every { packageName } returns "test"
        }
        val sub = mockk<SubTaskHandler>(relaxed = true) { every { runProfileId } returns profileId }
        return TaskChainHandler(context, mockk(relaxed = true), TaskChainStatusTracker(),
            mockk(relaxed = true), sub, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true) { every { onTaskStarted(any()) } returns FightDropsRefresher.RefreshOutcome.Skipped })
    }
}
