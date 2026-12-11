package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.*
import com.aliothmoon.maameow.data.resource.ActivityManager
import com.aliothmoon.maameow.domain.models.DropTarget
import com.aliothmoon.maameow.domain.models.putReportFields
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import com.aliothmoon.maameow.maa.task.TaskSlot
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import kotlinx.serialization.json.*

/** 定期除草作战逻辑的独立副本；保留关卡、药石、次数、掉落目标和动态库存登记。 */
class RegularFightTask(private val config: FightConfig) {
    /** 定时启动器开启时，只有对应闹钟执行才生成作战任务。 */
    fun toTaskParams(ctx: TaskParamContext): List<MaaTaskParams> {
        if (config.regularScheduleEnabled && org.koin.core.context.GlobalContext.getOrNull()
                ?.getOrNull<RegularCountdownStore>()?.activeFightTrigger == null) return emptyList()
        android.util.Log.i("RegularWeeding", "build Fight profile=${ctx.profileId}")
        val stage = executingStage(ctx.activityManager) ?: run {
            ctx.appendLog(uiTextOf(R.string.runlog_fight_stage_unavailable, ctx.node.name,
                ctx.activityManager.getStageDisplayName(config.stage1)), LogLevel.WARNING)
            return emptyList()
        }
        val targeted = config.isSpecifiedDrops && config.isInventoryTarget && config.dropsItemId.isNotBlank()
        val need = if (targeted) inventoryNeed(ctx) else null
        if (targeted && (need == null || need <= 0)) return emptyList()
        val expire = if (config.useExpiringMedicine) maxOf(
            config.medicineExpireDays.coerceIn(FightConfig.MEDICINE_EXPIRE_DAYS_MIN,
                FightConfig.MEDICINE_EXPIRE_DAYS_MAX),
            if (config.useExpireMedicineForActivity) ctx.activityManager.getActivityAwareExpireDays() else 0,
        ) else null
        val params = parameters(ctx, stage, need, expire)
        if (targeted) registerTarget(ctx, stage, expire)
        return listOf(MaaTaskParams(MaaTaskType.FIGHT, params.toString()))
    }

    /** 复制原任务的开放判定、备选顺序及自定义剿灭替换，主线也通过真实开放查询。 */
    private fun executingStage(manager: ActivityManager): String? {
        val stage = activeStage(manager) ?: return null
        return if (stage == "Annihilation" && config.useCustomAnnihilation) config.annihilationStage else stage
    }

    /** 依次检查当前关卡与备选，仅返回当日开放的关卡。 */
    private fun activeStage(manager: ActivityManager): String? = with(config) {
        if (stage1.isEmpty()) "" else {
            val day = manager.getYjDayOfWeek()
            if (!useAlternateStage) stage1.takeIf { manager.isStageOpen(it, day) } else {
                var candidates = (listOf(stage1) + alternateStages).filter { it.isNotEmpty() }
                if (!customStageCode && stageResetMode == StageResetMode.CURRENT) {
                    val stages = manager.getMergedStageList(filterByToday = false)
                    candidates = candidates.filter { code -> stages.any { it.code == code } }
                }
                candidates.firstOrNull { manager.isStageOpen(it, day) }
            }
        }
    }

    /** 未识别库存时拒绝猜数量；记录与原任务相同的充足/不足提示。 */
    private fun inventoryNeed(ctx: TaskParamContext): Int? = with(config) {
        val synced = if (ctx.profileId.isNullOrEmpty()) ctx.depotRepository.snapshot.value.hasSynced
            else ctx.depotRepository.hasSynced(ctx.profileId)
        if (!synced) {
            ctx.appendLog(uiTextOf(R.string.runlog_fight_inventory_unavailable, ctx.node.name), LogLevel.WARNING)
            null
        } else {
            val current = if (ctx.profileId.isNullOrEmpty()) ctx.depotRepository.countOf(dropsItemId)
                else ctx.depotRepository.countOf(dropsItemId, ctx.profileId)
            val need = dropsQuantity - current
            val name = ctx.itemHelper.getItemInfo(dropsItemId)?.name ?: dropsItemId
            ctx.appendLog(if (need <= 0) uiTextOf(R.string.runlog_depot_plan_inventory_enough,
                ctx.node.name, name, current, dropsQuantity) else uiTextOf(
                R.string.runlog_depot_plan_inventory_insufficient, ctx.node.name, name, current, dropsQuantity, need),
                LogLevel.TRACE)
            need
        }
    }

    /** 保留药石、次数与报告字段，动态目标数量来自本轮库存。 */
    private fun parameters(ctx: TaskParamContext, stage: String, need: Int?, expire: Int?): JsonObject = with(config) {
        buildJsonObject {
            put("stage", stage)
            put("medicine", if (useMedicine) medicineNumber else 0)
            expire?.let { put("medicine_expire_days", it) }
            put("stone", if (useStone) stoneNumber else 0)
            put("times", if (hasTimesLimited) maxTimes else Int.MAX_VALUE)
            put("series", series)
            if (isDrGrandet) put("DrGrandet", true)
            if (isSpecifiedDrops && dropsItemId.isNotBlank()) put("drops", buildJsonObject {
                put(dropsItemId, need ?: dropsQuantity)
            })
            putReportFields(ctx.report)
        }
    }

    /** 与原任务一致登记实时掉落刷新目标，运行回调继续写入本页配置档。 */
    private fun registerTarget(ctx: TaskParamContext, stage: String, expire: Int?) = with(config) {
        ctx.dropsRefresher.stage(slot = TaskSlot(ctx.node.id, 0), target = DropTarget(
            dropId = dropsItemId, dropCount = dropsQuantity, stage = stage,
            medicine = if (useMedicine) medicineNumber else 0, stone = if (useStone) stoneNumber else 0,
            series = series, logLabel = ctx.node.name, medicineExpireDays = expire,
            drGrandet = isDrGrandet, report = ctx.report, maxTimes = if (hasTimesLimited) maxTimes else Int.MAX_VALUE,
        ))
    }
}
