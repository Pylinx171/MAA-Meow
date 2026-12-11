package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.repository.DepotSnapshot
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** 确定性规划回归：只验证库存/日期/产物状态，不替代真机视觉识别。 */
class RegularDronePlannerTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val day = LocalDate.of(2026, 12, 10)
    private val synced = day.atTime(4, 0).atZone(zone).toInstant().toEpochMilli()
    private val config = InfrastConfig(regularDroneEnabled = true)
    /** 构造设施产物的纯数据输入，不模拟游戏识别过程。 */
    private fun rooms(trade: String = "Money", mfg: String = "PureGold") = listOf(
        InfrastRoomTeams("贸易站#1", "贸易站1", product = trade),
        InfrastRoomTeams("制造站#1", "制造站1", product = mfg),
        InfrastRoomTeams("贸易站#2", "贸易站2", product = "SyntheticJade"),
        InfrastRoomTeams("制造站#2", "制造站2", product = "CombatRecord"),
    )
    /** 固定游戏日和库存输入，直接回归规划结果。 */
    private fun decide(c: InfrastConfig = config, gold: Int = 100, shard: Int = 100,
        r: List<InfrastRoomTeams> = rooms(), time: Long = synced) =
        RegularDronePlanner.decide(c, r, DepotSnapshot(mapOf("3003" to gold, "3141" to shard), time), day, zone)

    /** 库存等于阈值时保留首选；不足时按真实产物选择备选。 */
    @Test fun thresholdBoundaryAndMainPriority() {
        assertEquals("贸易站#1", decide(gold = 100).roomKey)
        assertEquals("制造站#1", decide(gold = 99).roomKey)
        assertEquals("贸易站#1", decide(c = config.copy(regularDroneFallbackRoomKey = "贸易站#2")).roomKey)
        assertEquals("制造站#2", decide(c = config.copy(regularDroneTargetRoomKey = "制造站#2"), gold = 0).roomKey)
    }

    /** 备选制造站的实际产物必须匹配贸易消耗品。 */
    @Test fun fallbackMustMatchActualManufacturedProduct() {
        val changed = decide(gold = 0, r = rooms(mfg = "CombatRecord"))
        assertEquals(RegularDronePlanner.Warning.CHANGE_PRODUCT, changed.warning)
        assertEquals(listOf("贸易站1", "Money", 0, 100, "制造站1", "CombatRecord"),
            listOf(changed.targetRoomName, changed.targetProduct, changed.currentStock,
                changed.threshold, changed.fallbackRoomName, changed.fallbackProduct))
        assertEquals(RegularDronePlanner.Warning.CHANGE_PRODUCT,
            decide(gold = 0, r = rooms(mfg = "")).warning)
        assertEquals("制造站#1", decide(shard = 0,
            r = rooms(trade = "SyntheticJade", mfg = "OriginStone")).roomKey)
        assertEquals(RegularDronePlanner.Warning.CHANGE_PRODUCT,
            decide(shard = 0, r = rooms(trade = "SyntheticJade")).warning)
    }

    /** 备选贸易站按自身消耗品与阈值判断，不能复用首选库存条件。 */
    @Test fun fallbackTradeUsesItsOwnItemAndThreshold() {
        val c = config.copy(regularDroneFallbackRoomKey = "贸易站#2", regularDroneFallbackThreshold = 150)
        assertEquals("贸易站#2", decide(c, gold = 0, shard = 150).roomKey)
        assertEquals(RegularDronePlanner.Warning.LOW_STOCK, decide(c, gold = 0, shard = 149).warning)
        val low = decide(c, gold = 0, shard = 149)
        assertEquals(listOf("贸易站2", "SyntheticJade", 149, 150, "", ""),
            listOf(low.targetRoomName, low.targetProduct, low.currentStock,
                low.threshold, low.fallbackRoomName, low.fallbackProduct))
        val noFallback = decide(config.copy(regularDroneFallbackRoomKey = ""), gold = 99)
        assertEquals(listOf("贸易站1", "Money", 99, 100, "", ""),
            listOf(noFallback.targetRoomName, noFallback.targetProduct, noFallback.currentStock,
                noFallback.threshold, noFallback.fallbackRoomName, noFallback.fallbackProduct))
        assertNull(decide(c, gold = 0, shard = 149).roomKey)
    }

    /** 04:00 后旧库存失效，兼容旧档空目标但不绕过当天库存检查。 */
    @Test fun dailyRefreshAtFourAndOldEmptyTarget() {
        assertEquals("贸易站#1", decide(config.copy(regularDroneTargetRoomKey = "")).roomKey)
        assertEquals(RegularDronePlanner.Warning.DEPOT, decide(time = synced - 1).warning)
        assertEquals(RegularDronePlanner.Warning.DEPOT, decide(time = 0).warning)
        assertEquals("贸易站#1", decide(time = synced).roomKey)
        val manufacturing = config.copy(regularDroneTargetRoomKey = "制造站#1", regularDroneFallbackRoomKey = "制造站#2")
        assertFalse(RegularDronePlanner.needsDailyDepotRefresh(manufacturing, rooms(), DepotSnapshot(), day, zone))
        assertEquals("制造站#1", decide(manufacturing, gold = 0, time = 0).roomKey)
        assertTrue(RegularDronePlanner.needsDailyDepotRefresh(manufacturing.copy(regularDroneFallbackRoomKey = "贸易站#2"),
            rooms(), DepotSnapshot(), day, zone))
        assertFalse(RegularDronePlanner.needsDailyDepotRefresh(config.copy(regularDroneEnabled = false), rooms(), DepotSnapshot(), day, zone))
    }

    /** 产物未知或房间缺失时保守跳过，保留可展示原因。 */
    @Test fun unknownProductAndMissingRoomsFailClosed() {
        assertEquals(RegularDronePlanner.Warning.PRODUCT, decide(r = rooms(trade = "")).warning)
        assertEquals(RegularDronePlanner.Warning.PRODUCT, decide(r = emptyList()).warning)
        assertEquals("贸易站1", decide(r = emptyList()).targetRoomName)
        assertEquals("贸易站1", decide(time = 0).targetRoomName)
        val unknownFallback = decide(config.copy(regularDroneFallbackRoomKey = "贸易站#3"), gold = 0,
            r = rooms() + InfrastRoomTeams("贸易站#3", "贸易站3"))
        assertEquals(RegularDronePlanner.Warning.PRODUCT, unknownFallback.warning)
        assertEquals("贸易站3", unknownFallback.targetRoomName)
        assertNull(decide(config.copy(regularDroneEnabled = false)).roomKey)
        assertEquals("3003", RegularDronePlanner.itemId("PureGold"))
        assertEquals("3141", RegularDronePlanner.itemId("SyntheticJade"))
        assertNull(RegularDronePlanner.itemId("Chip"))
    }
}
