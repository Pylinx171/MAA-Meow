package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.repository.DepotSnapshot
import com.aliothmoon.maameow.domain.models.UserDataUpdateTriggerInterval
import com.aliothmoon.maameow.domain.models.isUserDataUpdateDue
import java.time.LocalDate
import java.time.ZoneId

/** 纯逻辑无人机规划：当天仓库作为贸易消耗依据，制造站只核对降级产物。 */
object RegularDronePlanner {
    /** 警告使用语义枚举，界面按当前语言渲染，不把中文写死在业务决策里。 */
    enum class Warning { NONE, DEPOT, PRODUCT, CHANGE_PRODUCT, LOW_STOCK }
    /** 无目标表示本轮跳过，仅返回可展示的原因和相关阈值。 */
    data class Decision(val roomKey: String? = null, val warning: Warning = Warning.NONE, val threshold: Int = 0)

    fun itemId(product: String): String? = when (product) {
        "Money", "PureGold" -> "3003"
        "SyntheticJade", "OriginStone" -> "3141"
        else -> null
    }

    /** 兼容旧档空目标；优先实际第一间贸易站，不凭空选择制造站。 */
    fun targetRoomKey(config: InfrastConfig, rooms: List<InfrastRoomTeams>): String =
        config.regularDroneTargetRoomKey.ifBlank {
            rooms.firstOrNull { it.roomKey == "贸易站#1" }?.roomKey
                ?: rooms.firstOrNull { it.roomKey.startsWith("贸易站#") }?.roomKey ?: "贸易站#1"
        }

    fun needsDailyDepotRefresh(
        config: InfrastConfig, rooms: List<InfrastRoomTeams>, depot: DepotSnapshot,
        yjToday: LocalDate, yjZone: ZoneId,
    ): Boolean = config.regularDroneEnabled &&
        listOf(targetRoomKey(config, rooms), config.regularDroneFallbackRoomKey).any { it.startsWith("贸易站#") } &&
        isUserDataUpdateDue(depot.syncTimeMillis, UserDataUpdateTriggerInterval.DAILY, yjToday, yjZone)

    /** 缺少当天仓库或贸易产物时保守跳过；制造主目标不受库存阈值限制。 */
    fun decide(
        config: InfrastConfig, rooms: List<InfrastRoomTeams>, depot: DepotSnapshot,
        yjToday: LocalDate, yjZone: ZoneId,
    ): Decision {
        if (!config.regularDroneEnabled) return Decision()
        val main = targetRoomKey(config, rooms)
        val room = rooms.firstOrNull { it.roomKey == main } ?: return Decision(warning = Warning.PRODUCT)
        if (main.startsWith("制造站#")) return Decision(main)
        if (!main.startsWith("贸易站#")) return Decision(warning = Warning.PRODUCT)
        if (needsDailyDepotRefresh(config, rooms, depot, yjToday, yjZone)) return Decision(warning = Warning.DEPOT)
        val item = itemId(room.product) ?: return Decision(warning = Warning.PRODUCT)
        if (depot.countOf(item) >= config.regularDroneTargetThreshold.coerceAtLeast(0)) return Decision(main)
        return fallback(config, rooms, depot, item)
    }

    /** 贸易不足时仅允许匹配消耗品的制造站，或库存达标的备选贸易站。 */
    private fun fallback(config: InfrastConfig, rooms: List<InfrastRoomTeams>, depot: DepotSnapshot, item: String): Decision {
        val key = config.regularDroneFallbackRoomKey
        val room = rooms.firstOrNull { it.roomKey == key }
        if (key.startsWith("制造站#")) {
            return if (room != null && itemId(room.product) == item) Decision(key)
            else Decision(warning = Warning.CHANGE_PRODUCT, threshold = config.regularDroneTargetThreshold)
        }
        if (key.startsWith("贸易站#") && room != null) {
            val fallbackItem = itemId(room.product) ?: return Decision(warning = Warning.PRODUCT)
            if (depot.countOf(fallbackItem) >= config.regularDroneFallbackThreshold.coerceAtLeast(0)) return Decision(key)
            return Decision(warning = Warning.LOW_STOCK, threshold = config.regularDroneFallbackThreshold)
        }
        return Decision(warning = Warning.LOW_STOCK, threshold = config.regularDroneTargetThreshold)
    }
}
