package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.data.model.*
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import kotlinx.serialization.json.*
import kotlinx.coroutines.flow.first

import com.aliothmoon.maameow.domain.models.putReportFields

/** 定期除草公招逻辑的独立副本；三星按本页时间下发，五星保持原任务固定九小时。 */
class RegularRecruitTask(private val config: RecruitConfig) {
    /** 生成本页公招参数并请求离开页面前上报四栏倒计时；五星固定九小时。 */
    fun toTaskParams(ctx: TaskParamContext): List<MaaTaskParams> = with(config) {
        android.util.Log.i("RegularWeeding", "build Recruit profile=${ctx.profileId}")
        val selected = buildList { if (chooseLevel4) add(4); if (chooseLevel5) add(5) }
        val confirmed = selected + if (chooseLevel3) listOf(3) else emptyList()
        val params = buildJsonObject {
            put("refresh", refreshLevel3)
            put("force_refresh", forceRefresh)
            put("select", buildJsonArray { selected.forEach { add(JsonPrimitive(it)) } })
            put("confirm", buildJsonArray { confirmed.forEach { add(JsonPrimitive(it)) } })
            put("times", maxRecruitTimes)
            put("set_time", true)
            put("expedite", useExpedited)
            if (useExpedited) put("expedite_times", maxRecruitTimes)
            put("preserve_tags", buildJsonArray {
                if (preserveTagEnabled) preserveTagList.forEach { add(JsonPrimitive(it)) }
            })
            put("level3_recruitment_permit_reserve", if (level3PermitReserveEnabled)
                level3PermitReserve.coerceIn(RecruitConfig.LEVEL3_PERMIT_RESERVE_MIN,
                    RecruitConfig.LEVEL3_PERMIT_RESERVE_MAX) else 0)
            put("extra_tags_mode", selectExtraTags.toIntOrNull() ?: 0)
            if (autoRecruitFirstList.isNotEmpty()) put("first_tags", buildJsonArray {
                autoRecruitFirstList.forEach { add(JsonPrimitive(it)) }
            })
            put("recruitment_time", buildJsonObject {
                put("3", chooseLevel3Hour * 60 + chooseLevel3Min)
                put("4", chooseLevel4Hour * 60 + chooseLevel4Min)
                put("5", 540)
            })
            // 通知 MaaCore 在离开公招页前扫描 4 栏位倒计时并回调上报
            put("report_countdown", true)
            putReportFields(ctx.report)
        }
        listOf(MaaTaskParams(MaaTaskType.RECRUIT, params.toString()))
    }
}

/** 调度与任务完成共用公招对账入口；只读定期档案，不自动启用从未运行的配置。 */
suspend fun syncRegularRecruitFallback(
    store: RegularCountdownStore,
    state: com.aliothmoon.maameow.data.preferences.TaskChainState,
    startedProfileId: String? = null,
    nowMs: Long = System.currentTimeMillis(),
) {
    store.awaitLoaded()
    state.isLoaded.first { it }
    val profiles = (store.items.value.map { it.profileId } + listOfNotNull(startedProfileId))
        .map { it.takeUnless { id -> id.isBlank() || id == "default" } ?: state.profileId.value }.distinct()
    for (profileId in profiles) {
        store.reconcileRecruit(profileId, nowMs, startedProfileId == profileId) {
            state.isRegularWeeding && state.profiles.value.firstOrNull { it.id == profileId }?.chain
                .orEmpty().any { it.enabled && it.config is RecruitConfig }
        }
    }
}
