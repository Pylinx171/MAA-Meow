package com.aliothmoon.maameow.extension.assets

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.data.repository.DepotSnapshot
import com.aliothmoon.maameow.data.repository.ProfileShardStore
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlin.math.floor

/** 单个配置档的攒抽资产；货币、手改票券和网页摘要各自保留更新时间。 */
@Serializable
data class GachaAssetsSnapshot(
    val orundum: Int = 0,
    val originium: Int = 0,
    val manualSingleTicket: Int? = null,
    val manualTenTicket: Int? = null,
    val manualTicketsUpdatedAtMs: Long = 0L,
    val yituliuSummary: String = "",
    val yituliuPoolName: String = "",
    val summaryUpdatedAtMs: Long = 0L,
    val currencyUpdatedAtMs: Long = 0L,
    val ocrSingleTicket: Int? = null,
    val ocrTenTicket: Int? = null,
    val ticketsUpdatedAtMs: Long = 0L,
    val monthlyCardDays: Int? = null,
    val monthlyCardUpdatedAtMs: Long = 0L,
    val idInfoPackDays: Int? = null,
    val idInfoPackClaimed: Boolean = false,
    val idInfoPackUpdatedAtMs: Long = 0L,
)

/** 按票券来源优先级合并后，供本地估算和网页注入使用的库存。 */
@Serializable
data class EffectiveGachaCounts(
    val orundum: Int,
    val originium: Int,
    val singleTicket: Int,
    val tenTicket: Int,
)

/** 缺项仓库不参与竞争；同刻手改优先，OCR 不影响货币与网页摘要。 */
fun resolveEffectiveCounts(snap: GachaAssetsSnapshot, depot: DepotSnapshot): EffectiveGachaCounts {
    fun ticket(id: String, manual: Int?, ocr: Int?): Int {
        val latest = maxOf(snap.manualTicketsUpdatedAtMs, snap.ticketsUpdatedAtMs)
        if (depot.items.containsKey(id) && depot.syncTimeMillis > latest) return depot.countOf(id)
        if (snap.manualTicketsUpdatedAtMs >= snap.ticketsUpdatedAtMs && manual != null) return manual
        if (snap.ticketsUpdatedAtMs > 0 && ocr != null) return ocr
        return depot.countOf(id)
    }
    return EffectiveGachaCounts(snap.orundum, snap.originium,
        ticket("7003", snap.manualSingleTicket, snap.ocrSingleTicket),
        ticket("7004", snap.manualTenTicket, snap.ocrTenTicket))
}

/** 只有内核确认弹框精确读数时才更新货币，拒绝缺项、非整数和溢出值。 */
fun parseDepotExactCurrency(details: JSONObject?): Pair<Int, Int>? = runCatching {
    if (details?.getBooleanValue("orundum_exact") != true) return null
    val obj = JSON.parseObject(details.getString("data")) ?: return null
    val raw = obj["4003"]
    if (raw !is Byte && raw !is Short && raw !is Int && raw !is Long &&
        raw !is java.math.BigInteger) return null
    if (raw.toString().toIntOrNull() == null) return null
    val orundum = obj.getIntValue("4003", -1)
    if (orundum < 0) return null
    val originium = obj.getIntValue("4002", 0).coerceAtLeast(0)
    orundum to originium
}.getOrNull()

/** 本地只估算当前库存，不替代一图流包含未来收入与支出的预算。 */
fun estimateLocalDraws(counts: EffectiveGachaCounts): Int =
    counts.orundum / 600 + floor(counts.originium * 0.3).toInt() +
        counts.singleTicket + counts.tenTicket * 10

/** 只注入整数字面量；合并四项库存，保留网页内月卡、预算等其他设置。 */
fun buildLastSettingsMergeJs(counts: EffectiveGachaCounts): String = """
    (function() {
        var obj = {};
        try { obj = JSON.parse(localStorage.getItem("LastSettings") || "{}"); } catch (e) {}
        if (!obj || typeof obj !== "object" || Array.isArray(obj)) obj = {};
        var next = {existOrundum:${counts.orundum},existOriginium:${counts.originium},
            existGachaTicket:${counts.singleTicket},existTenGachaTicket:${counts.tenTicket}};
        var changed = Object.keys(next).some(function(k) { return obj[k] !== next[k]; });
        if (!changed) return "OK";
        Object.keys(next).forEach(function(k) { obj[k] = next[k]; });
        localStorage.setItem("LastSettings", JSON.stringify(obj));
        return "RELOAD";
    })();
""".trimIndent()

/** 按配置档持久化资产；页面显式传档案，后台识别可回退至当前活跃档。 */
class GachaAssetsStore(store: DataStore<Preferences>, taskChainState: TaskChainState) {
    private val shards = ProfileShardStore(
        store = store, taskChainState = taskChainState, keyPrefix = "gacha_assets_",
        serializer = GachaAssetsSnapshot.serializer(), empty = ::GachaAssetsSnapshot,
    )

    val isLoaded get() = shards.isLoaded

    val allSnapshots get() = shards.all

    val snapshot get() = shards.snapshot

    /** 读取指定配置档的资产快照；未指定时回退当前活跃档。 */
    fun snapshotOf(profileId: String?): GachaAssetsSnapshot =
        if (profileId.isNullOrEmpty()) snapshot.value
        else shards.all.value[profileId] ?: GachaAssetsSnapshot()

    fun snapshotsFor(profileId: String) = shards.all.map { it[profileId] ?: GachaAssetsSnapshot() }

    fun start() = shards.start()

    /** 手改四项库存时统一打时间戳，使票券能与下一次仓库全量扫描比较。 */
    fun updateManualCounts(
        profileId: String?, orundum: Int, originium: Int, singleTicket: Int, tenTicket: Int,
    ) {
        require(listOf(orundum, originium, singleTicket, tenTicket).all { it >= 0 })
        val now = System.currentTimeMillis()
        update(profileId) {
            it.copy(orundum = orundum, originium = originium, manualSingleTicket = singleTicket,
                manualTenTicket = tenTicket, manualTicketsUpdatedAtMs = now, currencyUpdatedAtMs = now)
        }
    }

    /** 货币识别不能覆盖手改票券或已保存的网页预算。 */
    fun updateCurrencyFromOcr(profileId: String?, orundum: Int, originium: Int) {
        require(orundum >= 0 && originium >= 0)
        val now = System.currentTimeMillis()
        updateOcr(profileId) { it.copy(orundum = orundum, originium = originium, currencyUpdatedAtMs = now) }
    }

    /** 仓库全部页 OCR 只写票券，按抓帧时确定的执行档归属更新。 */
    fun updateTicketsFromOcr(profileId: String?, singleTicket: Int, tenTicket: Int) {
        require(singleTicket >= 0 && tenTicket >= 0)
        val now = System.currentTimeMillis()
        updateOcr(profileId) { it.copy(ocrSingleTicket = singleTicket, ocrTenTicket = tenTicket,
            ticketsUpdatedAtMs = now) }
    }

    /** 采购中心组合包扫描回写；仅覆写本次勾选并扫描到的项，未扫项保持原值。 */
    fun updatePackCountdownsFromScan(profileId: String?, result: MallPackCountdownResult) {
        val now = System.currentTimeMillis()
        updateOcr(profileId) { snap ->
            snap.copy(
                monthlyCardDays = result.monthlyCardDays ?: snap.monthlyCardDays,
                monthlyCardUpdatedAtMs = if (result.monthlyCardDays != null) now else snap.monthlyCardUpdatedAtMs,
                idInfoPackDays = result.idInfoPackDays ?: snap.idInfoPackDays,
                idInfoPackClaimed = result.idInfoPackClaimed ?: snap.idInfoPackClaimed,
                idInfoPackUpdatedAtMs = if (result.idInfoPackDays != null) now else snap.idInfoPackUpdatedAtMs,
            )
        }
    }

    /** 首页手动补录或修正月卡与 ID 信息更新礼包倒计时。 */
    fun updatePackCountdownsManual(
        profileId: String?,
        monthlyCardDays: Int?,
        idInfoPackDays: Int?,
        idInfoPackClaimed: Boolean,
    ) {
        val now = System.currentTimeMillis()
        update(profileId) { snap ->
            snap.copy(
                monthlyCardDays = monthlyCardDays,
                monthlyCardUpdatedAtMs = if (monthlyCardDays != null) now else 0L,
                idInfoPackDays = idInfoPackDays,
                idInfoPackClaimed = idInfoPackClaimed,
                idInfoPackUpdatedAtMs = if (idInfoPackDays != null) now else 0L,
            )
        }
    }

    /** 网页暂无摘要时保留旧值，避免加载过程中的空 DOM 清空卡片。 */
    fun updateYituliuSummary(profileId: String?, poolName: String, summary: String) {
        if (summary.isBlank()) return
        val now = System.currentTimeMillis()
        update(profileId) {
            if (it.yituliuPoolName == poolName && it.yituliuSummary == summary) it
            else it.copy(yituliuPoolName = poolName, yituliuSummary = summary, summaryUpdatedAtMs = now)
        }
    }

    /** 非定期入口同步当前定期档；定期任务只写执行档，避免不同定期配置互串。 */
    private fun updateOcr(profileId: String?, transform: (GachaAssetsSnapshot) -> GachaAssetsSnapshot) {
        val target = profileId?.takeIf { it.isNotEmpty() }
            ?: TaskChainState.executionState?.profileId?.value?.takeIf { it.isNotEmpty() }
        if (target != null) shards.mutate(target, transform) else shards.mutate(transform)
        if (target == null || TaskChainState.ownerOfProfile(target)?.isRegularWeeding != true) {
            TaskChainState.regularWeedingActiveProfileId()?.takeIf { it != target }?.let {
                shards.mutate(it, transform)
            }
        }
    }

    private fun update(profileId: String?, transform: (GachaAssetsSnapshot) -> GachaAssetsSnapshot) {
        // 未显式指定档案时优先使用实际执行档案，避免跨任务链写入错误分片。
        val target = profileId?.takeIf { it.isNotEmpty() }
            ?: TaskChainState.executionState?.profileId?.value?.takeIf { it.isNotEmpty() }
        if (target != null) shards.mutate(target, transform) else shards.mutate(transform)
    }

    companion object {
        private val Context.gachaAssetsStore: DataStore<Preferences> by preferencesDataStore(
            name = "gacha_assets",
            corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        )

        /** 复用进程内唯一的 DataStore 实例，避免同文件多实例写入。 */
        fun create(context: Context, taskChainState: TaskChainState) =
            GachaAssetsStore(context.gachaAssetsStore, taskChainState)
    }
}
