package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.data.model.*
import com.aliothmoon.maameow.data.resource.MaaCoreVersion
import com.aliothmoon.maameow.domain.enums.InfrastMode
import com.aliothmoon.maameow.domain.enums.InfrastRoomType
import com.aliothmoon.maameow.domain.enums.UiUsageConstants
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import com.aliothmoon.maameow.utils.JsonUtils
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import timber.log.Timber
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter


/** 定期除草基建逻辑：根据倒计时触发类型下发一键收菜或定时换班（换下/换回）参数。 */
class RegularInfrastTask(private val config: InfrastConfig) {
    /** 下发定期除草基建参数；未开启任何可执行子动作时返回空。 */
    fun toTaskParams(ctx: TaskParamContext): List<MaaTaskParams> {
        val knownOps = runCatching { ctx.resourceDataManager.operators.value.values.map { it.name } }
            .getOrDefault(emptyList())
        if (knownOps.isNotEmpty()) ctx.infrastTeamRepository?.sanitizeStoredOperators(knownOps, ctx.profileId)
        val trigger = org.koin.core.context.GlobalContext.getOrNull()
            ?.getOrNull<RegularCountdownStore>()?.activeInfrastTrigger
        if (trigger?.module == RegularCountdownModule.INFRAST &&
            (trigger.actionType == "SHIFT_OUT" ||
                trigger.actionType == "SHIFT_BACK" ||
                trigger.actionType == "SHIFT_BACK_RESCAN")
        ) {
            return buildScheduledShiftParams(ctx, trigger)
        }
        if (trigger?.module == RegularCountdownModule.INFRAST &&
            trigger.actionType in setOf("FIAMMETTA_SWAP", "FIAMMETTA_REAPPLY")) {
            return buildFiammettaSwapParams(ctx, trigger.actionType == "FIAMMETTA_REAPPLY")
        }
        if (trigger?.module == RegularCountdownModule.INFRAST && trigger.actionType == "SECONDARY_SHIFT") {
            return buildSecondaryShiftParams(ctx)
        }
        if (trigger?.module == RegularCountdownModule.INFRAST &&
            (trigger.actionType == "CLUE_POLL" || trigger.actionType == "CLUE_EXCHANGE")
        ) {
            return buildClueReciprocityParams(ctx, allowUnlock = trigger.actionType == "CLUE_EXCHANGE")
        }
        return buildList {
            if (config.regularHarvestEnabled || config.regularDroneEnabled) {
                val rooms = ctx.infrastTeamRepository?.snapshotOf(ctx.profileId)?.rooms.orEmpty()
                val refresh = RegularDronePlanner.needsDailyDepotRefresh(config, rooms,
                    ctx.depotRepository.snapshotOf(ctx.profileId),
                    com.aliothmoon.maameow.data.resource.ServerTimezone.getYjDate(ctx.clientType),
                    com.aliothmoon.maameow.data.resource.ServerTimezone.getServerZone(ctx.clientType))
                if (refresh) add(MaaTaskParams(MaaTaskType.DEPOT, "{}"))
                val harvest = buildHarvestWithOptionalDroneParams(ctx)
                add(if (refresh) harvest.copy(afterDepotParams = { buildHarvestWithOptionalDroneParams(ctx).params }) else harvest)
            }
            if (trigger == null && config.regularClueReciprocityEnabled) {
                addAll(buildClueReciprocityParams(ctx, allowUnlock = false))
            }
        }
    }

    /** 构造定期除草一键收菜参数；开启「无人机加速」时附带目标房间与主力一队核对参数。 */
    internal fun buildHarvestWithOptionalDroneParams(ctx: TaskParamContext): MaaTaskParams {
        val snap = ctx.infrastTeamRepository?.snapshotOf(ctx.profileId)
        val depot = ctx.depotRepository.snapshotOf(ctx.profileId)
        val decision = RegularDronePlanner.decide(config, snap?.rooms.orEmpty(), depot,
            com.aliothmoon.maameow.data.resource.ServerTimezone.getYjDate(ctx.clientType),
            com.aliothmoon.maameow.data.resource.ServerTimezone.getServerZone(ctx.clientType))
        val droneTarget = decision.roomKey?.let { key ->
            RegularInfrastShiftPlanner.resolveDroneTarget(key, snap?.rooms.orEmpty(),
                snap?.selections.orEmpty(), config.regularDronePrimaryOnly)
        }
        android.util.Log.i(
            "RegularWeeding",
            "build Infrast harvest_only profile=${ctx.profileId} intervalMin=${config.regularHarvestIntervalMinutes} drone=${droneTarget?.facility}#${droneTarget?.index}",
        )
        val paramsJson = buildJsonObject {
            put("harvest_only", true)
            put("fill_empty_only", true)
            put("facility", buildJsonArray { })
            if (droneTarget != null) {
                put("drone_assist", buildJsonObject {
                    put("facility", droneTarget.facility)
                    put("index", droneTarget.index)
                    put("primary_only", config.regularDronePrimaryOnly)
                    if (droneTarget.primaryOps.isNotEmpty()) {
                        put("primary_ops", buildJsonArray {
                            droneTarget.primaryOps.forEach { add(JsonPrimitive(it)) }
                        })
                    }
                })
            }
        }
        return MaaTaskParams(MaaTaskType.INFRAST, paramsJson.toString())
    }

    /** 构造「二队换班」参数：仅下发未勾选主力一队且拥有 >=2 支预设队列的房间。 */
    private fun buildSecondaryShiftParams(ctx: TaskParamContext): List<MaaTaskParams> {
        val repo = ctx.infrastTeamRepository ?: return emptyList()
        val snap = repo.snapshotOf(ctx.profileId)
        val rooms = RegularInfrastShiftPlanner.collectSecondaryShiftRooms(snap.rooms, snap.selections)
        if (rooms.isEmpty()) return emptyList()
        val paramsJson = buildJsonObject {
            put("scheduled_shift_mode", "secondary_shift")
            put("fill_empty_only", true)
            put("dorm_count", snap.dormCount.coerceIn(1, 4))
            put("wait_bell_seconds", 15)
            put("facility", buildJsonArray { })
            put("targets", buildJsonArray {
                rooms.forEach { room ->
                    add(buildJsonObject {
                        put("room_key", room.roomKey)
                        put("display_name", room.displayName)
                        put("team_count", room.teams.size)
                        put("swap_any_active", true)
                    })
                }
            })
        }
        android.util.Log.i("RegularWeeding", "build Infrast secondary_shift rooms=${rooms.size}")
        return listOf(MaaTaskParams(MaaTaskType.INFRAST, paramsJson.toString()))
    }

    /** 构造定期除草独立「礼尚往来」任务参数；轮询期禁止自动解锁交流，仅设定时刻放行。 */
    private fun buildClueReciprocityParams(
        ctx: TaskParamContext,
        allowUnlock: Boolean,
    ): List<MaaTaskParams> {
        val context = org.koin.core.context.GlobalContext.getOrNull()
            ?.getOrNull<android.content.Context>() ?: return emptyList()
        return buildClueReciprocityParams(context, ctx.profileId, ctx.clientType, allowUnlock)
    }

    companion object {
        /** 统一构造礼尚往来任务参数，供定时触发与手动立即执行复用。 */
        fun buildClueReciprocityParams(
            context: android.content.Context,
            profileId: String?,
            clientType: String,
            allowUnlock: Boolean,
        ): List<MaaTaskParams> {
            val resolvedProfileId = profileId?.takeIf { it.isNotBlank() } ?: return emptyList()
            if (!com.aliothmoon.maameow.extension.ClueReciprocity.supportsClient(clientType)) return emptyList()
            if (!com.aliothmoon.maameow.extension.ClueReciprocity.isAvailable(context)) return emptyList()
            val ledgerKey = com.aliothmoon.maameow.extension.ClueReciprocity.ledgerKey(resolvedProfileId, clientType)
            val resetEpoch = com.aliothmoon.maameow.extension.ClueReciprocity.getResetEpoch(context)
            val paramsJson = buildJsonObject {
                put("scheduled_shift_mode", "clue_reciprocity")
                put("clue_reciprocity_allow_unlock", allowUnlock)
                put("reception_clue_reciprocity", ledgerKey)
                put("reception_clue_reciprocity_client", clientType)
                put("reception_clue_reciprocity_epoch", resetEpoch)
                put("facility", buildJsonArray { })
            }
            android.util.Log.i(
                "RegularWeeding",
                "build Infrast clue_reciprocity allowUnlock=$allowUnlock profile=$resolvedProfileId",
            )
            return listOf(MaaTaskParams(MaaTaskType.INFRAST, paramsJson.toString()))
        }
    }

    /** 构造定时换班任务参数（shift_out 按宿舍容量分批；shift_back 核验所有未回岗房间与中枢待办）。 */
    private fun buildScheduledShiftParams(
        ctx: TaskParamContext,
        trigger: RegularCountdownItem,
    ): List<MaaTaskParams> {
        val repo = ctx.infrastTeamRepository ?: return emptyList()
        val snap = repo.snapshotOf(ctx.profileId)
        val targets = if (trigger.actionType == "SHIFT_OUT") {
            val onlyKeys = trigger.roomKeys.takeIf { it.isNotEmpty() }?.toSet()
            val plan = RegularInfrastShiftPlanner.planShiftOutBatches(
                rooms = snap.rooms,
                selections = snap.selections,
                dormCapacity = snap.dormCapacity,
                onlyRoomKeys = onlyKeys,
                selectionOrder = snap.selectionOrder,
            )
            val requested = plan.batchTargets.filterNot { it.roomKey in snap.pendingShiftBackRooms }
            repo.updatePendingShiftOutRooms((snap.pendingShiftOutRooms + plan.pendingRoomKeys +
                requested.map { it.roomKey }).distinct().filterNot { it in snap.pendingShiftBackRooms }, ctx.profileId)
            requested
        } else {
            val backKeys = (trigger.roomKeys + snap.pendingShiftBackRooms +
                snap.pendingShiftOutRooms.filter { it.startsWith("控制中枢") }).toSet()
            snap.rooms.mapNotNull { room ->
                if (room.roomKey !in backKeys) return@mapNotNull null
                val sel = snap.selections[room.roomKey]
                val primary = sel?.primaryQueueIndex?.takeIf { it > 0 }
                    ?: if (room.teams.size >= 2) 1 else return@mapNotNull null
                val sec = RegularInfrastShiftPlanner.resolveSecondaryQueue(
                    room,
                    sel ?: InfrastRoomSelection(primaryQueueIndex = primary),
                )
                ShiftTarget(room.roomKey, room.displayName, primary, sec)
            }
        }
        if (targets.isEmpty()) return emptyList()

        val mode = when (trigger.actionType) {
            "SHIFT_OUT" -> "shift_out"
            "SHIFT_BACK_RESCAN" -> "shift_back_rescan"
            else -> "shift_back"
        }
        val paramsJson = buildShiftParamsJson(mode, snap, targets)
        android.util.Log.i("RegularWeeding", "build Infrast shift mode=$mode targets=${targets.size}")
        return listOf(MaaTaskParams(MaaTaskType.INFRAST, paramsJson.toString()))
    }

    /** 待回岗优先于下一次配对；独立回岗触发但待办已清除时不执行配对。 */
    internal fun buildFiammettaSwapParams(ctx: TaskParamContext, reapplyOnly: Boolean = false): List<MaaTaskParams> {
        val repo = ctx.infrastTeamRepository ?: return emptyList()
        val snap = repo.snapshotOf(ctx.profileId)
        snap.pendingFiammettaReapply?.let { return buildFiammettaReapplyParams(it) }
        if (reapplyOnly) return emptyList()
        val picked = RegularFiammettaPlanner.pickNextTarget(config, snap.fiammettaNextIndex) ?: return emptyList()
        val candidates = RegularFiammettaPlanner.orderedCandidates(config, snap.fiammettaNextIndex).map { op ->
            buildJsonObject {
                put("target_operator", op)
                RegularFiammettaPlanner.resolveTargetRoomAndQueue(op, snap)?.let { room ->
                    put("target_room", buildJsonObject {
                        put("room_key", room.roomKey)
                        put("display_name", room.displayName)
                        put("primary_queue", room.primaryQueue)
                        put("secondary_queue", room.secondaryQueue)
                        val protectQueue = RegularFiammettaPlanner.resolveProtectQueue(op, snap)
                        if (protectQueue > 0) put("protect_queue", protectQueue)
                    })
                }
                put("team_ops", buildJsonArray {
                    RegularFiammettaPlanner.resolveTargetTeamOperators(op, snap).forEach { add(JsonPrimitive(it)) }
                })
            }
        }
        val paramsJson = buildJsonObject {
            put("scheduled_shift_mode", "fiammetta_swap")
            put("fill_empty_only", true)
            put("protected_dorm_ops", buildJsonArray {
                protectedDormOperators(snap).forEach { add(JsonPrimitive(it)) }
            })
            put("dorm_count", snap.dormCount.coerceIn(1, 4))
            put("target_operator", picked.first)
            put("facility", buildJsonArray { })
            candidates.first()["target_room"]?.let { put("target_room", it) }
            put("candidates", buildJsonArray { candidates.forEach { add(it) } })
        }
        android.util.Log.i("RegularWeeding", "build Infrast fiammetta_swap target=${picked.first}")
        return listOf(MaaTaskParams(MaaTaskType.INFRAST, paramsJson.toString()))
    }

    /** 从待回岗房间提取完整主队，保护范围包含休满但尚未切回的住户。 */
    internal fun protectedDormOperators(snap: InfrastTeamSnapshot): List<String> =
        snap.pendingShiftBackRooms.flatMap { key ->
            val room = snap.rooms.firstOrNull { it.roomKey == key } ?: return@flatMap emptyList()
            val queue = snap.selections[key]?.primaryQueueIndex?.takeIf { it > 0 } ?: 1
            room.teams.firstOrNull { it.queueIndex == queue }?.operators.orEmpty()
        }.map(RegularInfrastShiftPlanner::cleanName).filter { it.isNotEmpty() }.distinct()

    /** 仅恢复已配对目标，不下发候选或执行宿舍配对；保护队列随待办固定保存。 */
    private fun buildFiammettaReapplyParams(pending: PendingFiammettaReapply): List<MaaTaskParams> {
        val params = buildJsonObject {
            put("scheduled_shift_mode", "fiammetta_reapply")
            put("fill_empty_only", true)
            put("facility", buildJsonArray { })
            put("target_room", buildJsonObject {
                put("room_key", pending.roomKey)
                put("display_name", pending.displayName)
                put("primary_queue", pending.primaryQueue)
                if (pending.protectQueue > 0) put("protect_queue", pending.protectQueue)
            })
        }
        return listOf(MaaTaskParams(MaaTaskType.INFRAST, params.toString()))
    }

    /** 两类目标共享同一参数构造，避免候选漏发名单；完整主队人数用于保守容量预留。 */
    private fun shiftTargetJson(snap: InfrastTeamSnapshot, target: ShiftTarget) = buildJsonObject {
        val room = snap.rooms.first { it.roomKey == target.roomKey }
        val operators = RegularInfrastShiftPlanner.removeIntersectionOperators(room, target.primaryQueue, snap.rooms)
            .map(RegularInfrastShiftPlanner::cleanName).filter { it.isNotEmpty() }.distinct()
        put("room_key", target.roomKey)
        put("display_name", target.displayName)
        put("primary_queue", target.primaryQueue)
        put("secondary_queue", target.secondaryQueue)
        put("primary_ops", buildJsonArray { operators.forEach { add(JsonPrimitive(it)) } })
        put("op_count", room.teams.firstOrNull { it.queueIndex == target.primaryQueue }?.operators.orEmpty()
            .map(RegularInfrastShiftPlanner::cleanName).filter { it.isNotEmpty() }.distinct().size)
    }

    /** 构造可确定性验证的协议；重扫也携带候选，所有换回请求包含中枢待办以维持底线。 */
    internal fun buildShiftParamsJson(
        mode: String,
        snap: InfrastTeamSnapshot,
        targets: List<ShiftTarget>,
    ) = buildJsonObject {
        put("scheduled_shift_mode", mode)
        put("fill_empty_only", true)
        put("dorm_count", snap.dormCount.coerceIn(1, 4))
        put("wait_bell_seconds", 30)
        put("facility", buildJsonArray { })
        if (mode != "shift_out") {
            put("candidate_targets", buildJsonArray {
                snap.pendingShiftOutRooms.distinct().forEach { key ->
                    val room = snap.rooms.firstOrNull { it.roomKey == key } ?: return@forEach
                    val selection = snap.selections[key] ?: return@forEach
                    if (selection.primaryQueueIndex <= 0 || key in snap.pendingShiftBackRooms) return@forEach
                    val secondary = RegularInfrastShiftPlanner.resolveSecondaryQueue(room, selection)
                    if (secondary > 0) add(shiftTargetJson(snap,
                        ShiftTarget(key, room.displayName, selection.primaryQueueIndex, secondary)))
                }
            })
        }
        put("targets", buildJsonArray { targets.forEach { add(shiftTargetJson(snap, it)) } })
    }

    /** 独立复制原基建的设施补全逻辑。 */
    fun normalizedFacilities(): List<Pair<InfrastRoomType, Boolean>> {
        return with(config) {
            val known = facilities.distinctBy { it.first }
            val missing = InfrastRoomType.values.filterNot { room ->
                known.any { it.first == room }
            }
            return if (missing.isEmpty()) known else known + missing.map { it to false }
        }
    }

    /** 独立复制原基建的版本过滤逻辑。 */
    fun availableFacilities(coreVersion: String = MaaCoreVersion.current): List<Pair<InfrastRoomType, Boolean>> =
        normalizedFacilities().filter { MaaCoreVersion.meetsMinimumRequired(it.first.minCoreVersion, coreVersion) }

    /** 独立复制原基建的时间轮换选择逻辑。 */
    private fun resolveCustomPlanIndex(file: String): Int {
        return with(config) {
            if (customInfrastPlanSelect >= 0) return customInfrastPlanSelect

            // customPlanPeriods 由 UI 面板解析后填充, 但它是 @Transient 不持久化。
            // 定时冷启动等未经过配置面板的场景下它为空, 此时直接读文件兜底,
            // 否则时间轮换会恒定回退到班次 0。
            val effectivePeriods = customPlanPeriods.ifEmpty { this@RegularInfrastTask.loadPeriodsFromFile(file) }
            if (effectivePeriods.isEmpty()) return 0

            val now = LocalTime.now()
            val formatter = DateTimeFormatter.ofPattern("H:mm")

            for ((index, periods) in effectivePeriods.withIndex()) {
                for (period in periods) {
                    if (period.size < 2) continue
                    val start =
                        runCatching { LocalTime.parse(period[0], formatter) }.getOrNull() ?: continue
                    val end =
                        runCatching { LocalTime.parse(period[1], formatter) }.getOrNull() ?: continue
                    if (start <= end) {
                        if (now in start..end) return index
                    } else {
                        // 跨午夜时间段，如 21:00 - 04:59
                        if (now >= start || now <= end) return index
                    }
                }
            }
            return 0
        }
    }

    /** 独立复制原基建的计划文件读取逻辑。 */
    private fun loadPeriodsFromFile(file: String): List<List<List<String>>> {
        return with(config) {
            if (file.isBlank()) return emptyList()
            return runCatching {
                JsonUtils.common
                    .decodeFromString<CustomInfrastConfig>(File(file).readText())
                    .plans.map { it.period }
            }.getOrElse {
                Timber.w(it, "读取自定义基建时间段失败: %s", file)
                emptyList()
            }
        }
    }
}
