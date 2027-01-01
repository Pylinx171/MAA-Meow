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
        var taskError = false
        var stopOrigin = MaaCompositionService.StopOrigin.USER
        val executingItem = MutableStateFlow<RegularCountdownItem?>(null)
        var rogueRunning = false
        var resumeRogue = false
        var showing = false
        var awake = true
        val activeProfile = MutableStateFlow("regular-profile")
        var savedProfiles: List<TaskProfile>? = null
        var rogueProfile: String? = null
        val items = MutableStateFlow<List<RegularCountdownItem>>(emptyList())
        /** 独立记录已消费条目，验证执行及收尾期间的恢复边界。 */
        val inFlight = MutableStateFlow<List<RegularCountdownItem>>(emptyList())
        val state = MutableStateFlow(MaaExecutionState.IDLE)
        val policy = MutableStateFlow(RegularSchedulePolicy(silentStartWhenInUse = true))
        val nodes = MutableStateFlow(listOf(
            TaskChainNode(name = "wake", config = WakeUpConfig()),
            TaskChainNode(name = "recruit", config = RecruitConfig()),
            TaskChainNode(name = "infrast", config = InfrastConfig()),
            TaskChainNode(name = "fight", config = FightConfig()),
            TaskChainNode(name = "rogue", enabled = false, config = RoguelikeConfig()),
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
        val startedProfiles = mutableListOf<String?>()
        val startedLimits = mutableListOf<Int?>()
        val startedConfigs = mutableListOf<RecruitConfig>()
        val startedClients = mutableListOf<String>()
        var afterConsume: () -> Unit = {}
        var onTerminate: suspend () -> Unit = {}
        var onStart: suspend (String) -> StartTaskChainUseCase.Result = {
            StartTaskChainUseCase.Result.SuccessWithoutCore(null)
        }

        init { bindStore(); bindEffects() }

        /** 共享内存状态并模拟消费快照，避免宽松桩吞掉执行标记或恢复记录。 */
        private fun bindStore() {
            every { store.items } returns items
            every { store.setExecutingItem(any()) } answers { executingItem.value = firstArg() }
            every { store.policy } returns policy
            coEvery { store.refreshCloseGameSchedule(any()) } coAnswers { policy.value }
            every { store.isPaused } answers { MutableStateFlow(paused) }
            every { store.isCountdownExecuting } answers { executing }
            every { store.isCountdownExecuting = any() } answers { executing = firstArg() }
            every { store.currentRunHadTaskError } answers { taskError }
            every { store.currentRunHadTaskError = any() } answers { taskError = firstArg() }
            every { store.isRegularRoguelikeRunning } answers { rogueRunning }
            every { store.isRegularRoguelikeRunning = any() } answers { rogueRunning = firstArg() }
            every { store.resumeRoguelikeAfterPreempt } answers { resumeRogue }
            every { store.resumeRoguelikeAfterPreempt = any() } answers { resumeRogue = firstArg() }
            every { store.regularRoguelikeProfileId } answers { rogueProfile }
            coEvery { store.removeItems(any(), any()) } coAnswers {
                val ids = firstArg<Set<String>>()
                val profileId = secondArg<String?>()
                items.value = items.value.filterNot { it.id in ids && (profileId == null || it.profileId == profileId) }
            }
            coEvery { store.consumeToInFlight(any(), any(), any()) } coAnswers {
                val ids = firstArg<Set<String>>()
                val profileId = secondArg<String?>()
                val (consumed, remaining) = items.value.partition { it.id in ids && (profileId == null || it.profileId == profileId) }
                items.value = remaining
                inFlight.value = consumed
                afterConsume()
                true
            }
            coEvery { store.clearInFlight() } coAnswers { inFlight.value = emptyList() }
            coEvery { store.upsertItems(any()) } coAnswers {
                val added = firstArg<List<RegularCountdownItem>>()
                items.value = items.value.filterNot { old -> added.any { it.profileId == old.profileId && it.id == old.id } } + added
            }
            coEvery { store.finishDaily(any(), any()) } coAnswers {
                secondArg<() -> RegularCountdownItem?>().invoke()?.let { store.upsertItems(listOf(it)) }
            }
        }

        /** 仅替换外部副作用；队列选择、消费、合批及异常收尾均由执行器实际完成。 */
        private fun bindEffects() {
            every { chain.isLoaded } returns MutableStateFlow(true)
            every { chain.chain } returns nodes
            every { chain.clientType } returns "Official"
            every { chain.profileId } returns activeProfile
            every { chain.profiles } answers { MutableStateFlow(savedProfiles ?: listOf(
                TaskProfile("regular-profile", "regular", nodes.value))) }
            every { chain.activeRunDurationLimitMinutes } returns null
            every { settings.runMode } returns MutableStateFlow(RunMode.BACKGROUND)
            every { settings.closeAppOnTaskEnd } returns MutableStateFlow(false)
            every { composition.state } returns state
            every { composition.lastStopOrigin } answers { stopOrigin }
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
                startedClients += (selected.first().config as WakeUpConfig).clientType
                startedProfiles += thirdArg<com.aliothmoon.maameow.domain.usecase.TaskStartContext>().profileId
                startedLimits += secondArg<Int?>()
                selected.mapNotNull { it.config as? RecruitConfig }.forEach { startedConfigs += it }
                val target = selected.last().name
                started += target
                onStart(target)
            }
        }

        /** 每次等待推进注入时钟，覆盖生产执行循环而无需真实等待两分钟。 */
        fun executor() = RegularCountdownExecutor(chain, store, scheduler, start, composition, settings,
            saver, mockk(relaxed = true), wake, credentials, { mockk() }, { awake }, { false }, { onTerminate() },
            context = mockk(relaxed = true), nowMillis = { now }, waitMillis = { now += it })

        /** 构造绝对时刻的内存任务，不涉及回调 JSON 或图像识别。 */
        fun item(id: String, module: RegularCountdownModule = RegularCountdownModule.RECRUIT, at: Long = now) =
            RegularCountdownItem(id, module, 0, triggerAtMs = at, recordedAtMs = now)
    }

    /** 公招成功却没有回调时仍调用持久化补挂；调用发生在清除在途记录之后。 */
    @Test fun successfulRecruitWithoutCallbackReconcilesAfterInFlightCleared() = runTest {
        val f = Fixture()
        f.items.value = listOf(f.item("RECRUIT_0"))
        f.executor().execute(RegularCountdownModule.RECRUIT, 0L)
        coVerifyOrder {
            f.store.clearInFlight()
            f.store.reconcileRecruit("regular-profile", any(), true, any())
        }
        assertEquals(listOf("recruit"), f.started)
    }

    /** 消费后取消节点必须阻止启动；执行中取消每日开关必须阻止续挂。 */
    @Test fun dailyCancellationIsCheckedBeforeStartAndRearm() = runTest {
        for (cancelBeforeStart in listOf(true, false)) {
            val f = Fixture()
            val mall = TaskChainNode(id = "mall", name = "mall", config = MallConfig())
            f.nodes.value = f.nodes.value + mall
            val item = RegularDailySchedule.buildItems(listOf(mall), f.now, "regular-profile").first().copy(triggerAtMs = f.now)
            f.items.value = listOf(item)
            val cancel = {
                f.nodes.value = f.nodes.value.map {
                    if (it.id == mall.id) it.copy(config = MallConfig(regularScheduleEnabled = false)) else it
                }
            }
            if (cancelBeforeStart) f.afterConsume = cancel
            else f.onStart = {
                cancel()
                StartTaskChainUseCase.Result.SuccessWithoutCore(null)
            }
            f.executor().execute(RegularCountdownModule.MALL, f.now)
            assertEquals(if (cancelBeforeStart) emptyList<String>() else listOf("mall"), f.started)
            assertTrue(f.items.value.isEmpty())
        }
    }

    /** 退出策略执行之前必须解除执行态并完成下一次系统闹钟同步。 */
    @Test fun nextAlarmIsSyncedBeforeAppExit() = runTest {
        val f = Fixture()
        f.policy.value = f.policy.value.copy(exitAppAfterTask = true)
        f.items.value = listOf(f.item("r"))
        var exited = false
        f.onTerminate = {
            assertFalse(f.executing)
            coVerify(exactly = 1) { f.scheduler.sync() }
            exited = true
        }
        f.executor().execute(RegularCountdownModule.RECRUIT, f.now)
        assertTrue(exited)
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

    /** 最后一条已消费但启动尚未完成时，仍保留所属档案；失败收尾释放。 */
    @Test fun consumedLastItemRetainsProfileUntilStartFailureFinishes() = runTest {
        val f = Fixture()
        val item = f.item("last").copy(profileId = "regular-profile")
        f.items.value = listOf(item)
        f.onStart = {
            assertTrue(f.items.value.isEmpty())
            assertEquals(item, f.executingItem.value)
            assertEquals(MaaExecutionState.IDLE, f.state.value)
            throw IllegalStateException("启动失败")
        }
        runCatching { f.executor().execute(RegularCountdownModule.RECRUIT, 0) }
        assertEquals(listOf("recruit"), f.started)
        assertNull(f.executingItem.value)
        assertFalse(f.executing)
        assertEquals(item.id, f.items.value.single().id)
    }

    /** 肉鸽即使未开启强制启动也要让出；停止回调不得清掉抢占后的续跑意图。 */
    @Test fun dueTaskPreemptsRogueThenResumesOnlyEnabledRogue() = runTest {
        val f = Fixture()
        f.nodes.value = f.nodes.value.map { if (it.name == "rogue") it.copy(enabled = true) else it }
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
                assertFalse(f.rogueRunning)
                // 续跑链中的唤醒仍不是肉鸽；这里模拟真实肉鸽节点随后开始的生命周期通知。
                f.rogueRunning = true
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

    /** 无抢占历史也要在高优批次结束后进入肉鸽，且跳过关闭游戏收尾。 */
    @Test fun enabledRogueStartsAfterDueBatchEvenWithoutPriorPreemption() = runTest {
        val f = Fixture()
        f.nodes.value = f.nodes.value.map { if (it.name == "rogue") it.copy(enabled = true) else it }
        f.policy.value = f.policy.value.copy(closeGameAfterTask = true)
        f.items.value = listOf(f.item("r"))
        f.onStart = { StartTaskChainUseCase.Result.Success }
        f.executor().execute(RegularCountdownModule.RECRUIT, 0)
        assertEquals(listOf("recruit", "rogue"), f.started)
        coVerify(exactly = 0) { f.composition.closeGame(any()) }
        assertFalse(f.resumeRogue)
    }

    /** 恢复后保留未来倒计时；仅勾选肉鸽时启动，未勾选不唤醒设备。 */
    @Test fun unpauseWithNoDueItemsStartsEnabledRoguelike() = runTest {
        for (enabled in listOf(false, true)) {
            val f = Fixture()
            f.nodes.value = f.nodes.value.map { if (it.name == "rogue") it.copy(enabled = enabled) else it }
            val future = listOf(f.item("future", at = 600_000L))
            f.items.value = future
            f.awake = false
            f.onStart = { StartTaskChainUseCase.Result.Success }
            f.executor().resumeIdleRoguelikeAfterUnpause()
            assertEquals(if (enabled) listOf("rogue") else emptyList<String>(), f.started)
            assertEquals(future, f.items.value)
            verify(exactly = 1) { f.scheduler.syncAsync() }
            if (!enabled) coVerify(exactly = 0) { f.wake.wakeAndLaunch(any(), any()) }
        }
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

    /** A 档条目在浏览 B 档时仍使用 A 的节点、客户端和时长，不消费 B 的同名条目。 */
    @Test fun countdownKeepsOriginalProfileAcrossGlobalSwitch() = runTest {
        val f = Fixture()
        fun profile(id: String, count: Int, limit: Int) = TaskProfile(id, id,
            listOf(TaskChainNode(name = "wake", config = WakeUpConfig(clientType = if (id == "A") "Official" else "YoStarEN")),
                TaskChainNode(name = "recruit-$id", config = RecruitConfig(maxRecruitTimes = count))), limit)
        f.savedProfiles = listOf(profile("A", 2, 11), profile("B", 7, 22))
        f.policy.value = f.policy.value.copy(closeGameAfterTask = true)
        f.activeProfile.value = "B"
        f.items.value = listOf(f.item("RECRUIT_0").copy(profileId = "A"),
            f.item("RECRUIT_0", at = 120_001L).copy(profileId = "B"))
        val executor = f.executor()
        executor.execute(RegularCountdownModule.RECRUIT, 0)
        assertEquals(listOf("recruit-A"), f.started)
        assertEquals("B", f.items.value.single().profileId)
        f.activeProfile.value = "A"
        f.now = 120_001L
        executor.execute(RegularCountdownModule.RECRUIT, 0)
        assertEquals(listOf("A", "B"), f.startedProfiles)
        assertEquals(listOf("Official", "YoStarEN"), f.startedClients)
        coVerify(exactly = 1) { f.composition.closeGame(com.aliothmoon.maameow.constant.Packages["Official"]!!) }
        coVerify(exactly = 1) { f.composition.closeGame(com.aliothmoon.maameow.constant.Packages["YoStarEN"]!!) }
        assertEquals(listOf(11, 22), f.startedLimits)
        assertEquals(listOf(2, 7), f.startedConfigs.map { it.maxRecruitTimes })
    }

    /** 链含肉鸽但前置模块还在执行时，不具备肉鸽抢占资格，保留到期项等待后续重排。 */
    @Test fun nonRoguelikePhaseDoesNotPreemptCurrentChain() = runTest {
        val f = Fixture()
        f.state.value = MaaExecutionState.RUNNING
        f.rogueRunning = false
        val due = listOf(f.item("r"))
        f.items.value = due
        f.executor().execute(RegularCountdownModule.RECRUIT, 0)
        assertTrue(f.started.isEmpty())
        assertEquals(due, f.items.value)
        assertFalse(f.resumeRogue)
        coVerify(exactly = 0) { f.composition.stop(any()) }
    }

    /** 已删除的显式档案不可偷偷回退，空档案字段才沿用默认档兼容旧条目。 */
    @Test fun missingExplicitProfileIsNotReplacedWithCurrentProfile() = runTest {
        val f = Fixture()
        f.items.value = listOf(f.item("deleted").copy(profileId = "deleted"))
        val executor = f.executor()
        executor.execute(RegularCountdownModule.RECRUIT, 0)
        assertTrue(f.started.isEmpty())
        f.items.value = listOf(f.item("legacy").copy(profileId = ""))
        executor.execute(RegularCountdownModule.RECRUIT, 0)
        assertEquals(listOf("regular-profile"), f.startedProfiles)
    }


    /** 旧持久化 JSON 无新增字段时仍能解码；只给旧数据保留当前默认档语义。 */
    @Test fun legacyJsonUsesCompatibleProfileDefault() {
        val old = """{"id":"old","module":"RECRUIT","slotIndex":0,"triggerAtMs":1,"recordedAtMs":0}"""
        val item = com.aliothmoon.maameow.utils.JsonUtils.common.decodeFromString<RegularCountdownItem>(old)
        assertEquals("default", item.profileId)
    }

    /** 批次运行中跨过开关边界时，收尾只使用当前策略，覆盖两个方向。 */
    @Test fun finishingBatchReadsLatestCloseGameState() = runTest {
        for (initial in listOf(false, true)) {
            val f = Fixture()
            f.policy.value = f.policy.value.copy(closeGameAfterTask = initial)
            f.items.value = listOf(f.item("RECRUIT_0"))
            f.onStart = {
                f.policy.value = f.policy.value.copy(closeGameAfterTask = !initial)
                StartTaskChainUseCase.Result.SuccessWithoutCore(null)
            }
            f.executor().execute(RegularCountdownModule.RECRUIT, 0)
            coVerify(exactly = if (initial) 0 else 1) { f.composition.closeGame(any()) }
        }
    }

    /** 任务链发生 TaskChainError 且最终回到 IDLE 时，仍应判定失败并延迟 5 分钟重试，不被吞掉；若回调已写入新条目则不覆盖。 */
    @Test fun taskChainErrorEndingInIdleReschedulesConsumedItem() = runTest {
        val f = Fixture()
        val item = f.item("INFRAST_FIAMMETTA_SWAP", RegularCountdownModule.INFRAST).copy(profileId = "regular-profile")
        f.items.value = listOf(item)
        f.onStart = {
            f.taskError = true
            f.state.value = MaaExecutionState.IDLE
            StartTaskChainUseCase.Result.Success
        }
        f.executor().execute(RegularCountdownModule.INFRAST, 0)
        val rescheduled = f.items.value.single()
        assertEquals("INFRAST_FIAMMETTA_SWAP", rescheduled.id)
        assertEquals(f.now + 5 * 60_000L, rescheduled.triggerAtMs)

        val f2 = Fixture()
        val item2 = f2.item("INFRAST_FIAMMETTA_SWAP", RegularCountdownModule.INFRAST).copy(profileId = "regular-profile")
        f2.items.value = listOf(item2)
        f2.onStart = {
            f2.taskError = true
            f2.items.value = listOf(item2.copy(triggerAtMs = 999_999L))
            f2.state.value = MaaExecutionState.IDLE
            StartTaskChainUseCase.Result.Success
        }
        f2.executor().execute(RegularCountdownModule.INFRAST, 0)
        assertEquals(999_999L, f2.items.value.single().triggerAtMs)
    }

    /** 执行中保留收菜快照；正常完成及异常重排后均须清空。 */
    @Test fun inFlightPersistsDuringExecutionAndClearsAfterCompletion() = runTest {
        for (failure in listOf(null, IllegalStateException("启动失败"), CancellationException("取消"))) {
            val f = Fixture()
            val item = f.item("INFRAST_HARVEST", RegularCountdownModule.INFRAST).copy(profileId = "regular-profile")
            f.items.value = listOf(item)
            f.onStart = {
                assertEquals(listOf(item), f.inFlight.value)
                assertTrue(f.items.value.isEmpty())
                if (failure != null) throw failure
                StartTaskChainUseCase.Result.SuccessWithoutCore(null)
            }
            val result = runCatching { f.executor().execute(RegularCountdownModule.INFRAST, 0) }
            assertSame(failure, result.exceptionOrNull())
            assertEquals(listOf("infrast"), f.started)
            assertTrue(f.inFlight.value.isEmpty())
            if (failure != null) assertEquals(listOf(item.copy(triggerAtMs = 60_000L)), f.items.value)
            else assertTrue(f.items.value.isEmpty())
        }
    }

    /** 未补写收菜延后一分钟恢复，已落盘的同归属新倒计时不被旧快照覆盖。 */
    @Test fun recoverInFlightItemsRestoresMissingAndSkipsAlreadyUpdated() {
        val f = Fixture()
        val missing = f.item("INFRAST_HARVEST", RegularCountdownModule.INFRAST).copy(profileId = "A")
        val old = missing.copy(profileId = "B")
        val updated = old.copy(triggerAtMs = 900_000L)
        val future = missing.copy(id = "future", triggerAtMs = 800_000L)
        val items = listOf(updated)
        val recovered = recoverInFlightItems(items, listOf(missing, old, future), 1_000L)
        assertEquals(listOf(missing.copy(triggerAtMs = 61_000L), future, updated), recovered)
        assertEquals(items, recoverInFlightItems(items, listOf(old.copy(profileId = "default")), 1_000L))
        assertEquals(items, recoverInFlightItems(items, listOf(old.copy(profileId = "")), 1_000L))
        assertEquals(listOf(future, updated), recoverInFlightItems(items + future, emptyList(), 1_000L))
    }

    /** 游戏异常退出触发 CALLBACK 停止时，合批消费的到期公招槽位全部延迟 5 分钟重试；手动 USER 停止不自动重试。 */
    @Test fun callbackStopReschedulesAllConsumedRecruitItemsAndUserStopDoesNot() = runTest {
        val f = Fixture()
        val r0 = f.item("RECRUIT_0", RegularCountdownModule.RECRUIT).copy(profileId = "regular-profile")
        val r1 = f.item("RECRUIT_1", RegularCountdownModule.RECRUIT).copy(slotIndex = 1, profileId = "regular-profile")
        f.items.value = listOf(r0, r1)
        f.onStart = {
            f.stopOrigin = MaaCompositionService.StopOrigin.CALLBACK
            f.state.value = MaaExecutionState.IDLE
            StartTaskChainUseCase.Result.Success
        }
        f.executor().execute(RegularCountdownModule.RECRUIT, 0)
        assertEquals(setOf("RECRUIT_0", "RECRUIT_1"), f.items.value.mapTo(HashSet()) { it.id })
        assertTrue(f.items.value.all { it.triggerAtMs == f.now + 5 * 60_000L })

        val f2 = Fixture()
        f2.items.value = listOf(r0, r1)
        f2.onStart = {
            f2.stopOrigin = MaaCompositionService.StopOrigin.USER
            f2.state.value = MaaExecutionState.IDLE
            StartTaskChainUseCase.Result.Success
        }
        f2.executor().execute(RegularCountdownModule.RECRUIT, 0)
        assertTrue(f2.items.value.isEmpty())
    }

    /** 抢占肉鸽后优先通过 UI 安全退出至主界面，成功时不关闭游戏，失败时兜底关闭游戏再续跑。 */
    @Test fun preemptingRoguelikeExitsViaUiAndFallsBackToCloseGameOnFailure() = runTest {
        val f = Fixture()
        f.nodes.value = f.nodes.value.map { if (it.name == "rogue") it.copy(enabled = true) else it }
        f.state.value = MaaExecutionState.RUNNING
        f.rogueRunning = true
        f.items.value = listOf(f.item("INFRAST_HARVEST", RegularCountdownModule.INFRAST))
        coEvery { f.composition.stop() } coAnswers { f.state.value = MaaExecutionState.IDLE; MaaCompositionService.StopResult.Success }
        coEvery { f.composition.start(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            val tasks = firstArg<List<com.aliothmoon.maameow.maa.task.MaaTaskParams>>()
            assertEquals(1, tasks.size)
            assertTrue(tasks.single().params.contains("\"exit_roguelike\":true"))
            f.state.value = MaaExecutionState.IDLE
            MaaCompositionService.StartResult.Success("test")
        }
        f.executor().execute(RegularCountdownModule.INFRAST, 0)
        coVerify(exactly = 0) { f.composition.closeGame(any()) }
        assertEquals(listOf("infrast", "rogue"), f.started)

        val f2 = Fixture()
        f2.nodes.value = f2.nodes.value.map { if (it.name == "rogue") it.copy(enabled = true) else it }
        f2.state.value = MaaExecutionState.RUNNING
        f2.rogueRunning = true
        f2.items.value = listOf(f2.item("INFRAST_HARVEST", RegularCountdownModule.INFRAST))
        coEvery { f2.composition.stop() } coAnswers { f2.state.value = MaaExecutionState.IDLE; MaaCompositionService.StopResult.Success }
        coEvery { f2.composition.start(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            f2.taskError = true
            f2.state.value = MaaExecutionState.IDLE
            MaaCompositionService.StartResult.Success("test")
        }
        f2.executor().execute(RegularCountdownModule.INFRAST, 0)
        coVerify(exactly = 1) { f2.composition.closeGame("com.hypergryph.arknights") }
        assertEquals(listOf("infrast", "rogue"), f2.started)
    }
}
