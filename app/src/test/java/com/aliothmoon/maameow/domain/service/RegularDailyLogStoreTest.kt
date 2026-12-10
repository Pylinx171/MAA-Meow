package com.aliothmoon.maameow.domain.service

import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.model.LogKind
import com.aliothmoon.maameow.data.model.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 定期除草当日日志持久化（04:00 游戏日重置、重启恢复、手动清空）单元测试。
 */
class RegularDailyLogStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val zone = ZoneId.of("Asia/Shanghai")

    private fun epochOf(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute, second)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

    @Test
    fun `gameDayOf splits cleanly at 04_00`() {
        val beforeReset = epochOf(2026, 12, 10, 3, 59, 59)
        val atReset = epochOf(2026, 12, 10, 4, 0, 0)
        assertEquals("2026-12-09", RegularDailyLogStore.gameDayOf(beforeReset, zone))
        assertEquals("2026-12-10", RegularDailyLogStore.gameDayOf(atReset, zone))
    }

    @Test
    fun `append and reload preserves same-day order and clears after 04_00`() {
        val dir = tempFolder.newFolder("gui")
        val t1 = epochOf(2026, 12, 10, 8, 0)
        val t2 = epochOf(2026, 12, 10, 12, 30)
        val store1 = RegularDailyLogStore(dir, zone)
        store1.append(
            listOf(
                LogItem(id = 1L, timestampMillis = t1, content = "第一轮收菜", level = LogLevel.INFO, kind = LogKind.NORMAL),
                LogItem(id = 2L, timestampMillis = t2, content = "赠送线索 3 给 博士#1234", level = LogLevel.INFO),
            ),
            nowMillis = t2,
        )

        // 模拟应用重启后重新实例化加载当天日志
        val store2 = RegularDailyLogStore(dir, zone)
        val sameDayBeforeNextReset = epochOf(2026, 12, 11, 3, 55)
        val loaded = store2.loadToday(nowMillis = sameDayBeforeNextReset)
        assertEquals(2, loaded.size)
        assertEquals("第一轮收菜", loaded[0].content)
        assertEquals("赠送线索 3 给 博士#1234", loaded[1].content)

        // 跨过次日 04:00 后自动清空旧日志
        val afterNextReset = epochOf(2026, 12, 11, 4, 0, 1)
        val nextDayLoaded = store2.loadToday(nowMillis = afterNextReset)
        assertTrue(nextDayLoaded.isEmpty())
    }

    @Test
    fun `clear removes persisted file`() {
        val dir = tempFolder.newFolder("gui_clear")
        val now = epochOf(2026, 12, 10, 10, 0)
        val store = RegularDailyLogStore(dir, zone)
        store.append(listOf(LogItem(id = 9L, timestampMillis = now, content = "待清空日志")), nowMillis = now)
        assertEquals(1, store.loadToday(nowMillis = now).size)
        store.clear()
        assertTrue(store.loadToday(nowMillis = now).isEmpty())
    }
}
