package com.aliothmoon.maameow.data.model

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.resource.ServerTimezone
import com.aliothmoon.maameow.domain.models.PlanSideTask
import com.aliothmoon.maameow.domain.models.UserDataUpdateTriggerInterval
import com.aliothmoon.maameow.domain.models.isUserDataUpdateDue
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import kotlinx.serialization.Serializable

/** 更新数据：按间隔展开为 0~4 个识别任务（干员 / 仓库 / 基建队伍 / 组合包倒计时）。 */
@Serializable
data class UserDataUpdateConfig(
    val updateOperBox: Boolean = true,
    val updateDepot: Boolean = true,
    val updateInfrastTeams: Boolean = false,
    val updateMonthlyCard: Boolean = false,
    val updateIdInfoPack: Boolean = false,
    val triggerInterval: UserDataUpdateTriggerInterval = UserDataUpdateTriggerInterval.EVERY_TIME,
) : TaskParamProvider {

    /** 按所选数据类型和更新周期生成真实更新任务，避免重复采集。 */
    override fun toTaskParams(ctx: TaskParamContext): List<MaaTaskParams> {
        if (!updateOperBox && !updateDepot && !updateInfrastTeams &&
            !updateMonthlyCard && !updateIdInfoPack) {
            return emptyList()
        }

        val yjToday = ServerTimezone.getYjDate(ctx.clientType)
        val yjZone = ServerTimezone.getServerZone(ctx.clientType)
        val operDue = updateOperBox && isUserDataUpdateDue(
            lastSyncMillis = ctx.operBoxRepository.snapshotOf(ctx.profileId).syncTimeMillis,
            interval = triggerInterval,
            yjToday = yjToday,
            yjZone = yjZone,
        )
        val depotDue = updateDepot && isUserDataUpdateDue(
            lastSyncMillis = ctx.depotRepository.snapshotOf(ctx.profileId).syncTimeMillis,
            interval = triggerInterval,
            yjToday = yjToday,
            yjZone = yjZone,
        )
        val infrastTeamsDue = updateInfrastTeams && isUserDataUpdateDue(
            lastSyncMillis = ctx.infrastTeamRepository?.snapshotOf(ctx.profileId)?.syncTimeMillis ?: 0L,
            interval = triggerInterval,
            yjToday = yjToday,
            yjZone = yjZone,
        )
        val assetsSnap = ctx.gachaAssetsStore?.snapshotOf(ctx.profileId)
        val monthlyCardDue = updateMonthlyCard && isUserDataUpdateDue(
            lastSyncMillis = assetsSnap?.monthlyCardUpdatedAtMs ?: 0L,
            interval = triggerInterval,
            yjToday = yjToday,
            yjZone = yjZone,
        )
        val idInfoPackDue = updateIdInfoPack && isUserDataUpdateDue(
            lastSyncMillis = assetsSnap?.idInfoPackUpdatedAtMs ?: 0L,
            interval = triggerInterval,
            yjToday = yjToday,
            yjZone = yjZone,
        )
        if (!operDue && !depotDue && !infrastTeamsDue && !monthlyCardDue && !idInfoPackDue) {
            return emptyList()
        }

        // 干员识别改走一图流：不占任务位，启动时并行拉取
        val operViaYituliu = operDue && ctx.operBoxUseYituliuApi
        if (operViaYituliu) {
            ctx.registerSideTask(PlanSideTask.OPER_BOX_YITULIU)
        }

        // 对齐上游：先干员后仓库（串行）。
        return buildList {
            if (operDue && !operViaYituliu) add(
                MaaTaskParams(
                    MaaTaskType.OPER_BOX,
                    "{}",
                    logName = uiTextOf(R.string.runlog_task_with_detail, ctx.node.name, uiTextOf(R.string.maa_oper_box)),
                )
            )
            if (depotDue) add(
                MaaTaskParams(
                    MaaTaskType.DEPOT,
                    "{}",
                    logName = uiTextOf(R.string.runlog_task_with_detail, ctx.node.name, uiTextOf(R.string.maa_depot)),
                )
            )
            if (infrastTeamsDue) add(
                MaaTaskParams(
                    MaaTaskType.INFRAST,
                    """{"scan_teams":true,"facility":[]}""",
                    logName = uiTextOf(
                        R.string.runlog_task_with_detail,
                        ctx.node.name,
                        uiTextOf(R.string.panel_userdata_update_infrast_teams),
                    ),
                )
            )
            if (monthlyCardDue || idInfoPackDue) add(
                MaaTaskParams(
                    MaaTaskType.MALL,
                    """{"visit_friends":false,"shopping":false,"credit_fight":false,"scan_monthly_card":$monthlyCardDue,"scan_id_info_pack":$idInfoPackDue}""",
                    logName = uiTextOf(
                        R.string.runlog_task_with_detail,
                        ctx.node.name,
                        uiTextOf(R.string.panel_userdata_update_pack_countdown),
                    ),
                )
            )
        }
    }
}
