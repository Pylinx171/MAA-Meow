package com.aliothmoon.maameow.domain.service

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

    /** 固定时区构造时间，避免测试依赖运行机器的时钟和时区。 */
    private fun epochOf(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute, second)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

    /** 04:00 整点切换游戏日，前一秒仍属于昨日。 */
    @Test
    fun `gameDayOf splits cleanly at 04_00`() {
        val beforeReset = epochOf(2026, 12, 10, 3, 59, 59)
        val atReset = epochOf(2026, 12, 10, 4, 0, 0)
        assertEquals("2026-12-09", RegularDailyLogStore.gameDayOf(beforeReset, zone))
        assertEquals("2026-12-10", RegularDailyLogStore.gameDayOf(atReset, zone))
    }

    /** 用临时文件验证真实序列化、重启恢复与跨日删除。 */
    @Test
    fun `append and reload preserves same-day order and clears after 04_00`() {
        val dir = tempFolder.newFolder("gui")
        val t1 = epochOf(2026, 12, 10, 8, 0)
        val t2 = epochOf(2026, 12, 10, 12, 30)
        val store1 = RegularDailyLogStore(dir, zone)
        store1.append(
            listOf(
                RegularDailyLogStore.Entry(id = 1L, time = t1, content = "第一轮收菜", level = "INFO", kind = "NORMAL"),
                RegularDailyLogStore.Entry(id = 2L, time = t2, content = "赠送线索 3 给 博士#1234", level = "INFO"),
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

    /** 手动清空同时移除持久化记录。 */
    @Test
    fun `clear removes persisted file`() {
        val dir = tempFolder.newFolder("gui_clear")
        val now = epochOf(2026, 12, 10, 10, 0)
        val store = RegularDailyLogStore(dir, zone)
        store.append(listOf(RegularDailyLogStore.Entry(id = 9L, time = now, content = "待清空日志", level = "MESSAGE")), nowMillis = now)
        assertEquals(1, store.loadToday(nowMillis = now).size)
        store.clear()
        assertTrue(store.loadToday(nowMillis = now).isEmpty())
    }

    /** 纯内存验证：午夜不清空，04:00 前一毫秒保留，整点清空。 */
    @Test
    fun `in memory logs clear exactly at next 04_00`() {
        val start = epochOf(2026, 12, 10, 12, 0)
        val reset = epochOf(2026, 12, 11, 4, 0)
        val entry = RegularDailyLogStore.Entry(id = 1L, time = start, level = "INFO", content = "收菜")
        val initial = RegularDailyLogStore.mergeForDay(emptyList(), listOf(entry),
            RegularDailyLogStore.gameDayOf(start, zone))
        for (now in listOf(epochOf(2026, 12, 11, 0, 0), reset - 1)) {
            assertEquals(initial, RegularDailyLogStore.mergeForDay(initial, emptyList(),
                RegularDailyLogStore.gameDayOf(now, zone)))
        }
        assertTrue(RegularDailyLogStore.mergeForDay(initial, emptyList(),
            RegularDailyLogStore.gameDayOf(reset, zone)).isEmpty())
        assertEquals(1L, RegularDailyLogStore.millisUntilReset(reset - 1, zone))
        assertEquals(86_400_000L, RegularDailyLogStore.millisUntilReset(reset, zone))
    }

    /** 纯内存验证多批追加稳定保序；时间戳相同也不能颠倒回调顺序。 */
    @Test
    fun `in memory append preserves batch order and caps oldest entries`() {
        val entries = (1L..4L).map {
            RegularDailyLogStore.Entry(id = it, time = 1000L, level = "INFO", content = "日志$it")
        }
        val first = RegularDailyLogStore.mergeForDay(emptyList(), entries.take(2), "2026-12-10")
        val all = RegularDailyLogStore.mergeForDay(first, entries.drop(2), "2026-12-10")
        assertEquals(listOf(1L, 2L, 3L, 4L), all.map { it.id })
        assertEquals(listOf(2L, 3L, 4L), RegularDailyLogStore.mergeForDay(first,
            entries.drop(2), "2026-12-10", maxCount = 3).map { it.id })
        assertEquals(listOf(4L), RegularDailyLogStore.mergeForDay(all,
            entries.takeLast(1), "2026-12-11").map { it.id })
    }

}
