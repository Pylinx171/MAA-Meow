package com.aliothmoon.maameow.extension.assets

import com.aliothmoon.maameow.data.repository.DepotSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 仅验证确定性合并和计算；网页真实加载与桥接仍需真机验收。 */
class GachaAssetsStoreTest {
    @Test
    fun estimateFloorsEachCurrencyBeforeCombining() {
        assertEquals(0, estimateLocalDraws(EffectiveGachaCounts(0, 0, 0, 0)))
        assertEquals(0, estimateLocalDraws(EffectiveGachaCounts(599, 3, 0, 0)))
        assertEquals(2, estimateLocalDraws(EffectiveGachaCounts(600, 4, 0, 0)))
        assertEquals(1, estimateLocalDraws(EffectiveGachaCounts(1199, 0, 0, 0)))
        assertEquals(25, estimateLocalDraws(EffectiveGachaCounts(1200, 10, 0, 2)))
        assertEquals(23, estimateLocalDraws(EffectiveGachaCounts(0, 0, 3, 2)))
    }

    @Test
    fun newerDepotReplacesBothManualTickets() {
        val snap = GachaAssetsSnapshot(orundum = 600, originium = 4,
            manualSingleTicket = 8, manualTenTicket = 9, manualTicketsUpdatedAtMs = 100)
        val depot = DepotSnapshot(items = mapOf("7003" to 2, "7004" to 3), syncTimeMillis = 101)
        assertEquals(EffectiveGachaCounts(600, 4, 2, 3), resolveEffectiveCounts(snap, depot))
        assertEquals(EffectiveGachaCounts(600, 4, 8, 9),
            resolveEffectiveCounts(snap, depot.copy(syncTimeMillis = 99)))
        assertEquals(EffectiveGachaCounts(600, 4, 8, 9),
            resolveEffectiveCounts(snap, depot.copy(syncTimeMillis = 100)))
    }

    @Test
    fun missingManualValuesIndividuallyFallBackToDepot() {
        val depot = DepotSnapshot(items = mapOf("7003" to 2, "7004" to 3), syncTimeMillis = 10)
        val snap = GachaAssetsSnapshot(manualSingleTicket = 0, manualTicketsUpdatedAtMs = 20)
        assertEquals(EffectiveGachaCounts(0, 0, 0, 3), resolveEffectiveCounts(snap, depot))
        assertEquals(EffectiveGachaCounts(0, 0, 2, 0), resolveEffectiveCounts(
            snap.copy(manualSingleTicket = null, manualTenTicket = 0), depot))
        assertEquals(EffectiveGachaCounts(0, 0, 0, 0),
            resolveEffectiveCounts(GachaAssetsSnapshot(), DepotSnapshot()))
    }

    @Test
    fun mergeScriptUsesFourNumericFieldsAndPreservesOtherSettings() {
        val js = buildLastSettingsMergeJs(EffectiveGachaCounts(600, 4, 2, 3))
        assertTrue(js.startsWith("(function()"))
        assertTrue(js.endsWith("})();"))
        listOf("existOrundum:600", "existOriginium:4", "existGachaTicket:2", "existTenGachaTicket:3")
            .forEach { assertTrue(js.contains(it)) }
        assertTrue(js.contains("JSON.parse(localStorage.getItem(\"LastSettings\")"))
        assertTrue(js.contains("obj[k] = next[k]"))
        assertTrue(js.contains("localStorage.setItem(\"LastSettings\", JSON.stringify(obj))"))
        assertTrue(js.contains("return \"RELOAD\""))
        assertTrue(js.contains("return \"OK\""))
        assertFalse(js.contains("localStorage.clear"))
    }
}
