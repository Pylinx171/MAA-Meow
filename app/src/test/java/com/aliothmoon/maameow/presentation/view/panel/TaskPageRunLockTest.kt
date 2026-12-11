package com.aliothmoon.maameow.presentation.view.panel

import com.aliothmoon.maameow.domain.state.MaaExecutionState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** 用真实 StateFlow 验证共享页锁，不依赖 Compose、设备或定时器替身。 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskPageRunLockTest {
    /** 单例在各用例间仅清理本测试可能取得的两页所有权。 */
    @After fun reset() {
        TaskPageRunLock.release(PanelTab.TASKS)
        TaskPageRunLock.release(PanelTab.REGULAR_WEEDING)
    }

    /** 原子申请防双击和跨页启动；确认只续用同一页。 */
    @Test fun claimRejectsDuplicateAndOtherPageButAllowsConfirmation() {
        assertTrue(TaskPageRunLock.claim(PanelTab.REGULAR_WEEDING))
        assertFalse(TaskPageRunLock.claim(PanelTab.REGULAR_WEEDING))
        assertFalse(TaskPageRunLock.claim(PanelTab.TASKS))
        assertTrue(TaskPageRunLock.claim(PanelTab.REGULAR_WEEDING, continuation = true))
        assertFalse(TaskPageRunLock.claim(PanelTab.TASKS, continuation = true))
        assertTrue(TaskPageRunLock.blocked(PanelTab.TASKS))
        assertFalse(TaskPageRunLock.blocked(PanelTab.LOG))
    }

    /** 另一页取消弹窗不能释放本页的预检锁。 */
    @Test fun onlyOwnerCanReleaseAndInitialIdleDoesNotClearPreflight() = runTest {
        val state = MutableStateFlow(MaaExecutionState.IDLE)
        assertTrue(TaskPageRunLock.claim(PanelTab.REGULAR_WEEDING))
        backgroundScope.launch { TaskPageRunLock.observe(state) }
        runCurrent()
        TaskPageRunLock.release(PanelTab.TASKS)
        assertEquals(PanelTab.REGULAR_WEEDING, TaskPageRunLock.owner.value)
        TaskPageRunLock.release(PanelTab.REGULAR_WEEDING)
        assertNull(TaskPageRunLock.owner.value)
    }

    /** 多后端接收同一状态流时，真实结束只释放一次所属运行锁。 */
    @Test fun multipleObserversReleaseOnEndAndKeepNextPreflight() = runTest {
        val state = MutableStateFlow(MaaExecutionState.IDLE)
        repeat(3) { backgroundScope.launch { TaskPageRunLock.observe(state) } }
        runCurrent()
        assertTrue(TaskPageRunLock.claim(PanelTab.REGULAR_WEEDING))
        state.value = MaaExecutionState.STARTING
        runCurrent()
        state.value = MaaExecutionState.RUNNING
        runCurrent()
        state.value = MaaExecutionState.IDLE
        runCurrent()
        assertNull(TaskPageRunLock.owner.value)
        assertTrue(TaskPageRunLock.claim(PanelTab.TASKS))
        runCurrent()
        assertEquals(PanelTab.TASKS, TaskPageRunLock.owner.value)
    }

    /** 结束通知排队期间已取得下一代预检锁时，旧运行代次不能清除新锁。 */
    @Test fun delayedTerminalEmissionDoesNotClearNextGeneration() = runTest {
        val state = MutableStateFlow(MaaExecutionState.IDLE)
        repeat(2) { backgroundScope.launch { TaskPageRunLock.observe(state) } }
        runCurrent()
        assertTrue(TaskPageRunLock.claim(PanelTab.REGULAR_WEEDING))
        state.value = MaaExecutionState.RUNNING
        runCurrent()
        state.value = MaaExecutionState.IDLE
        TaskPageRunLock.release(PanelTab.REGULAR_WEEDING)
        assertTrue(TaskPageRunLock.claim(PanelTab.TASKS))
        runCurrent()
        assertEquals(PanelTab.TASKS, TaskPageRunLock.owner.value)
    }

    /** 失败同样结束一轮执行，但没有持有锁的确认入口不得重新创建所有权。 */
    @Test fun errorReleasesBusyOwnerAndOrphanConfirmationIsRejected() = runTest {
        val state = MutableStateFlow(MaaExecutionState.IDLE)
        backgroundScope.launch { TaskPageRunLock.observe(state) }
        runCurrent()
        assertTrue(TaskPageRunLock.claim(PanelTab.TASKS))
        state.value = MaaExecutionState.STARTING
        runCurrent()
        state.value = MaaExecutionState.ERROR
        runCurrent()
        assertNull(TaskPageRunLock.owner.value)
        assertFalse(TaskPageRunLock.claim(PanelTab.TASKS, continuation = true))
    }
}
