package com.aliothmoon.maameow.extension

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.koin.core.context.GlobalContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.time.*

/**
 * 礼尚往来协议、开关与账本摘要入口；仅为受支持客户端和带标记的 Core 启用。
 * sentPending 表示我已赠送、对方尚未回赠；receivedUnreciprocated 表示对方已赠送、我尚未回赠。
 * 隐藏好友名只改变展示掩码，账本身份与赠送次数不变，不把两种方向的欠账合并。
 */
object ClueReciprocity {
    private const val PREFERENCES = "clue_reciprocity"
    private const val KEY_RESET_EPOCH = "__reset_epoch__"
    private const val KEY_HIDE_FRIEND_NAMES = "__hide_friend_names__"
    private const val CORE_MARKER = "pylinx/clue-reciprocity"
    private const val LEDGER_DIR_NAME = "clue-reciprocity"
    internal const val RECORD_EXPIRY_DAYS = 180L

    internal val stateRevision = MutableStateFlow(0L)

    /** 目前仅支持官服与 B 服简体中文界面，不因界面语言切换扩大识别范围。 */
    fun supportsClient(clientType: String): Boolean = clientType == "Official" || clientType == "Bilibili"

    /** 以当前首选 ABI 对应的 Core 标记判断可用性，缺失标记时保持关闭。 */
    fun isAvailable(context: Context): Boolean = try {
        val abi = Build.SUPPORTED_ABIS.firstOrNull()
        abi != null && context.assets.open("$CORE_MARKER-$abi").use { true }
    } catch (_: IOException) {
        false
    }

    /** 按基建任务编号读取独立开关，缺省不启用。 */
    fun isEnabled(context: Context, taskId: String): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(taskId, false)

    /** 任务、客户端与本地 Core 条件全部满足后才视为生效。 */
    fun isActive(context: Context, taskId: String?, clientType: String): Boolean =
        taskId != null && isAvailable(context) && supportsClient(clientType) && isEnabled(context, taskId)

    /** 读取单调递增的重置代数，供独立 Core 数据目录同步清账。 */
    fun getResetEpoch(context: Context): Long =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getLong(KEY_RESET_EPOCH, 0L)

    /** 将配置档和客户端编码为十六进制文件键，避免路径字符干扰与跨服串账。 */
    fun ledgerKey(profileId: String, clientType: String): String =
        "$profileId:$clientType".encodeToByteArray().joinToString("") { "%02x".format(it.toInt() and 255) }

    /** 递增重置代数并清理本机账本；通知界面刷新，但不伪造远端清理结果。 */
    fun resetLedgers(context: Context, reason: String = "disabled") {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val nextEpoch = prefs.getLong(KEY_RESET_EPOCH, 0L) + 1L
        prefs.edit().putLong(KEY_RESET_EPOCH, nextEpoch).apply()
        val deleted = clearAllLedgers(context)
        Timber.i("ClueReciprocity: reset reason=%s cleared=%d epoch=%d", reason, deleted, nextEpoch)
        stateRevision.value = stateRevision.value + 1L
    }

    /** 保存任务开关；由开启变为关闭时重置所有账号账本。 */
    fun setEnabled(context: Context, taskId: String, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val wasEnabled = prefs.getBoolean(taskId, false)
        prefs.edit().putBoolean(taskId, enabled).apply()
        if (!enabled && wasEnabled) {
            resetLedgers(context, "disabled task=$taskId")
        } else {
            Timber.i("ClueReciprocity: enabled=%s task=%s", enabled, taskId)
            stateRevision.value = stateRevision.value + 1L
        }
    }

    /**
     * 规则 7：取消勾选「礼尚往来」时清空本机全部礼尚往来账本文件（所有账号），
     * 并配合递增 resetEpoch 确保 LOCAL_TMP 等独立数据目录在下次运行时同步清空重置。
     */
    fun clearAllLedgers(context: Context): Int {
        var deleted = 0
        val candidates = buildList {
            context.getExternalFilesDir(null)?.let { add(File(it, "Maa/$LEDGER_DIR_NAME")) }
            add(File(context.filesDir, "Maa/$LEDGER_DIR_NAME"))
        }
        for (dir in candidates) {
            if (!dir.isDirectory) continue
            dir.listFiles()?.forEach { file ->
                if (runCatching { file.deleteRecursively() }.getOrDefault(false)) {
                    deleted++
                }
            }
        }
        return deleted
    }

    /** 推进本地展示版本，触发订阅者重新读取账本和隐私状态。 */
    fun notifyLedgerChanged() {
        stateRevision.value = stateRevision.value + 1L
    }

    /** 读取礼尚往来好友列表是否隐藏明文名称（眼睛闭合状态）。 */
    fun isFriendNamesHidden(context: Context): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(KEY_HIDE_FRIEND_NAMES, false)

    /** 切换礼尚往来好友列表隐私遮罩状态并通知界面刷新。 */
    fun setFriendNamesHidden(context: Context, hidden: Boolean) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_HIDE_FRIEND_NAMES, hidden).apply()
        notifyLedgerChanged()
    }

    /** 格式化单条好友赠送计数：隐藏模式将名称逐字替换为 '*'，保留次数后缀。 */
    fun formatFriendCountEntry(entry: ClueFriendCount, hideNames: Boolean): String {
        val displayName = if (hideNames) "*".repeat(entry.name.length) else entry.name
        return if (entry.count > 1) "$displayName ×${entry.count}" else displayName
    }

    /** 单方向好友聚合计数；脱敏只替换姓名，计数大于一时保留次数后缀。 */
    data class ClueFriendCount(val name: String, val count: Int)

    /** 两张独立欠账表：我已赠送待回赠，以及我已收到待回赠，不能互换或合并。 */
    data class ClueLedgerSummary(
        val sentPending: List<ClueFriendCount> = emptyList(),
        val receivedUnreciprocated: List<ClueFriendCount> = emptyList(),
    )

    /** 解析礼尚往来账本 JSON 中的「我已赠送(对方未回赠)」与「我未回赠(对方已赠送)」名单，自动过滤满 180 天到期记录。 */
    fun parseLedgerSummaryJson(rawJson: String, today: LocalDate = LocalDate.now()): ClueLedgerSummary {
        val root = runCatching { Json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return ClueLedgerSummary()
        return ClueLedgerSummary(
            sentPending = aggregateFriendCounts(root["sent_pending"] as? JsonArray, "recipient", "sent_date", today),
            receivedUnreciprocated = aggregateFriendCounts(root["gifts"] as? JsonArray, "sender", "received_date", today),
        )
    }

    /** 读取本机礼尚往来账本文件并返回合并计数后的双好友列表。 */
    fun readLedgerSummary(
        context: Context,
        profileId: String?,
        clientType: String,
    ): ClueLedgerSummary {
        if (profileId.isNullOrBlank() || !supportsClient(clientType)) return ClueLedgerSummary()
        val dir = context.getExternalFilesDir(null)?.let { File(it, "Maa/$LEDGER_DIR_NAME") }
            ?.takeIf { it.isDirectory }
            ?: File(context.filesDir, "Maa/$LEDGER_DIR_NAME").takeIf { it.isDirectory }
            ?: return ClueLedgerSummary()
        val key = ledgerKey(profileId, clientType)
        val playerId = runCatching { File(dir, "last_player_$key.txt").readText().trim() }.getOrDefault("")
        val ledgerFile = if (playerId.isNotEmpty()) {
            File(dir, "player_${clientType}_$playerId.json").takeIf { it.isFile } ?: File(dir, "$key.json")
        } else {
            File(dir, "$key.json")
        }
        if (!ledgerFile.isFile) return ClueLedgerSummary()
        return runCatching { parseLedgerSummaryJson(ledgerFile.readText()) }.getOrDefault(ClueLedgerSummary())
    }

    /** 按方向指定的姓名字段分别聚合，跳过已满 180 天未销账记录；次数降序、同次数按姓名排序。 */
    private fun aggregateFriendCounts(
        arr: JsonArray?,
        primaryKey: String,
        dateKey: String,
        today: LocalDate,
    ): List<ClueFriendCount> {
        if (arr == null || arr.isEmpty()) return emptyList()
        val counts = linkedMapOf<String, Int>()
        for (elem in arr) {
            val obj = elem as? JsonObject ?: continue
            if (isEntryExpired(obj, dateKey, today)) continue
            val name = (obj[primaryKey] ?: obj["name"])?.jsonPrimitive?.content?.trim().orEmpty()
            if (name.isNotEmpty()) {
                counts[name] = (counts[name] ?: 0) + 1
            }
        }
        return counts.entries
            .map { ClueFriendCount(it.key, it.value) }
            .sortedWith(compareByDescending<ClueFriendCount> { it.count }.thenBy { it.name })
    }

    /** 判断单条账本记录是否自起始日起满 180 天到期；日期缺失或无法解析时不误删。 */
    private fun isEntryExpired(obj: JsonObject, dateKey: String, today: LocalDate): Boolean {
        val startDate = obj[dateKey]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            ?: obj["expires"]?.jsonPrimitive?.content?.toLongOrNull()?.takeIf { it > 0L }
                ?.let { Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).toLocalDate() }
            ?: return false
        return !startDate.plusDays(RECORD_EXPIRY_DAYS).isAfter(today)
    }

    /** 仅改写已启用的基建运行参数；关闭原赠送与交流路径，交给独立 Core 协议处理。 */
    fun taskParams(
        config: Any,
        taskId: String,
        profileId: String,
        clientType: String,
        task: MaaTaskParams,
    ): MaaTaskParams {
        if (config !is InfrastConfig || task.type != MaaTaskType.INFRAST ||
            profileId.isBlank() || !supportsClient(clientType)
        ) return task
        val context: Context = GlobalContext.getOrNull()?.getOrNull() ?: return task
        if (!isEnabled(context, taskId) || !isAvailable(context)) return task

        val params = Json.parseToJsonElement(task.params) as JsonObject
        val ledgerKey = ledgerKey(profileId, clientType)
        val resetEpoch = getResetEpoch(context)
        return task.copy(params = JsonObject(params + mapOf(
            "reception_clue_exchange" to JsonPrimitive(false),
            "reception_send_clue" to JsonPrimitive(false),
            "reception_clue_reciprocity" to JsonPrimitive(ledgerKey),
            "reception_clue_reciprocity_client" to JsonPrimitive(clientType),
            "reception_clue_reciprocity_epoch" to JsonPrimitive(resetEpoch),
        )).toString())
    }
}

/** 订阅开关版本并重新计算可用状态，不从组合函数启动任务。 */
@Composable
fun rememberClueReciprocityEnabled(taskId: String?, clientType: String): Boolean {
    val context = LocalContext.current
    val revision by ClueReciprocity.stateRevision.collectAsStateWithLifecycle()
    return remember(context, taskId, clientType, revision) {
        ClueReciprocity.isActive(context, taskId, clientType)
    }
}

/** 以资源文案呈现独立开关；客户端或 Core 不支持时禁用操作。 */
@Composable
fun ClueReciprocitySetting(taskId: String, clientType: String) {
    val context = LocalContext.current
    val hasCore = remember(context) { ClueReciprocity.isAvailable(context) }
    val available = hasCore && ClueReciprocity.supportsClient(clientType)
    val revision by ClueReciprocity.stateRevision.collectAsStateWithLifecycle()
    val enabled = remember(context, taskId, revision) {
        ClueReciprocity.isEnabled(context, taskId)
    }
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(
            value = enabled,
            enabled = available,
            role = Role.Checkbox,
            onValueChange = {
                ClueReciprocity.setEnabled(context, taskId, it)
            },
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = enabled, onCheckedChange = null, enabled = available)
        Column {
            Text(stringResource(R.string.pylinx_clue_reciprocity_title))
            Text(
                stringResource(
                    when {
                        available -> R.string.pylinx_clue_reciprocity_description
                        !hasCore -> R.string.pylinx_clue_reciprocity_unavailable
                        else -> R.string.pylinx_clue_reciprocity_unsupported_client
                    }
                ),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
