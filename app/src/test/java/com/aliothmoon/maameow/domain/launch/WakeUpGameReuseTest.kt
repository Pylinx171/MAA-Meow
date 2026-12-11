package com.aliothmoon.maameow.domain.launch

import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import com.aliothmoon.maameow.maa.task.TaskSlot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** 验证唤醒参数复用的纯内存决策；不替代真实游戏切屏与远端调用验收。 */
class WakeUpGameReuseTest {
    private val startup = MaaTaskParams(
        MaaTaskType.START_UP,
        """{"client_type":"Official","start_game_enabled":true,"account_name":"123****4567"}""",
        TaskSlot("startup", 0),
    )
    private val award = MaaTaskParams(MaaTaskType.AWARD, "{}")

    /** 已运行时仅修改本轮启动参数，保留账号、任务槽及其他任务。 */
    @Test
    fun runningGameOnlyDisablesLaunchingForThisRun() = runBlocking {
        val result = checkNotNull(reuseRunningWakeUpGame(listOf(startup, award), { true }, { true }))
        val actual = Json.parseToJsonElement(result.first().params).jsonObject
        val original = Json.parseToJsonElement(startup.params).jsonObject
        assertEquals(original + ("start_game_enabled" to JsonPrimitive(false)), actual)
        assertEquals(startup.slot, result.first().slot)
        assertSame(award, result.last())
    }

    /** 游戏未运行时保留原列表，且不能尝试展示不存在的会话。 */
    @Test
    fun gameThatIsNotRunningKeepsStartupEnabled() = runBlocking {
        val tasks = listOf(startup, award)
        assertSame(tasks, reuseRunningWakeUpGame(tasks, { false }, { error("Cannot show a stopped game") }))
    }

    /** 未启用拉起游戏时不探测存活，也不抢占当前屏幕。 */
    @Test
    fun launchDisabledDoesNotProbeOrBringTheGameForward() = runBlocking {
        val disabled = startup.copy(params = """{"client_type":"Official","start_game_enabled":false}""")
        val tasks = listOf(disabled, award)
        assertSame(tasks, reuseRunningWakeUpGame(tasks, { error("Unexpected probe") }, { error("Unexpected launch") }))
    }

    /** 已有游戏无法显示时返回中止信号，不继续追加任务。 */
    @Test
    fun failureToShowExistingGameStopsTheRun() = runBlocking {
        assertNull(reuseRunningWakeUpGame(listOf(startup, award), { true }, { false }))
    }
}
