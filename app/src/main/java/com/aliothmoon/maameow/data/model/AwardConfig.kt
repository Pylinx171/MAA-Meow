package com.aliothmoon.maameow.data.model

import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 领取奖励配置
 */
@Serializable
data class AwardConfig(
    val award: Boolean = true,  // 领取每日/每周任务奖励
    val mail: Boolean = false,  // 领取所有邮件奖励
    val freeGacha: Boolean = false,  // 进行每日免费单抽
    val orundum: Boolean = false,  // 领取幸运墙合成玉
    val mining: Boolean = false,  // 领取挖矿合成玉
    val specialAccess: Boolean = false,  // 领取周年特殊月卡
    val signInEvent: Boolean = false,  // 领取限时签到活动奖励
    /** 定期除草每日定时开关，默认勾选；取消勾选时不触发定时 */
    val regularScheduleEnabled: Boolean = true,
    /** 每日定时时间 1（默认 10:00） */
    val regularScheduleHour1: Int = 10,
    val regularScheduleMinute1: Int = 0,
    /** 每日定时时间 2 开关（默认勾选） */
    val regularSchedule2Enabled: Boolean = true,
    /** 每日定时时间 2（默认 20:00） */
    val regularScheduleHour2: Int = 20,
    val regularScheduleMinute2: Int = 0
) : TaskParamProvider {
    override fun toTaskParams(ctx: TaskParamContext): List<MaaTaskParams> {
        val paramsJson = buildJsonObject {
            put("award", award)
            put("mail", mail)
            put("recruit", freeGacha)
            put("orundum", orundum)
            put("mining", mining)
            put("specialaccess", specialAccess)
            put("signinevent", signInEvent)
        }
        return listOf(MaaTaskParams(MaaTaskType.AWARD, paramsJson.toString()))
    }
}