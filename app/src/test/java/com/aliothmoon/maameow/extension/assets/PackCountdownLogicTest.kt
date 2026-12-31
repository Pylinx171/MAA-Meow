package com.aliothmoon.maameow.extension.assets

import com.alibaba.fastjson2.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** 验证月卡与 ID 信息更新礼包的 04:00 换日推演与回调载荷解析。 */
class PackCountdownLogicTest {

    private val cnZone = ZoneId.of("UTC+8")

    private fun ms(y: Int, m: Int, d: Int, h: Int, min: Int): Long =
        ZonedDateTime.of(y, m, d, h, min, 0, 0, cnZone).toInstant().toEpochMilli()

    @Test
    fun computeRemainingServerDays_respectsFourAmReset() {
        val synced = ms(2026, 12, 30, 23, 0)
        // 次日 03:59 尚未跨过凌晨 4 点，不扣减天数。
        assertEquals(10, computeRemainingServerDays(10, synced, ms(2026, 12, 31, 3, 59), cnZone))
        // 次日 04:00 跨日扣减 1 天。
        assertEquals(9, computeRemainingServerDays(10, synced, ms(2026, 12, 31, 4, 0), cnZone))
        // 超过剩余天数后归零，不出现负数。
        assertEquals(0, computeRemainingServerDays(2, synced, ms(2027, 1, 5, 10, 0), cnZone))
        // 未同步返回 null，未生效(-1)原样保持。
        assertNull(computeRemainingServerDays(null, synced, ms(2026, 12, 31, 10, 0), cnZone))
        assertEquals(-1, computeRemainingServerDays(-1, synced, ms(2026, 12, 31, 10, 0), cnZone))
    }

    @Test
    fun parseMallPackCountdown_handlesPartialAndInvalidPayloads() {
        assertNull(parseMallPackCountdown(null))
        assertNull(parseMallPackCountdown(JSONObject()))
        val onlyMonthly = JSONObject().apply {
            put("monthly_card_scanned", true)
            put("monthly_card_days", 28)
            put("id_info_pack_scanned", false)
        }
        assertEquals(MallPackCountdownResult(monthlyCardDays = 28), parseMallPackCountdown(onlyMonthly))
        val both = JSONObject().apply {
            put("monthly_card_scanned", true)
            put("monthly_card_days", -1)
            put("id_info_pack_scanned", true)
            put("id_info_pack_days", 120)
            put("id_info_pack_claimed", true)
        }
        assertEquals(
            MallPackCountdownResult(monthlyCardDays = -1, idInfoPackDays = 120, idInfoPackClaimed = true),
            parseMallPackCountdown(both),
        )
    }
}
