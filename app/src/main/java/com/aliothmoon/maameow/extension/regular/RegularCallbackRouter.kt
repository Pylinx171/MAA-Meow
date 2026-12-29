package com.aliothmoon.maameow.extension.regular

import android.content.Context
import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentHashMap
import timber.log.Timber

/**
 * 承接上游薄钩子，固定会话归属并串行分派回调；不构造或注入组合服务。
 * 普通页保留识别数据与赠送日志；倒计时副作用只允许来自定期页。
 */
class RegularCallbackRouter(
    private val context: Context,
    private val fallbackChain: TaskChainState,
    private val store: RegularCountdownStore,
    private val repo: InfrastTeamRepository,
    private val handler: RegularInfrastCallbackHandler,
    private val logger: MaaSessionLogger,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val applyDrone: (Int, String) -> Boolean = { _, _ -> false },
) {
    /** 捕获启动时的配置，后续切档与改配置不能重定向已排队的回调。 */
    data class Session(val profileId: String, val isRegular: Boolean, val config: InfrastConfig?)
    @Volatile private var session: Session? = null
    private var worker: Job? = null
    private var events: Channel<suspend (Session) -> Unit>? = null
    private val droneRefresh = ConcurrentHashMap<Int, () -> String>()

    /** 清理上一轮登记并取消其尚未完成的挂起任务，不让旧任务进入新会话。 */
    fun resetSession() {
        session = null
        worker?.cancel()
        events?.close()
        events = null
        droneRefresh.clear()
    }

    /** 由上游已捕获的配置档解析页面归属，不读取当前界面页签。 */
    fun bindSession(profileId: String) {
        val chain = TaskChainState.ownerOfProfile(profileId) ?: fallbackChain
        val nodes = chain.profiles.value.firstOrNull { it.id == profileId }?.chain.orEmpty()
        bindSession(Session(profileId, chain.isRegularWeeding, nodes.sortedBy { it.order }
            .firstOrNull { it.enabled && it.config is InfrastConfig }?.config as? InfrastConfig))
    }

    /** 明确的会话值也便于纯内存测试，不需要搭建界面或设备替身。 */
    internal fun bindSession(bound: Session) {
        resetSession()
        val queue = Channel<suspend (Session) -> Unit>(Channel.UNLIMITED)
        events = queue
        worker = scope.launch {
            for (block in queue) {
                if (session !== bound) continue
                try { block(bound) }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) { Timber.e(error, "RegularCallback: event failed profile=%s", bound.profileId) }
            }
        }
        // 最后发布归属，确保回调线程看到会话时也能看到对应队列。
        session = bound
    }

    /** 只登记参数重算器，库存识别失败不能触发参数覆盖。 */
    fun registerDroneRefresh(taskId: Int, params: () -> String) { droneRefresh[taskId] = params }

    /** 调用方必须传入真实写回结果；成功后同步重算尚未执行的无人机参数，返回前完成覆盖以免 Core 已进入后续基建。 */
    fun onDepotWritten(success: Boolean) {
        if (!success) return
        val bound = session ?: return
        for ((id, params) in droneRefresh.toMap()) {
            if (session !== bound) return
            val json = try { params() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { Timber.e(error, "RegularDrone: rebuild failed task=%d", id); continue }
            val applied = runCatching { applyDrone(id, json) }.getOrDefault(false)
            logger.appendToFileOnly("[RegularDrone] afterDepot task=$id applied=$applied params=$json")
            droneRefresh.remove(id, params)
        }
    }

    /** 识别已知事件后消费；未知事件留给上游。排队前复制 JSON，避免原回调对象被复用。 */
    fun onExtraInfo(what: String, details: JSONObject?): Boolean {
        if (what !in EVENTS) return false
        val copy = details?.let { JSONObject.parseObject(it.toJSONString()) }
        enqueue { bound ->
            when (what) {
                "ClueReciprocitySent" -> logClueSent(copy)
                "ProductOfFacility" -> recordProduct(copy, bound)
                "RegularHarvestQueueRotated" -> append(context.getString(R.string.regular_harvest_queue_rotated_log))
                "RegularRecruitCountdowns" -> if (bound.isRegular) recruit(copy, bound)
                "RegularInfrastHarvestDone" -> if (bound.isRegular) harvest(bound)
                else -> handler.handle(what, copy, bound)
            }
        }
        return true
    }

    /** 单消费者保持回调顺序；取消和归属校验共同保护跨会话的挂起队列。 */
    private fun enqueue(block: suspend (Session) -> Unit) {
        val bound = session ?: return
        events?.trySend { if (session === bound) block(bound) }
    }

    /** 同一赠送事件两页均可记账，模式和接收者通过三语资源呈现。 */
    private fun logClueSent(details: JSONObject?) {
        val recipient = details?.getString("recipient")?.trim().orEmpty()
        if (recipient.isEmpty()) return
        val clue = details?.getIntValue("clue") ?: 0
        val mode = context.getString(if (details?.getString("mode") == "reciprocate")
            R.string.clue_reciprocity_mode_reciprocate else R.string.clue_reciprocity_mode_fallback)
        append(if (clue in 1..7) context.getString(R.string.clue_reciprocity_sent_with_clue_log, clue, recipient, mode)
            else context.getString(R.string.clue_reciprocity_sent_log, recipient, mode))
    }

    /** 产物扫描可来自普通数据更新，只写本轮配置档，不生成定时任务。 */
    private fun recordProduct(details: JSONObject?, bound: Session) {
        val facility = when (details?.getString("facility")) {
            "Trade" -> "贸易站"
            "Mfg" -> "制造站"
            else -> return
        }
        val index = details.getIntValue("index", -1)
        val product = details.getString("product").orEmpty()
        if (index < 0 || product.isBlank()) return
        repo.updateRoomProduct("$facility#${index + 1}", product, bound.profileId)
        logger.appendToFileOnly("[RegularDrone] product $facility#${index + 1}=$product")
    }

    /** 公招四栏位统一加缓冲；全空时写入 5 小时刷新巡检兜底，只有定期页才替换本模块倒计时。 */
    private suspend fun recruit(details: JSONObject?, bound: Session) {
        val slots = details?.getJSONArray("slots") ?: return
        val now = nowMillis()
        val items = (0 until slots.size).mapNotNull { i ->
            val obj = slots.getJSONObject(i) ?: return@mapNotNull null
            val slot = obj.getIntValue("slot")
            val remaining = obj.getIntValue("remaining_sec")
            if (slot !in 0..3 || remaining <= 0) return@mapNotNull null
            RegularCountdownItem("RECRUIT_$slot", RegularCountdownModule.RECRUIT, slot,
                starLevel = obj.getIntValue("star").takeIf { it in 3..5 } ?: 3,
                triggerAtMs = RegularWaitPolicy.computeTriggerAtMs(now, remaining), recordedAtMs = now, profileId = bound.profileId)
        }
        val nextItems = items.ifEmpty { listOf(buildRecruitRefreshFallbackItem(now, bound.profileId)) }
        store.replaceModuleItems(RegularCountdownModule.RECRUIT, nextItems, bound.profileId)
    }

    /** 收菜与无人机共用一次完成时刻，最小十分钟，不重建其他模块条目。 */
    private suspend fun harvest(bound: Session) {
        val cfg = bound.config ?: return
        if (!cfg.regularHarvestEnabled && !cfg.regularDroneEnabled) return
        val now = nowMillis()
        store.upsertItems(listOf(RegularCountdownItem("INFRAST_HARVEST", RegularCountdownModule.INFRAST, 0,
            triggerAtMs = now + cfg.regularHarvestIntervalMinutes.coerceAtLeast(10) * 60_000L,
            recordedAtMs = now, actionType = "HARVEST", profileId = bound.profileId, label = if (cfg.regularHarvestEnabled) "一键收菜" else "无人机加速")))
    }

    /** 日志进入当前会话缓冲，保持原级别与顺序。 */
    private fun append(message: String) = logger.append(LogItem(content = message, level = LogLevel.INFO))

    private companion object {
        val EVENTS = setOf("ClueReciprocitySent", "ProductOfFacility", "RegularHarvestQueueRotated",
            "RegularRecruitCountdowns", "RegularInfrastHarvestDone", "RegularInfrastTeamsScanned",
            "RegularInfrastShiftResult", "RegularFiammettaSwapResult", "RegularFiammettaReapplyResult",
            "RegularClueReciprocityDone", "RegularSecondaryShiftDone")
    }
}
