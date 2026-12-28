package com.aliothmoon.maameow.extension.regular

import android.content.Context
import com.aliothmoon.maameow.data.model.*
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.TimeZone

/** 使用真实 DataStore 验证槽位持久化状态机；不模拟设备或声称系统闹钟已实测。 */
class RegularDailyScheduleTest {
    @get:Rule val directory = TemporaryFolder()
    private val profileId = "regular-profile"
    private val now = java.time.Instant.parse("2026-12-27T00:00:00Z").toEpochMilli()
    private val mall = TaskChainNode(id = "mall", name = "mall", config = MallConfig())
    private val award = TaskChainNode(id = "award", name = "award", config = AwardConfig())

    /** Context 仅提供真实临时磁盘目录，读写、事务与恢复均使用生产仓库。 */
    private fun context(): Context = mockk<Context>().also {
        every { it.applicationContext } returns it
        every { it.filesDir } returns directory.newFolder()
    }

    /** 未启动、每日自动补挂及其他档案均不能激活公招；真实运行后只补一次并持久化。 */
    @Test fun recruitFallbackRequiresActiveProfileAndSurvivesReload() = runTest {
        val context = context()
        val store = RegularCountdownStore(context)
        store.clearAll()
        store.reconcileDaily(profileId, resume = true) { emptyList() }
        store.reconcileRecruit(profileId, now) { true }
        assertTrue(store.items.value.isEmpty())
        store.upsertItems(RegularDailySchedule.buildItems(listOf(mall), now, profileId))
        store.upsertItems(listOf(buildRecruitRefreshFallbackItem(now, "other")))
        store.reconcileRecruit(profileId, now) { true }
        assertFalse(store.items.value.any { it.profileId == profileId && it.isRecruitRefreshFallback() })
        store.reconcileRecruit(profileId, now, started = true) { true }
        val fallback = store.items.value.first { it.profileId == profileId && it.isRecruitRefreshFallback() }
        assertEquals(now + 18_000_000L, fallback.triggerAtMs)
        store.setPausedAndAwait(true)
        val restored = RegularCountdownStore(context)
        restored.reconcileRecruit(profileId, now + 60_000L) { true }
        assertTrue(restored.isPaused.value)
        assertTrue(fallback in restored.items.value)
        restored.reconcileRecruit(profileId, now + 120_000L, started = true) { true }
        assertTrue(fallback in restored.items.value)
        restored.clearAll()
        restored.reconcileDaily(profileId, resume = true) { emptyList() }
    }

    /** 老运行队列缺公招时补挂；真实栏位、执行中、取消勾选及清空均不得错误补挂。 */
    @Test fun recruitReconcilePreservesRealSlotsInFlightAndClear() = runTest {
        val store = RegularCountdownStore(context())
        store.clearAll()
        store.reconcileDaily(profileId, resume = true) { emptyList() }
        val harvest = RegularCountdownItem("harvest", RegularCountdownModule.INFRAST, 0,
            triggerAtMs = now + 60_000L, recordedAtMs = now, profileId = profileId)
        store.upsertItems(listOf(harvest))
        store.reconcileRecruit(profileId, now) { false }
        assertEquals(listOf(harvest), store.items.value)
        store.reconcileRecruit(profileId, now) { true }
        val fallback = store.items.value.first { it.isRecruitRefreshFallback() }
        store.consumeToInFlight(setOf(fallback.id), profileId)
        store.reconcileRecruit(profileId, now + 1_000L) { true }
        assertEquals(listOf(harvest), store.items.value)
        store.clearInFlight()
        val slot = fallback.copy(id = "RECRUIT_2", slotIndex = 2, actionType = "", starLevel = 4)
        store.replaceModuleItems(RegularCountdownModule.RECRUIT, listOf(slot), profileId)
        store.reconcileRecruit(profileId, now + 2_000L) { true }
        assertEquals(listOf(harvest, slot), store.items.value)
        store.replaceModuleItems(RegularCountdownModule.RECRUIT, listOf(fallback), profileId)
        store.reconcileRecruit(profileId, now) { false }
        assertEquals(listOf(harvest), store.items.value)
        store.clearAll()
        store.reconcileRecruit(profileId, now, started = true) { true }
        store.replaceModuleItems(RegularCountdownModule.RECRUIT, listOf(fallback), profileId)
        assertTrue(store.items.value.isEmpty())
        store.reconcileDaily(profileId, resume = true) { emptyList() }
    }

    /** 初次补齐四槽位，反复对账不移动失败重试或暂停积压。 */
    @Test fun initialReconcileAndTimeEditPreserveOtherSlots() = runTest {
        val store = RegularCountdownStore(context())
        val desired = RegularDailySchedule.buildItems(listOf(mall, award), now, profileId)
        store.reconcileDaily(profileId) { desired }
        assertEquals(4, store.items.value.size)
        val overdue = desired.map { it.copy(triggerAtMs = now - 1_000L) }
        store.upsertItems(overdue)
        store.setPausedAndAwait(true)
        store.reconcileDaily(profileId) { desired }
        assertEquals(overdue.sortedBy { it.triggerAtMs }, store.items.value)
        val changed = mall.copy(config = MallConfig(regularScheduleHour1 = 11))
        val updated = RegularDailySchedule.buildItems(listOf(changed, award), now, profileId)
        store.reconcileDaily(profileId) { updated }
        assertEquals(updated.first().triggerAtMs, store.items.value.first { it.id == desired.first().id }.triggerAtMs)
        assertEquals(overdue.drop(1), store.items.value.filter { it.id != desired.first().id })
    }

    /** 时间二、总开关和节点开关都由对账精准删除，重新开启立即补回。 */
    @Test fun switchesRemoveAndRestoreSlots() = runTest {
        val store = RegularCountdownStore(context())
        val both = RegularDailySchedule.buildItems(listOf(mall), now, profileId)
        store.reconcileDaily(profileId) { both }
        store.reconcileDaily(profileId) {
            RegularDailySchedule.buildItems(listOf(mall.copy(config = MallConfig(regularSchedule2Enabled = false))), now, profileId)
        }
        assertEquals(listOf(both.first()), store.items.value)
        for (node in listOf(mall.copy(enabled = false), mall.copy(config = MallConfig(regularScheduleEnabled = false)))) {
            store.reconcileDaily(profileId) { RegularDailySchedule.buildItems(listOf(node), now, profileId) }
            assertTrue(store.items.value.isEmpty())
            store.reconcileDaily(profileId) { both }
            assertEquals(both, store.items.value)
        }
        assertTrue(RegularDailySchedule.resumesAfterEdit(MallConfig(), MallConfig(regularScheduleHour1 = 11)))
        assertFalse(RegularDailySchedule.resumesAfterEdit(MallConfig(), MallConfig(shopping = false)))
    }

    /** 清空标志跨仓库重建保存；巡检不复活，显式开始才解除抑制。 */
    @Test fun clearSurvivesReloadAndExplicitResumeRearms() = runTest {
        val context = context()
        val store = RegularCountdownStore(context)
        val desired = RegularDailySchedule.buildItems(listOf(mall), now, profileId)
        store.reconcileDaily(profileId) { desired }
        val cleared = CompletableDeferred<Unit>()
        store.onItemsChanged = { if (store.dailyAutoArmSuppressed) cleared.complete(Unit) }
        store.clearAll()
        cleared.await()
        val restored = RegularCountdownStore(context)
        restored.reconcileDaily(profileId) { desired }
        assertTrue(restored.dailyAutoArmSuppressed)
        assertTrue(restored.items.value.isEmpty())
        restored.reconcileDaily(profileId, resume = true) { desired }
        assertFalse(restored.dailyAutoArmSuppressed)
        assertEquals(desired, restored.items.value)
        restored.clearAll()
        restored.reconcileDaily(profileId, resume = true) { desired }
        assertFalse(restored.dailyAutoArmSuppressed)
        assertEquals(desired, restored.items.value)
    }

    /** 执行中的槽位不重复补挂；取消后即使旧回调试图续挂，也不能写回。 */
    @Test fun inFlightReconcileAndCancellationRejectStaleCompletion() = runTest {
        val store = RegularCountdownStore(context())
        val desired = RegularDailySchedule.buildItems(listOf(mall), now, profileId)
        val item = desired.first()
        store.reconcileDaily(profileId) { desired }
        store.consumeToInFlight(setOf(item.id), profileId)
        store.reconcileDaily(profileId) { desired }
        assertEquals(listOf(desired.last()), store.items.value)
        val next = item.copy(triggerAtMs = item.triggerAtMs + 86_400_000L)
        store.finishDaily(item) { next }
        store.reconcileDaily(profileId) { desired }
        assertEquals(next, store.items.value.first { it.id == item.id })
        assertFalse(store.consumeToInFlight(setOf(item.id), profileId, item))
        assertTrue(store.consumeToInFlight(setOf(next.id), profileId, next))
        store.reconcileDaily(profileId) { emptyList() }
        var called = false
        store.finishDaily(next) {
            called = true
            item
        }
        assertFalse(called)
        assertTrue(store.items.value.isEmpty())
        assertNull(RegularDailySchedule.currentItem(item, listOf(mall.copy(enabled = false)), now))
    }

    /** 时区切换只在强制对账时重算每日墙上时钟，普通巡检保持绝对时刻。 */
    @Test fun timezoneRecomputeChangesWallClockOnlyWhenForced() = runTest {
        val originalZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val store = RegularCountdownStore(context())
            val before = RegularDailySchedule.buildItems(listOf(mall), now, profileId)
            // DataStore 委托在同一测试进程复用实例，先覆盖前序用例留下的其他时区槽位。
            store.reconcileDaily(profileId, forceRecompute = true) { before }
            assertEquals("首次对账应保存上海时刻", before, store.items.value)
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            val after = RegularDailySchedule.buildItems(listOf(mall), now, profileId)
            assertTrue(RegularDailySchedule.matches(before.first(), after.first()))
            store.reconcileDaily(profileId) { after }
            assertEquals(before, store.items.value)
            store.reconcileDaily(profileId, forceRecompute = true) { after }
            assertEquals(after, store.items.value)
            assertNotEquals(before.first().triggerAtMs, after.first().triggerAtMs)
        } finally {
            TimeZone.setDefault(originalZone)
        }
    }
}
