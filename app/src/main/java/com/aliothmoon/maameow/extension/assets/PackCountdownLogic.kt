package com.aliothmoon.maameow.extension.assets

import com.alibaba.fastjson2.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** 采购中心组合包扫描上报的原始倒计时结果；未扫描到的项保持 null。 */
data class MallPackCountdownResult(
    val monthlyCardDays: Int? = null,
    val idInfoPackDays: Int? = null,
    val idInfoPackClaimed: Boolean? = null,
)

/**
 * 按服务器凌晨 04:00 换日规则推演当前剩余天数。
 * - null：尚未同步；
 * - 负数：已过期或未生效，原样返回 -1；
 * - 非负数：扣除已跨过的鹰角历天数，最小归零至 0。
 */
fun computeRemainingServerDays(
    recordedDays: Int?,
    updatedAtMs: Long,
    nowMs: Long = System.currentTimeMillis(),
    zoneId: ZoneId = ZoneId.of("UTC+8"),
): Int? {
    if (recordedDays == null || updatedAtMs <= 0L) return null
    if (recordedDays < 0) return -1
    val recordedDate = Instant.ofEpochMilli(updatedAtMs).atZone(zoneId).minusHours(4L).toLocalDate()
    val nowDate = Instant.ofEpochMilli(nowMs).atZone(zoneId).minusHours(4L).toLocalDate()
    val elapsedDays = ChronoUnit.DAYS.between(recordedDate, nowDate).coerceAtLeast(0L)
    return (recordedDays - elapsedDays).coerceAtLeast(0L).toInt()
}

/** 解析 MaaCore 上报的 MallPackCountdown 载荷；任一勾选字段有效时返回结果。 */
fun parseMallPackCountdown(details: JSONObject?): MallPackCountdownResult? {
    details ?: return null
    val monthlyScanned = details.getBooleanValue("monthly_card_scanned")
    val idPackScanned = details.getBooleanValue("id_info_pack_scanned")
    if (!monthlyScanned && !idPackScanned) return null
    val monthlyDays = if (monthlyScanned) {
        details.getIntValue("monthly_card_days", -1).coerceIn(-1, 3650)
    } else null
    val idPackDays = if (idPackScanned) {
        details.getIntValue("id_info_pack_days", -1).coerceIn(-1, 3650)
    } else null
    val idPackClaimed = if (idPackScanned) {
        details.getBooleanValue("id_info_pack_claimed")
    } else null
    return MallPackCountdownResult(
        monthlyCardDays = monthlyDays,
        idInfoPackDays = idPackDays,
        idInfoPackClaimed = idPackClaimed,
    )
}
