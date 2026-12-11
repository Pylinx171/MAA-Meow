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
    data class Decision(
        val roomKey: String? = null, val warning: Warning = Warning.NONE, val threshold: Int = 0,
        val targetRoomName: String = "", val targetProduct: String = "", val currentStock: Int = 0,
        val fallbackRoomName: String = "", val fallbackProduct: String = "",
    )

    /** 将真实产物标记映射到库存物品；未知产物保守返回空。 */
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

    /** 贸易目标必须有当天库存；制造目标不凭空要求库存阈值。 */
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
        val context = Decision(targetRoomName = roomDisplayName(rooms, main))
        val room = rooms.firstOrNull { it.roomKey == main } ?: return context.copy(warning = Warning.PRODUCT)
        if (main.startsWith("制造站#")) return Decision(main)
        if (!main.startsWith("贸易站#")) return context.copy(warning = Warning.PRODUCT)
        if (needsDailyDepotRefresh(config, rooms, depot, yjToday, yjZone)) return context.copy(warning = Warning.DEPOT)
        val item = itemId(room.product) ?: return context.copy(warning = Warning.PRODUCT)
        if (depot.countOf(item) >= config.regularDroneTargetThreshold.coerceAtLeast(0)) return Decision(main)
        return fallback(config, rooms, depot, item, context.copy(
            targetProduct = room.product, currentStock = depot.countOf(item),
            threshold = config.regularDroneTargetThreshold))
    }

    /** 贸易不足时仅允许匹配消耗品的制造站，或库存达标的备选贸易站。 */
    private fun fallback(
        config: InfrastConfig, rooms: List<InfrastRoomTeams>, depot: DepotSnapshot,
        item: String, context: Decision,
    ): Decision {
        val key = config.regularDroneFallbackRoomKey
        val room = rooms.firstOrNull { it.roomKey == key }
        if (key.startsWith("制造站#")) {
            return if (room != null && itemId(room.product) == item) Decision(key)
            else context.copy(warning = Warning.CHANGE_PRODUCT,
                fallbackRoomName = roomDisplayName(rooms, key), fallbackProduct = room?.product.orEmpty())
        }
        if (key.startsWith("贸易站#") && room != null) {
            val fallbackContext = Decision(targetRoomName = roomDisplayName(rooms, key), targetProduct = room.product,
                threshold = config.regularDroneFallbackThreshold)
            val fallbackItem = itemId(room.product) ?: return fallbackContext.copy(warning = Warning.PRODUCT)
            if (depot.countOf(fallbackItem) >= config.regularDroneFallbackThreshold.coerceAtLeast(0)) return Decision(key)
            return fallbackContext.copy(warning = Warning.LOW_STOCK, currentStock = depot.countOf(fallbackItem))
        }
        return context.copy(warning = Warning.LOW_STOCK)
    }

    /** 显示扫描到的设施名，缺失时移除内部编号分隔符。 */
    private fun roomDisplayName(rooms: List<InfrastRoomTeams>, key: String): String =
        rooms.firstOrNull { it.roomKey == key }?.displayName?.takeIf { it.isNotBlank() } ?: key.replace("#", "")
}
