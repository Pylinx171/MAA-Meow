package com.aliothmoon.maameow.extension

import org.junit.Assert.assertEquals
import org.junit.Test

/** 礼尚往来好友名称遮罩格式化单元测试。 */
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
}
