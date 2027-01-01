package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.data.model.*
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import kotlinx.serialization.json.*

/** 定期除草的唤醒参数逻辑，复制原任务行为；存储字段兼容原协议，不调用原任务生成方法。 */
class RegularWakeUpTask(private val config: WakeUpConfig) {
    /** 只生成本页唤醒参数；账号切换沿用客户端白名单。 */
    fun toTaskParams(ctx: TaskParamContext): List<MaaTaskParams> = with(config) {
        android.util.Log.i("RegularWeeding", "build StartUp profile=${ctx.profileId}")
        val normalizedAccountName = accountName.trim()
        val params = buildJsonObject {
            put("client_type", clientType)
            put("start_game_enabled", startGameEnabled)
            if (clientType in WakeUpConfig.ACCOUNT_SWITCH_CLIENT_TYPES && normalizedAccountName.isNotEmpty()) {
                put("account_name", normalizedAccountName)
            }
        }
        listOf(MaaTaskParams(MaaTaskType.START_UP, params.toString()))
    }
}

/** 构造「仅启动游戏」单条 StartUp 参数（强制开启 start_game_enabled，不改动常规唤醒配置）。 */
fun buildLaunchGameOnlyTask(
    chain: List<TaskChainNode>,
    fallbackClientType: String,
): Pair<String, MaaTaskParams> {
    val wakeConfig = chain.firstOrNull { it.config is WakeUpConfig }?.config as? WakeUpConfig
    val clientType = wakeConfig?.clientType ?: fallbackClientType
    val accountName = wakeConfig?.accountName?.trim().orEmpty()
    val paramsJson = buildJsonObject {
        put("client_type", clientType)
        put("start_game_enabled", true)
        if (clientType in WakeUpConfig.ACCOUNT_SWITCH_CLIENT_TYPES && accountName.isNotEmpty()) {
            put("account_name", accountName)
        }
    }
    return clientType to MaaTaskParams(MaaTaskType.START_UP, paramsJson.toString())
}

/** 构造「安全退出肉鸽至主界面」单条 StartUp 参数（不重启游戏，仅通过 UI 逐级退出肉鸽）。 */
fun buildExitRoguelikeTask(
    chain: List<TaskChainNode>,
    fallbackClientType: String,
): Pair<String, MaaTaskParams> {
    val wakeConfig = chain.firstOrNull { it.config is WakeUpConfig }?.config as? WakeUpConfig
    val clientType = wakeConfig?.clientType ?: fallbackClientType
    val paramsJson = buildJsonObject {
        put("client_type", clientType)
        put("start_game_enabled", false)
        put("exit_roguelike", true)
    }
    return clientType to MaaTaskParams(MaaTaskType.START_UP, paramsJson.toString())
}
