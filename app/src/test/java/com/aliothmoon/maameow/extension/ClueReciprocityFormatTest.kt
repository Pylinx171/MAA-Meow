package com.aliothmoon.maameow.extension

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

/** 礼尚往来好友名称遮罩格式化与 180 天账本有效期单元测试。 */
class ClueReciprocityFormatTest {

    /** 多次赠送脱敏后仍保留次数，单次赠送只隐藏姓名。 */
    @Test
    fun `formatFriendCountEntry shows full name when unmasked and masks name with asterisks when hidden`() {
        val multi = ClueReciprocity.ClueFriendCount(name = "屋顶有猫#4455", count = 3)
        assertEquals("屋顶有猫#4455 ×3", ClueReciprocity.formatFriendCountEntry(multi, hideNames = false))
        assertEquals("********* ×3", ClueReciprocity.formatFriendCountEntry(multi, hideNames = true))

        val single = ClueReciprocity.ClueFriendCount(name = "屋顶有猫#4455", count = 1)
        assertEquals("屋顶有猫#4455", ClueReciprocity.formatFriendCountEntry(single, hideNames = false))
        assertEquals("*********", ClueReciprocity.formatFriendCountEntry(single, hideNames = true))
    }

    /** 我已赠送与我未回赠账本均按起始日满 180 天自动过滤，179 天保留。 */
    @Test
    fun `parseLedgerSummaryJson filters entries expired at 180 days and keeps active entries`() {
        val raw = """
            {
              "sent_pending": [
                {"recipient": "FriendA#1001", "sent_date": "2026-01-01"},
                {"recipient": "FriendA#1001", "sent_date": "2026-01-02"}
              ],
              "gifts": [
                {"sender": "FriendB#2002", "expires": 1768000000, "received_date": "2026-01-01"},
                {"sender": "FriendB#2002", "expires": 1768086400, "received_date": "2026-01-02"},
                {"sender": "LegacyOld#3003", "expires": 1767225600}
              ]
            }
        """.trimIndent()
        val summary = ClueReciprocity.parseLedgerSummaryJson(raw, today = LocalDate.of(2026, 6, 30))
        assertEquals(listOf(ClueReciprocity.ClueFriendCount("FriendA#1001", 1)), summary.sentPending)
        assertEquals(listOf(ClueReciprocity.ClueFriendCount("FriendB#2002", 1)), summary.receivedUnreciprocated)
    }
}
