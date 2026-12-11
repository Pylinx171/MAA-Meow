package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.data.model.*
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.launch.StartTaskChainUseCase
import com.aliothmoon.maameow.domain.models.RunMode
import com.aliothmoon.maameow.domain.service.*
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import io.mockk.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 只验证内存调度状态机与虚拟时钟边界；不模拟设备交互，也不宣称闹钟实机已验。 */
class RegularCountdownExecutorTest {
    /** 用可观察的仓库状态和注入时钟驱动真实执行器，外部系统调用只记录是否发生。 */
    private class Fixture {
        var now = 0L
        var paused = false
        var executing = false
        var rogueRunning = false
        var resumeRogue = false
        var showing = false
        var awake = true
        val items = MutableStateFlow<List<RegularCountdownItem>>(emptyList())
        val state = MutableStateFlow(MaaExecutionState.IDLE)
        val policy = MutableStateFlow(RegularSchedulePolicy(silentStartWhenInUse = true))
        val nodes = MutableStateFlow(listOf(
            TaskChainNode(name = "wake", config = WakeUpConfig()),
            TaskChainNode(name = "recruit", config = RecruitConfig()),
            TaskChainNode(name = "infrast", config = InfrastConfig()),
            TaskChainNode(name = "fight", config = FightConfig()),
            TaskChainNode(name = "rogue", config = RoguelikeConfig()),
        ))
        val store = mockk<RegularCountdownStore>(relaxed = true)
        val chain = mockk<TaskChainState>()
        val scheduler = mockk<RegularCountdownScheduler>(relaxed = true)
        val start = mockk<StartTaskChainUseCase>()
        val composition = mockk<MaaCompositionService>(relaxed = true)
        val saver = mockk<ScreenSaverController>(relaxed = true)
        val settings = mockk<AppSettingsManager>()
        val wake = mockk<WakeUnlockEngine>(relaxed = true)
        val credentials = mockk<WakeCredentialSource>()
        val started = mutableListOf<String>()
        var onStart: suspend (String) -> StartTaskChainUseCase.Result = {
            StartTaskChainUseCase.Result.SuccessWithoutCore(null)
        }

        init { bindStore(); bindEffects() }

        /** 属性读写使用同一内存状态，避免 relaxed mock 吞掉执行标志而导致假通过。 */
        private fun bindStore() {
            every { store.items } returns items
            every { store.policy } returns policy
            every { store.isPaused } answers { MutableStateFlow(paused) }
            every { store.isCountdownExecuting } answers { executing }
            every { store.isCountdownExecuting = any() } answers { executing = firstArg() }
            every { store.isRegularRoguelikeRunning } answers { rogueRunning }
            every { store.isRegularRoguelikeRunning = any() } answers { rogueRunning = firstArg() }
            every { store.resumeRoguelikeAfterPreempt } answers { resumeRogue }
            every { store.resumeRoguelikeAfterPreempt = any() } answers { resumeRogue = firstArg() }
            coEvery { store.removeItems(any()) } coAnswers {
                val ids = firstArg<Set<String>>()
                items.value = items.value.filterNot { it.id in ids }
            }
            coEvery { store.upsertItems(any()) } coAnswers {
                val added = firstArg<List<RegularCountdownItem>>()
                items.value = items.value.filterNot { old -> added.any { it.id == old.id } } + added
            }
        }

        /** 仅替换外部副作用；队列选择、消费、合批及异常收尾均由执行器实际完成。 */
        private fun bindEffects() {
            every { chain.isLoaded } returns MutableStateFlow(true)
            every { chain.chain } returns nodes
            every { chain.profileId } returns MutableStateFlow("regular-profile")
            every { chain.activeRunDurationLimitMinutes } returns null
            every { settings.runMode } returns MutableStateFlow(RunMode.BACKGROUND)
            every { settings.closeAppOnTaskEnd } returns MutableStateFlow(false)
            every { composition.state } returns state
            every { saver.isShowing() } answers { showing }
            coEvery { saver.show() } coAnswers { showing = true; true }
            coEvery { saver.hide() } coAnswers { showing = false }
            coEvery { credentials.current() } returns mockk(relaxed = true)
            coEvery { wake.wakeAndLaunch(any(), any()) } returns
                WakeUnlockEngine.WakeLaunch(WakeUnlockEngine.WakeResult.OK, true)
            coEvery { start.invoke(any(), any(), any(), any()) } coAnswers {
                val selected = firstArg<List<TaskChainNode>>()
                assertEquals("wake", selected.first().name)
                assertEquals(listOf(0, 1), selected.map { it.order })
                assertEquals("regular-profile", thirdArg<com.aliothmoon.maameow.domain.usecase.TaskStartContext>().profileId)
                val target = selected.last().name
                started += target
                onStart(target)
            }
        }

        /** 每次等待推进注入时钟，覆盖生产执行循环而无需真实等待两分钟。 */
        fun executor() = RegularCountdownExecutor(chain, store, scheduler, start, composition, settings,
            saver, mockk(relaxed = true), wake, credentials, { mockk() }, { awake }, { false }, {},
            context = mockk(relaxed = true), nowMillis = { now }, waitMillis = { now += it })

        /** 构造绝对时刻的内存任务，不涉及回调 JSON 或图像识别。 */
        fun item(id: String, module: RegularCountdownModule = RegularCountdownModule.RECRUIT, at: Long = now) =
            RegularCountdownItem(id, module, 0, triggerAtMs = at, recordedAtMs = now)
    }

    /** 暂停保留原始时间，恢复后按公招、基建、作战权重排空，而非按闹钟参数执行。 */
    @Test fun pauseRetainsCountdownsAndResumeDrainsByPriority() = runTest {
        val f = Fixture()
        val original = listOf(f.item("f", RegularCountdownModule.FIGHT),
            f.item("i", RegularCountdownModule.INFRAST), f.item("r"))
        f.items.value = original
        val executor = f.executor()
        f.paused = true
        f.now = 100_000L
        executor.execute(RegularCountdownModule.FIGHT, 0)
        assertEquals(original, f.items.value)
        assertTrue(f.started.isEmpty())
        f.paused = false
        executor.execute(RegularCountdownModule.FIGHT, 0)
        assertEquals(listOf("recruit", "infrast", "fight"), f.started)
        assertTrue(f.items.value.isEmpty())
        assertFalse(f.executing)
    }

    /** 肉鸽即使未开启强制启动也要让出；停止回调不得清掉抢占后的续跑意图。 */
    @Test fun dueTaskPreemptsRogueThenResumesOnlyEnabledRogue() = runTest {
        val f = Fixture()
        f.items.value = listOf(f.item("r"))
        f.state.value = MaaExecutionState.RUNNING
        f.rogueRunning = true
        coEvery { f.composition.stop(any()) } coAnswers {
            assertTrue(f.resumeRogue)
            assertFalse(f.rogueRunning)
            f.state.value = MaaExecutionState.IDLE
            MaaCompositionService.StopResult.Success
        }
        f.onStart = { target ->
            if (target == "rogue") {
                assertTrue(f.rogueRunning)
                f.state.value = MaaExecutionState.RUNNING
                StartTaskChainUseCase.Result.Success
            } else StartTaskChainUseCase.Result.SuccessWithoutCore(null)
        }
        f.executor().execute(RegularCountdownModule.RECRUIT, 0)
        assertEquals(listOf("recruit", "rogue"), f.started)
        coVerify(exactly = 1) { f.composition.stop(any()) }
        assertTrue(f.rogueRunning)
        assertFalse(f.resumeRogue)
        assertFalse(f.executing)
    }

    /** 用户在抢占期间取消肉鸽后，不应重启已取消的节点。 */
    @Test fun uncheckedRogueIsNotRevivedAfterPreemption() = runTest {
        val f = Fixture()
        f.resumeRogue = true
        f.items.value = listOf(f.item("r"))
        f.nodes.value = f.nodes.value.map { if (it.name == "rogue") it.copy(enabled = false) else it }
        f.executor().execute(RegularCountdownModule.RECRUIT, 0)
        assertEquals(listOf("recruit"), f.started)
        assertFalse(f.resumeRogue)
        assertFalse(f.rogueRunning)
    }

    /** 单次 120 秒及累计 240 秒均含边界；再多一毫秒就结束本轮等待。 */
    @Test fun batchingIncludes120And240SecondsButRejectsNextMillisecond() = runTest {
        val f = Fixture()
        f.items.value = listOf(f.item("r0"))
        f.onStart = {
            val interval = if (f.started.size <= 2) 120_000L else 1L
            f.items.value = listOf(f.item("r${f.started.size}", at = f.now + interval))
            StartTaskChainUseCase.Result.SuccessWithoutCore(null)
        }
        f.executor().execute(RegularCountdownModule.RECRUIT, 0)
        assertEquals(3, f.started.size)
        assertEquals(240_000L, f.now)
        assertEquals(240_001L, f.items.value.single().triggerAtMs)
    }

    /** 单次超过 120 秒直接交回闹钟，不把虚拟时间推进到下一条。 */
    @Test fun batchingRejectsSingleWaitOver120Seconds() = runTest {
        val f = Fixture()
        f.items.value = listOf(f.item("r0"))
        f.onStart = {
            f.items.value = listOf(f.item("r1", at = 120_001L))
            StartTaskChainUseCase.Result.SuccessWithoutCore(null)
        }
        f.executor().execute(RegularCountdownModule.RECRUIT, 0)
        assertEquals(1, f.started.size)
        assertEquals(0L, f.now)
    }

    /** 等待期间跨模块到期就让出，不必等满原同模块等待窗口。 */
    @Test fun otherDueModuleInterruptsBatchWait() = runTest {
        val f = Fixture()
        f.items.value = listOf(f.item("r0"))
        f.onStart = { target ->
            if (target == "recruit" && f.started.size == 1) f.items.value = listOf(
                f.item("r1", at = 120_000L), f.item("i", RegularCountdownModule.INFRAST, 30_000L))
            StartTaskChainUseCase.Result.SuccessWithoutCore(null)
        }
        f.executor().execute(RegularCountdownModule.RECRUIT, 0)
        assertEquals(listOf("recruit", "infrast"), f.started)
        assertEquals(30_000L, f.now)
        assertEquals(120_000L, f.items.value.single().triggerAtMs)
    }

    /** 启动抛异常或协程取消都要清理触发上下文、执行标记、屏保，并重排未消费任务。 */
    @Test fun exceptionsAndCancellationReleaseExecutionAndScreenSaver() = runTest {
        for (failure in listOf(IllegalStateException("start failed"), CancellationException("cancelled"))) {
            val f = Fixture()
            f.awake = false
            f.policy.value = f.policy.value.copy(autoScreenSaver = true)
            f.items.value = listOf(f.item("i", RegularCountdownModule.INFRAST))
            f.onStart = { throw failure }
            val actual = runCatching { f.executor().execute(RegularCountdownModule.INFRAST, 0) }.exceptionOrNull()
            assertSame(failure, actual)
            assertFalse(f.executing)
            assertFalse(f.showing)
            assertEquals(60_000L, f.items.value.single().triggerAtMs)
            coVerify(exactly = 1) { f.saver.hide() }
            verify { f.store.activeInfrastTrigger = null; f.store.activeFightTrigger = null }
            verify(exactly = 1) { f.scheduler.syncAsync() }
        }
    }

    /** 重复广播只重查仓库，不会按过期 extras 提前执行未来的条目。 */
    @Test fun staleBroadcastDoesNotRunFutureItem() = runTest {
        val f = Fixture()
        f.items.value = listOf(f.item("future", at = 120_000L))
        f.executor().execute(RegularCountdownModule.RECRUIT, 0)
        assertTrue(f.started.isEmpty())
        assertEquals(1, f.items.value.size)
        verify(exactly = 1) { f.scheduler.syncAsync() }
    }
}
