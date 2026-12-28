package com.aliothmoon.maameow.extension.regular

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId

/**
 * 定期除草的默认定时触发策略，对应「开始唤醒」下方的三组配置（触发时 / 运行期间 / 结束后）。
 * 与原定时模块 [com.aliothmoon.maameow.schedule.model.ScheduleStrategy] 字段语义一致，独立持久化。
 */
@Serializable
data class RegularSchedulePolicy(
    /** 触发时：有任务在跑时强制停止并启动 */
    val forceStart: Boolean = false,
    /** 触发时：使用手机时不拉界面，改用通知倒计时（仅后台模式） */
    val silentStartWhenInUse: Boolean = false,
    /** 运行期间：后台待机接管时开启自动屏保 */
    val autoScreenSaver: Boolean = false,
    /** 运行期间：熄屏挂机改为关闭物理屏幕（需开启自动屏保） */
    val hardwareScreenOff: Boolean = false,
    /** 结束后：任务结束后自动熄屏 */
    val autoSleepAfterTask: Boolean = false,
    /** 结束后：触发时已亮屏未锁屏则不熄屏（需开启自动熄屏） */
    val skipAutoSleepIfAwake: Boolean = false,
    /** 结束后：自然结束后关闭游戏（仅后台模式，全局开关优先） */
    val closeGameAfterTask: Boolean = false,
    /** 每天按手机本地时间切换关闭游戏；同一时刻视为无效配置。 */
    val closeGameEnableHour: Int = 23,
    val closeGameEnableMinute: Int = 0,
    val closeGameDisableHour: Int = 7,
    val closeGameDisableMinute: Int = 0,
    /** 最近应用的日界事件，允许手动勾选保持到下一个切换时刻。 */
    val closeGameAppliedBoundary: String = "",
    /** 结束后：自然结束后退出 RemoteService 与应用 */
    val exitAppAfterTask: Boolean = false,
)

/** 生成前后相邻日的切换事件，按当地日历处理跨午夜和时区变更。 */
internal fun RegularSchedulePolicy.closeGameBoundaries(
    nowMs: Long, zone: ZoneId = ZoneId.systemDefault(),
): List<Pair<Long, Boolean>> {
    val enable = closeGameEnableHour.coerceIn(0, 23) * 60 + closeGameEnableMinute.coerceIn(0, 59)
    val disable = closeGameDisableHour.coerceIn(0, 23) * 60 + closeGameDisableMinute.coerceIn(0, 59)
    if (enable == disable) return emptyList()
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    return (-1L..1L).flatMap { offset ->
        listOf(enable to true, disable to false).map { (minute, checked) ->
            today.plusDays(offset).atTime(minute / 60, minute % 60)
                .atZone(zone).toInstant().toEpochMilli() to checked
        }
    }.sortedBy { it.first }
}

/** 支持倒计时自动触发的定期除草业务模块；不同模块之间相互独立，不共用 2 分钟等待策略。 */
@Serializable
enum class RegularCountdownModule {
    /** 公开招募四栏位倒计时 */
    RECRUIT,

    /** 基建换班倒计时（预留后续迭代接入） */
    INFRAST,

    /** 理智作战每日独立启动器 */
    FIGHT,

    /** 信用收支每日独立启动器 */
    MALL,

    /** 领取奖励每日独立启动器 */
    AWARD,
}

/**
 * 单条定期除草倒计时任务记录。
 * [triggerAtMs] 已包含 2 分钟安全缓冲，倒计时结束后触发对应模块独立执行。
 */
@Serializable
data class RegularCountdownItem(
    /** 唯一键，例如 "RECRUIT_0" */
    val id: String,
    /** 所属业务模块 */
    val module: RegularCountdownModule,
    /** 模块内栏位索引（公招为 0..3） */
    val slotIndex: Int,
    /** 展示归类星级（3/4/5；玩家手动招募的栏位统一归入 3 星） */
    val starLevel: Int = 3,
    /** 目标触发时间戳（毫秒），已加 2 分钟缓冲 */
    val triggerAtMs: Long,
    /** 识别记录时间戳（毫秒） */
    val recordedAtMs: Long,
    /** 业务子动作类型（例如基建 "HARVEST" / "SHIFT_OUT" / "SHIFT_BACK"；空串表示默认） */
    val actionType: String = "",
    /** 展示名称（供倒计时徽章提示） */
    val label: String = "",
    /** 关联的基建房间键列表（供定时换班分批下发） */
    val roomKeys: List<String> = emptyList(),
    /** 创建时的配置档；default 兼容旧 JSON，首次执行时按当前默认档解析。 */
    val profileId: String = "default",
    /** 每日槽位的节点与目标时分特征；空值兼容旧记录，重试不改变此特征。 */
    val dailyScheduleKey: String = "",
)

/**
 * 同模块内倒计时合批等待策略。
 * 规则：
 * 1. 仅限同一模块内（例如公招 4 栏位之间、基建各产线之间），跨模块绝不等待；
 * 2. 下一条任务剩余时间 <= 2 分钟，且本轮累计等待时长 + 本次等待 <= 4 分钟时原地等待续跑；
 * 3. 超过任一阈值则不等待，结束本轮并按「开始唤醒」中的结束后策略收尾。
 */
object RegularWaitPolicy {
    /** 倒计时额外缓冲：比游戏内实际剩余时间多 2 分钟 */
    const val BUFFER_MS = 2 * 60_000L

    /** 同模块单次最大等待阈值：2 分钟 */
    const val STEP_WAIT_MAX_MS = 2 * 60_000L

    /** 同模块单轮累计最大等待上限：4 分钟 */
    const val TOTAL_WAIT_MAX_MS = 4 * 60_000L

    /**
     * 计算同模块下一次应等待的毫秒数；返回 null 表示不等待，直接执行结束后策略。
     */
    fun decideNextWaitMs(
        items: List<RegularCountdownItem>,
        module: RegularCountdownModule,
        nowMs: Long,
        accumulatedWaitMs: Long,
    ): Long? {
        val next = items
            .asSequence()
            .filter { it.module == module }
            .minByOrNull { it.triggerAtMs }
            ?: return null
        val waitMs = (next.triggerAtMs - nowMs).coerceAtLeast(0L)
        if (waitMs > STEP_WAIT_MAX_MS) return null
        if (accumulatedWaitMs + waitMs > TOTAL_WAIT_MAX_MS) return null
        return waitMs
    }

    /** 将游戏内识别出的剩余秒数换算为带 2 分钟缓冲的触发时间戳。 */
    fun computeTriggerAtMs(nowMs: Long, remainingSeconds: Int): Long =
        nowMs + remainingSeconds.coerceAtLeast(0) * 1000L + BUFFER_MS
}

/** 首页「基建任务倒计时」五大功能分组。 */
data class HomeInfrastCountdownGroups(
    val harvest: List<RegularCountdownItem> = emptyList(),
    val clue: List<RegularCountdownItem> = emptyList(),
    val fiammetta: List<RegularCountdownItem> = emptyList(),
    val primaryShift: List<RegularCountdownItem> = emptyList(),
    val secondaryShift: List<RegularCountdownItem> = emptyList(),
) {
    val isEmpty: Boolean
        get() = harvest.isEmpty() && clue.isEmpty() && fiammetta.isEmpty() &&
            primaryShift.isEmpty() && secondaryShift.isEmpty()
}

/** 筛选窗口内（默认 30 分钟，含暂停期间已到期）即将执行的倒计时，按触发时刻升序。 */
fun upcomingCountdownsWithin(
    items: List<RegularCountdownItem>,
    nowMs: Long,
    windowMs: Long = 30 * 60_000L,
): List<RegularCountdownItem> = items
    .filter { it.triggerAtMs - nowMs <= windowMs }
    .sortedBy { it.triggerAtMs }

/** 公招空栏刷新巡检兜底的唯一键。 */
const val RECRUIT_REFRESH_FALLBACK_ID = "RECRUIT_REFRESH_FALLBACK"

/** 公招空栏刷新巡检兜底的动作类型标识。 */
const val RECRUIT_REFRESH_FALLBACK_ACTION = "REFRESH_FALLBACK"

/** 公招四栏全空时用于检查办公室刷新次数的兜底间隔：5 小时。 */
const val RECRUIT_REFRESH_FALLBACK_INTERVAL_MS = 5 * 60 * 60_000L

/** 判断条目是否为公招四栏全空时的刷新巡检兜底倒计时。 */
fun RegularCountdownItem.isRecruitRefreshFallback(): Boolean =
    module == RegularCountdownModule.RECRUIT && actionType == RECRUIT_REFRESH_FALLBACK_ACTION

/** 构造公招四栏全空时的 5 小时刷新巡检兜底条目，不占用 1~4 号招募位。 */
fun buildRecruitRefreshFallbackItem(nowMs: Long, profileId: String): RegularCountdownItem =
    RegularCountdownItem(
        id = RECRUIT_REFRESH_FALLBACK_ID,
        module = RegularCountdownModule.RECRUIT,
        slotIndex = -1,
        starLevel = 0,
        triggerAtMs = nowMs + RECRUIT_REFRESH_FALLBACK_INTERVAL_MS,
        recordedAtMs = nowMs,
        actionType = RECRUIT_REFRESH_FALLBACK_ACTION,
        profileId = profileId,
    )

/** 将自动公招倒计时映射到 1~4 号招募位（索引 0..3），空闲位为 null。 */
fun mapRecruitSlotCountdowns(items: List<RegularCountdownItem>): List<RegularCountdownItem?> {
    val bySlot = items
        .asSequence()
        .filter { it.module == RegularCountdownModule.RECRUIT && it.slotIndex in 0..3 }
        .sortedBy { it.triggerAtMs }
        .groupBy { it.slotIndex }
    return (0..3).map { slot -> bySlot[slot]?.firstOrNull() }
}

/** 按基建五大功能分组归类倒计时条目，组内按触发时刻升序。 */
fun groupInfrastCountdowns(items: List<RegularCountdownItem>): HomeInfrastCountdownGroups {
    val infrast = items
        .filter { it.module == RegularCountdownModule.INFRAST }
        .sortedBy { it.triggerAtMs }
    return HomeInfrastCountdownGroups(
        harvest = infrast.filter { it.actionType == "HARVEST" },
        clue = infrast.filter { it.actionType == "CLUE_POLL" || it.actionType == "CLUE_EXCHANGE" },
        fiammetta = infrast.filter { it.actionType == "FIAMMETTA_SWAP" },
        primaryShift = infrast.filter {
            it.actionType == "SHIFT_OUT" || it.actionType == "SHIFT_BACK" || it.actionType == "SHIFT_BACK_RESCAN"
        },
        secondaryShift = infrast.filter { it.actionType == "SECONDARY_SHIFT" },
    )
}

/** 旧条目没有可恢复的来源档案，仅作为当前默认档的兼容项；新条目始终严格匹配。 */
fun RegularCountdownItem.belongsToProfile(profileId: String?): Boolean =
    this.profileId == profileId || this.profileId.isBlank() || this.profileId == "default"
