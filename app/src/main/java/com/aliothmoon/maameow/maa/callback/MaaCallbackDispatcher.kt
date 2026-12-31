package com.aliothmoon.maameow.maa.callback

import android.content.Context
import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.models.NotificationImage
import com.aliothmoon.maameow.domain.service.CoreReportRequest
import com.aliothmoon.maameow.domain.service.GameDataReporter
import com.aliothmoon.maameow.domain.service.MaaNotificationCenter
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import com.aliothmoon.maameow.domain.service.RunTelemetry
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.maa.AsstMsg
import com.aliothmoon.maameow.maa.CallbackJsonAbbreviator
import com.aliothmoon.maameow.maa.CallbackLogPolicy
import com.aliothmoon.maameow.domain.service.FrameSnapshotter
import com.aliothmoon.maameow.extension.assets.GachaAssetsStore
import com.aliothmoon.maameow.extension.assets.DepotTicketOcr
import com.aliothmoon.maameow.extension.assets.parseDepotExactCurrency
import com.aliothmoon.maameow.extension.assets.parseMallPackCountdown
import kotlinx.coroutines.*
import timber.log.Timber

/** 核心回调只做分发，静默识别隔离在后台，避免影响任务收尾。 */
class MaaCallbackDispatcher(
    applicationContext: Context,
    private val sessionLogger: MaaSessionLogger,
    private val stateHolder: MaaExecutionStateHolder,
    private val connectionInfoHandler: ConnectionInfoHandler,
    private val taskChainHandler: TaskChainHandler,
    private val subTaskHandler: SubTaskHandler,
    private val notificationCenter: MaaNotificationCenter,
    private val gameDataReporter: GameDataReporter,
    private val telemetry: RunTelemetry,
    private val setParamsErrors: SetParamsErrorSignal,
    private val frameSnapshotter: FrameSnapshotter? = null,
    private val gachaAssetsStore: GachaAssetsStore? = null,
) {
    private val resources = applicationContext.resources
    private val ocrScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun onEvent(msg: Int, json: String?) {
        val message = AsstMsg.fromValue(msg)
        if (message == null) {
            Timber.w("收到未知消息类型: msg=$msg, json=$json")
            return
        }

        // 用格式化参数而非字符串模板：模板会在调用前无条件拼接整份 json
        // （SubTaskExtraInfo 携带识别结果时可达数百 KB），而这里在回调热路径上
        if (CallbackLogPolicy.shouldLog(msg)) {
            Timber.d("onEvent: msg=%s, json=%s", message, CallbackJsonAbbreviator.abbreviate(json))
        }

        // 解析 JSON details
        val details: JSONObject? = try {
            if (json.isNullOrBlank()) null else JSON.parseObject(json)
        } catch (e: Exception) {
            Timber.e(e, "解析回调 JSON 失败: msg=$message, json=$json")
            null
        }

        telemetry.onCallback(message, details)

        // 根据消息类型分发
        when (message) {
            AsstMsg.InternalError -> handleInternalError(details)
            AsstMsg.InitFailed -> handleInitFailed(details)
            AsstMsg.ConnectionInfo -> handleConnectionInfo(details)
            AsstMsg.TaskChainStart -> handleTaskChainStart(details)
            AsstMsg.AllTasksCompleted -> handleAllTasksCompleted()
            AsstMsg.TaskChainError -> handleTaskChainError(details)
            AsstMsg.TaskChainCompleted -> handleTaskChainCompleted(details)
            AsstMsg.TaskChainStopped -> handleTaskChainStopped()
            AsstMsg.TaskChainExtraInfo -> handleTaskChainExtraInfo(details)
            AsstMsg.AsyncCallInfo -> handleAsyncCallInfo(details)
            AsstMsg.Destroyed -> handleDestroyed(details)
            AsstMsg.SubTaskError -> handleSubTaskError(details)
            AsstMsg.SubTaskStart -> handleSubTaskStart(details)
            AsstMsg.SubTaskCompleted -> handleSubTaskCompleted(details)
            AsstMsg.SubTaskExtraInfo -> handleSubTaskExtraInfo(details)
            AsstMsg.SubTaskStopped -> handleSubTaskStopped(details)
            AsstMsg.ReportRequest -> handleReportRequest(details)
        }
    }


    private fun handleInternalError(details: JSONObject?) {
        Timber.w("MaaCore 内部错误: ${details ?: ""}")
    }

    private fun handleInitFailed(details: JSONObject?) {
        val what = details?.getString("what") ?: ""
        val why = details?.getString("why") ?: ""
        Timber.e("MaaCore 初始化失败: what=$what, why=$why")
        stateHolder.reportRunState(MaaExecutionState.ERROR)
        val detail = if (why.isNotEmpty()) "$what ($why)" else what
        val message = resources.getString(R.string.runlog_core_init_failed, detail)
        sessionLogger.append(message, LogLevel.ERROR)
        sessionLogger.endSession("INIT_FAILED")
        notificationCenter.notifyStartFailed(message)
    }

    private fun handleConnectionInfo(details: JSONObject?) {
        details?.let { connectionInfoHandler.onConnectionInfo(it) }
    }

    private fun handleTaskChainStart(details: JSONObject?) {
        details?.let { taskChainHandler.onTaskChainStart(it) }
    }

    /** 收尾只保留通知截图，货币由仓库弹框回调更新。 */
    private fun handleAllTasksCompleted() {
        val stopping = stateHolder.currentRunState() == MaaExecutionState.STOPPING
        var screenshot: NotificationImage? = null
        if (!stopping) {
            // 必须赶在 IDLE 之前：IDLE 一到 TaskEndRegistry 就会关游戏、息屏
            screenshot = notificationCenter.captureCompletionScreenshot()
            stateHolder.reportRunState(MaaExecutionState.IDLE)
        }
        // 不依赖 details：全部完成的收尾（清运行时登记、写总结、发通知）
        // 不该因为这一条回调的 JSON 解析失败而被整个跳过
        taskChainHandler.onAllTasksCompleted(asStopped = stopping, screenshot = screenshot)
        sessionLogger.endSession(if (stopping) "STOPPED" else "COMPLETED")
    }

    private fun handleTaskChainError(details: JSONObject?) {
        // 单条任务链出错不终止全局状态和日志会话
        // MaaCore 会继续执行后续任务链，最终由 AllTasksCompleted 或 TaskChainStopped 收尾
        details?.let { taskChainHandler.onTaskChainError(it) }
    }

    private fun handleTaskChainCompleted(details: JSONObject?) {
        details?.let { taskChainHandler.onTaskChainCompleted(it) }
    }

    private fun handleTaskChainStopped() {
        stateHolder.reportRunState(MaaExecutionState.IDLE)
        // 同 handleAllTasksCompleted：停止收尾不依赖 details，不该被 JSON 解析失败跳过
        taskChainHandler.onTaskChainStopped()
        sessionLogger.endSession("STOPPED")
    }

    private fun handleTaskChainExtraInfo(details: JSONObject?) {
        details?.let { taskChainHandler.onTaskChainExtraInfo(it) }
    }

    private fun handleAsyncCallInfo(details: JSONObject?) {
        Timber.d("收到 AsyncCallInfo，由 MaaCompositionService 处理")
    }

    private fun handleDestroyed(details: JSONObject?) {
        stateHolder.reportRunState(MaaExecutionState.IDLE)
        Timber.i("MaaCore 实例已销毁")
        sessionLogger.completeSession(
            "DESTROYED",
            resources.getString(R.string.runlog_core_destroyed),
            LogLevel.WARNING
        )
    }

    private fun handleSubTaskError(details: JSONObject?) {
        details ?: return
        subTaskHandler.onSubTaskError(details)
        // 拒收原因入日志后才唤醒收尾
        if (details.getIntValue("taskid", -1) == 0) setParamsErrors.mark()
    }

    private fun handleSubTaskStart(details: JSONObject?) {
        details?.let { subTaskHandler.onSubTaskStart(it) }
    }

    private fun handleSubTaskCompleted(details: JSONObject?) {
        details?.let { subTaskHandler.onSubTaskCompleted(it) }
    }

    /** 仓库完成时先保存档案并更新精确货币，再分发任务收尾。 */
    private fun handleSubTaskExtraInfo(details: JSONObject?) {
        // 必须在同步分发收尾前抓帧及确定档案，防止任务切页或切档污染识别。
        if (details?.getString("taskchain") == "Depot" &&
            details.getJSONObject("details")?.getBooleanValue("done") == true) {
            val frameBytes = runCatching { frameSnapshotter?.captureJpeg() }
                .onFailure { Timber.w(it, "仓库票券抓帧失败") }.getOrNull()
            val ocrProfileId = TaskChainState.executionState?.profileId?.value
            // 货币直接采用内核弹框读数，与票券抓帧是否成功无关。
            val subDetails = details.getJSONObject("details")
            parseDepotExactCurrency(subDetails)?.let { (orundum, originium) ->
                gachaAssetsStore?.updateCurrencyFromOcr(
                    profileId = ocrProfileId, orundum = orundum, originium = originium)
                Timber.i("仓库精确货币识别：合成玉=%d，源石=%d", orundum, originium)
            }
            if (frameBytes != null && gachaAssetsStore != null) ocrScope.launch {
                runCatching {
                    val result = DepotTicketOcr.recognize(frameBytes) ?: return@launch
                    gachaAssetsStore.updateTicketsFromOcr(ocrProfileId, result.singleTicket, result.tenTicket)
                    Timber.i("仓库票券识别完成 single=%d ten=%d", result.singleTicket, result.tenTicket)
                }.onFailure { Timber.w(it, "仓库票券识别失败") }
            }
        }
        if (details?.getString("what") == "MallPackCountdown") {
            val ocrProfileId = TaskChainState.executionState?.profileId?.value
            parseMallPackCountdown(details.getJSONObject("details"))?.let { result ->
                gachaAssetsStore?.updatePackCountdownsFromScan(ocrProfileId, result)
                Timber.i("组合包倒计时识别：月卡=%s，ID礼包=%s(已领=%s)",
                    result.monthlyCardDays, result.idInfoPackDays, result.idInfoPackClaimed)
            }
        }
        details?.let { subTaskHandler.onSubTaskExtraInfo(it) }
    }

    private fun handleSubTaskStopped(details: JSONObject?) {
        Timber.d("SubTask 已停止")
    }

    private fun handleReportRequest(details: JSONObject?) {
        if (details == null) {
            Timber.e("ReportRequest 缺少 details")
            return
        }
        val url = details.getString("url").orEmpty()
        val body = details.getString("body").orEmpty()
        if (url.isBlank() || body.isBlank()) {
            Timber.e("ReportRequest 缺少 url/body")
            return
        }
        val headers = linkedMapOf<String, String>()
        details.getJSONObject("headers")?.let { obj ->
            obj.keys.forEach { key ->
                headers[key] = obj.getString(key).orEmpty()
            }
        }
        // override it
        headers["User-Agent"] = "MaaMeow/${BuildConfig.VERSION_NAME}"
        gameDataReporter.submit(
            CoreReportRequest(
                url = url,
                headers = headers,
                body = body,
                subtask = details.getString("subtask").orEmpty(),
            )
        )
    }

}
