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

object ClueReciprocity {
    private const val PREFERENCES = "clue_reciprocity"
    private const val KEY_RESET_EPOCH = "__reset_epoch__"
    private const val KEY_HIDE_FRIEND_NAMES = "__hide_friend_names__"
    private const val CORE_MARKER = "pylinx/clue-reciprocity"
    private const val LEDGER_DIR_NAME = "clue-reciprocity"

    internal val stateRevision = MutableStateFlow(0L)

    fun supportsClient(clientType: String): Boolean = clientType == "Official" || clientType == "Bilibili"

    fun isAvailable(context: Context): Boolean = try {
        val abi = Build.SUPPORTED_ABIS.firstOrNull()
        abi != null && context.assets.open("$CORE_MARKER-$abi").use { true }
    } catch (_: IOException) {
        false
    }

    fun isEnabled(context: Context, taskId: String): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(taskId, false)

    fun isActive(context: Context, taskId: String?, clientType: String): Boolean =
        taskId != null && isAvailable(context) && supportsClient(clientType) && isEnabled(context, taskId)

    fun getResetEpoch(context: Context): Long =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getLong(KEY_RESET_EPOCH, 0L)

    fun ledgerKey(profileId: String, clientType: String): String =
        "$profileId:$clientType".encodeToByteArray().joinToString("") { "%02x".format(it.toInt() and 255) }

    fun resetLedgers(context: Context, reason: String = "disabled") {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val nextEpoch = prefs.getLong(KEY_RESET_EPOCH, 0L) + 1L
        prefs.edit().putLong(KEY_RESET_EPOCH, nextEpoch).apply()
        val deleted = clearAllLedgers(context)
        Timber.i("ClueReciprocity: reset reason=%s cleared=%d epoch=%d", reason, deleted, nextEpoch)
        stateRevision.value = stateRevision.value + 1L
    }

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

    data class ClueFriendCount(val name: String, val count: Int)

    data class ClueLedgerSummary(
        val sentPending: List<ClueFriendCount> = emptyList(),
        val receivedUnreciprocated: List<ClueFriendCount> = emptyList(),
    )

    /** 解析礼尚往来账本 JSON 中的「我已赠送(对方未回赠)」与「我未回赠(对方已赠送)」名单。 */
    fun parseLedgerSummaryJson(rawJson: String): ClueLedgerSummary {
        val root = runCatching { Json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return ClueLedgerSummary()
        return ClueLedgerSummary(
            sentPending = aggregateFriendCounts(root["sent_pending"] as? JsonArray, "recipient", "name"),
            receivedUnreciprocated = aggregateFriendCounts(root["gifts"] as? JsonArray, "sender", "name"),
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

    private fun aggregateFriendCounts(
        arr: JsonArray?,
        primaryKey: String,
        fallbackKey: String,
    ): List<ClueFriendCount> {
        if (arr == null || arr.isEmpty()) return emptyList()
        val counts = linkedMapOf<String, Int>()
        for (elem in arr) {
            val obj = elem as? JsonObject ?: continue
            val name = (obj[primaryKey] ?: obj[fallbackKey])?.jsonPrimitive?.content?.trim().orEmpty()
            if (name.isNotEmpty()) {
                counts[name] = (counts[name] ?: 0) + 1
            }
        }
        return counts.entries
            .map { ClueFriendCount(it.key, it.value) }
            .sortedWith(compareByDescending<ClueFriendCount> { it.count }.thenBy { it.name })
    }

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

@Composable
fun rememberClueReciprocityEnabled(taskId: String?, clientType: String): Boolean {
    val context = LocalContext.current
    val revision by ClueReciprocity.stateRevision.collectAsStateWithLifecycle()
    return remember(context, taskId, clientType, revision) {
        ClueReciprocity.isActive(context, taskId, clientType)
    }
}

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
