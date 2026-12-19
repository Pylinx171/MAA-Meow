package com.aliothmoon.maameow.extension.assets

import com.aliothmoon.maameow.data.repository.DepotSnapshot
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.service.FrameSnapshotter
import com.aliothmoon.maameow.maa.AsstMsg
import com.aliothmoon.maameow.maa.callback.MaaCallbackDispatcher
import com.aliothmoon.maameow.maa.callback.SetParamsErrorSignal
import io.mockk.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import javax.imageio.ImageIO
import com.alibaba.fastjson2.JSONObject
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 仅验证确定性合并和计算；网页真实加载与桥接仍需真机验收。 */
class GachaAssetsStoreTest {
    /** 精确标记与整数库存必须同时有效，缺省源石按零处理。 */
    @Test
    fun depotExactCurrencyRequiresValidExactPayload() {
        fun details(exact: Boolean, data: String) = JSONObject().apply {
            put("orundum_exact", exact)
            put("data", data)
        }
        assertEquals(210310 to 1525, parseDepotExactCurrency(details(true, """{"4003":210310,"4002":1525}""")))
        assertEquals(0 to 0, parseDepotExactCurrency(details(true, """{"4003":0}""")))
        assertEquals(12 to 0, parseDepotExactCurrency(details(true, """{"4003":12,"4002":-1}""")))
        assertNull(parseDepotExactCurrency(details(false, """{"4003":210310}""")))
        assertNull(parseDepotExactCurrency(null))
        for (data in listOf("invalid", "[]", "{}", """{"4003":-1}""", """{"4003":1.5}""",
            """{"4003":null}""", """{"4003":2147483648}""", """{"4003":"12"}""")) {
            assertNull(data, parseDepotExactCurrency(details(true, data)))
        }
    }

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
    fun missingDepotItemsPreserveOcrAndManualAndTiesFavorManual() {
        val snap = GachaAssetsSnapshot(ocrSingleTicket = 13, ocrTenTicket = 3, ticketsUpdatedAtMs = 200,
            manualSingleTicket = 7, manualTenTicket = 2, manualTicketsUpdatedAtMs = 100)
        val empty = DepotSnapshot(syncTimeMillis = 300)
        assertEquals(EffectiveGachaCounts(0, 0, 13, 3), resolveEffectiveCounts(snap, empty))
        assertEquals(EffectiveGachaCounts(0, 0, 7, 2),
            resolveEffectiveCounts(snap.copy(manualTicketsUpdatedAtMs = 200), empty))
        assertEquals(EffectiveGachaCounts(0, 0, 7, 2),
            resolveEffectiveCounts(snap.copy(manualTicketsUpdatedAtMs = 201), empty))
        val partial = empty.copy(items = mapOf("7003" to 0))
        assertEquals(EffectiveGachaCounts(0, 0, 0, 3), resolveEffectiveCounts(snap, partial))
        assertEquals(EffectiveGachaCounts(0, 0, 13, 3), resolveEffectiveCounts(
            snap.copy(manualSingleTicket = null, manualTenTicket = null, manualTicketsUpdatedAtMs = 200), empty))
    }

    @Test
    fun updateTicketsPersistsToExplicitShardAndRejectsNegativeCounts() = runBlocking {
        val prefs = MutableStateFlow(emptyPreferences())
        val store = store(prefs)
        store.updateTicketsFromOcr("capture-profile", 13, 3)
        val snap = withTimeout(3000) { store.snapshotsFor("capture-profile").first { it.ticketsUpdatedAtMs > 0 } }
        assertEquals(13, snap.ocrSingleTicket)
        assertEquals(3, snap.ocrTenTicket)
        assertEquals(0, snap.orundum)
        assertEquals(0L, snap.manualTicketsUpdatedAtMs)
        withTimeout(3000) { prefs.first { it.asMap().keys.any { k -> k.name == "gacha_assets_capture-profile" } } }
        for ((single, ten) in listOf(-1 to 3, 13 to -1)) {
            assertTrue(runCatching { store.updateTicketsFromOcr("capture-profile", single, ten) }
                .exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test
    fun depotDoneCapturesBeforeDispatchAndWritesRealTicketRecognition() = runBlocking {
        val bytes = requireNotNull(javaClass.getResourceAsStream(
            "/assets_ocr/k60_vd_1280x720_depot_all_pos_3_13.jpg")).use { it.readBytes() }
        val image = bytes.inputStream().use { ImageIO.read(it) }
        val bitmap = mockk<Bitmap>(relaxed = true)
        every { bitmap.width } returns image.width
        every { bitmap.height } returns image.height
        every { bitmap.getPixels(any(), any(), any(), any(), any(), any(), any()) } answers {
            image.getRGB(arg(3), arg(4), arg(5), arg(6), firstArg<IntArray>(), arg(1), arg(2)); Unit
        }
        val target = store(MutableStateFlow(emptyPreferences()))
        val capture = mockk<FrameSnapshotter> { every { captureJpeg() } returns bytes }
        val subTask = mockk<com.aliothmoon.maameow.maa.callback.SubTaskHandler>(relaxed = true)
        mockkStatic(BitmapFactory::class)
        mockkObject(TaskChainState.Companion)
        try {
            val owner = mockk<TaskChainState> { every { profileId } returns MutableStateFlow("captured") }
            every { TaskChainState.executionState } returns owner
            every { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) } returns bitmap
            val dispatcher = MaaCallbackDispatcher(mockk(relaxed = true), mockk(relaxed = true),
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), subTask,
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
                SetParamsErrorSignal(), capture, target)
            for (json in listOf("""{"taskchain":"Depot","details":{"done":false}}""",
                """{"taskchain":"Fight","details":{"done":true}}""")) {
                dispatcher.onEvent(AsstMsg.SubTaskExtraInfo.value, json)
            }
            verify(exactly = 0) { capture.captureJpeg() }
            clearMocks(subTask)
            // 同步分发模拟执行档已切换，异步识别仍必须写抓帧时的档案。
            every { subTask.onSubTaskExtraInfo(any()) } answers {
                every { TaskChainState.executionState } returns null
            }
            dispatcher.onEvent(AsstMsg.SubTaskExtraInfo.value,
                """{"taskchain":"Depot","details":{"done":true}}""")
            val snap = withTimeout(3000) { target.snapshotsFor("captured").first { it.ticketsUpdatedAtMs > 0 } }
            assertEquals(13, snap.ocrSingleTicket)
            assertEquals(3, snap.ocrTenTicket)
            verifyOrder { capture.captureJpeg(); subTask.onSubTaskExtraInfo(any()) }
        } finally {
            unmockkObject(TaskChainState.Companion)
            unmockkStatic(BitmapFactory::class)
        }
    }

    /** 小工具无执行档、一键长草执行档及显式普通档都同步首页订阅的定期档。 */
    @Test
    fun nonRegularOcrAlsoUpdatesActiveRegularProfile() = runBlocking {
        mockkObject(TaskChainState.Companion)
        try {
            val normal = mockk<TaskChainState>(relaxed = true) {
                every { profileId } returns MutableStateFlow("normal")
                every { isRegularWeeding } returns false
            }
            every { TaskChainState.ownerOfProfile(any()) } returns normal
            every { TaskChainState.regularWeedingActiveProfileId() } returns "regular-active"
            for ((explicit, execution) in listOf(null to null, null to normal, "normal" to null)) {
                every { TaskChainState.executionState } returns execution
                val assets = store(MutableStateFlow(emptyPreferences()))
                assets.updateTicketsFromOcr(explicit, 13, 3)
                assets.updateCurrencyFromOcr(explicit, 209510, 1525)
                val regular = assets.snapshotsFor("regular-active").first()
                val original = assets.snapshotsFor(if (explicit == null && execution == null) "active" else "normal").first()
                assertEquals(original, regular)
                assertEquals(13, regular.ocrSingleTicket)
                assertEquals(3, regular.ocrTenTicket)
                assertEquals(209510, regular.orundum)
                assertTrue(regular.ticketsUpdatedAtMs > 0)
                assets.updateManualCounts("normal", 1, 2, 3, 4)
                assets.updateYituliuSummary("normal", "pool", "summary")
                assertEquals(regular, assets.snapshotsFor("regular-active").first())
            }
        } finally { unmockkObject(TaskChainState.Companion) }
    }

    /** 正在执行的定期档即使不是当前活跃档，也不能把 OCR 结果串到另一档。 */
    @Test
    fun regularOcrNeverUpdatesAnotherActiveRegularProfile() = runBlocking {
        mockkObject(TaskChainState.Companion)
        try {
            val regular = mockk<TaskChainState>(relaxed = true) {
                every { profileId } returns MutableStateFlow("regular-running")
                every { isRegularWeeding } returns true
            }
            every { TaskChainState.ownerOfProfile(any()) } returns regular
            every { TaskChainState.regularWeedingActiveProfileId() } returns "regular-active"
            every { TaskChainState.executionState } returns regular
            val assets = store(MutableStateFlow(emptyPreferences()))
            for (explicit in listOf(null, "regular-running")) {
                assets.updateTicketsFromOcr(explicit, 13, 3)
                assets.updateCurrencyFromOcr(explicit, 600, 4)
                assertEquals(13, assets.snapshotsFor("regular-running").first().ocrSingleTicket)
                assertEquals(GachaAssetsSnapshot(), assets.snapshotsFor("regular-active").first())
            }
        } finally { unmockkObject(TaskChainState.Companion) }
    }

    /** 只替代偏好存储 IO；分片路由、序列化和资产更新均走生产实现。 */
    private fun store(prefs: MutableStateFlow<Preferences>): GachaAssetsStore {
        val dataStore = object : DataStore<Preferences> {
            override val data = prefs
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(prefs.value).also { prefs.value = it }
        }
        val owner = mockk<TaskChainState>(relaxed = true) {
            every { profileId } returns MutableStateFlow("active")
            every { isLoaded } returns MutableStateFlow(true)
            every { profiles } returns MutableStateFlow(emptyList())
        }
        return GachaAssetsStore(dataStore, owner)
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
