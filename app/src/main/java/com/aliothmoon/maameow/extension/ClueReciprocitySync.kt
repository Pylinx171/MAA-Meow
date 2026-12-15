package com.aliothmoon.maameow.extension

import android.content.Context
import com.aliothmoon.maameow.ICoreHost
import com.aliothmoon.maameow.manager.RemoteServiceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 同步独立 MaaCore worker 的礼尚往来账本到 App 可读目录，并在首次升级时迁移旧账本。
 *
 * v0.30.1 起 worker 将 UserDir 落盘到提权侧运行目录（shell 0700），App 进程无法直读；
 * 本模块通过 ICoreHost 做极简双向桥接：远端为空时迁入旧账本，远端非空时镜像回本地供 UI 展示。
 */
object ClueReciprocitySync {
    private const val LEDGER_DIR_NAME = "clue-reciprocity"
    private const val MAX_FILE_BYTES = 256 * 1024

    private val started = AtomicBoolean(false)
    private val syncMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var appContext: Context? = null

    /** 主进程启动后调用一次，监听提权服务连接并在每次重连时对账礼尚往来账本。 */
    fun start(context: Context) {
        appContext = context.applicationContext
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            RemoteServiceManager.state.collect { state ->
                if (state is RemoteServiceManager.ServiceState.Connected) {
                    val host = runCatching { state.service.coreHost }.getOrNull()
                    if (host != null) syncNow(host)
                }
            }
        }
    }

    /** 立即与远端 worker 同步一次账本（供连接恢复与礼尚往来任务完成回调调用）。 */
    suspend fun syncNow(host: ICoreHost? = null) {
        val context = appContext ?: return
        val resolvedHost = host ?: runCatching {
            (RemoteServiceManager.state.value as? RemoteServiceManager.ServiceState.Connected)?.service?.coreHost
        }.getOrNull() ?: return
        withContext(Dispatchers.IO) {
            syncMutex.withLock {
                val mirrorDir = resolveMirrorDir(context)
                val localEpoch = ClueReciprocity.getResetEpoch(context)
                val localSnapshot = readDirectorySnapshot(mirrorDir)
                if (localSnapshot.keys.any { it.endsWith(".json") }) {
                    val seeded = runCatching {
                        resolvedHost.seedClueLedgersIfEmpty(encodeSnapshot(localSnapshot))
                    }.onFailure {
                        Timber.w(it, "ClueReciprocitySync: seed legacy ledgers failed")
                    }.getOrDefault(0)
                    if (seeded > 0) Timber.i("ClueReciprocitySync: migrated %d legacy ledger files to worker", seeded)
                }
                val rawRemote = runCatching { resolvedHost.readClueLedgersJson() }
                    .onFailure { Timber.w(it, "ClueReciprocitySync: read remote ledgers failed") }
                    .getOrNull()
                    ?: return@withLock
                val remoteSnapshot = decodeSnapshot(rawRemote)
                val changed = applyRemoteSnapshot(mirrorDir, remoteSnapshot, localEpoch)
                if (changed) {
                    Timber.d("ClueReciprocitySync: mirrored %d remote ledger files", remoteSnapshot.size)
                    ClueReciprocity.notifyLedgerChanged()
                }
            }
        }
    }

    /** 将远端账本快照对账写入本地镜像目录；若远端 epoch 落后于本机重置代数则跳过以防清账回滚。 */
    internal fun applyRemoteSnapshot(
        mirrorDir: File,
        remoteSnapshot: Map<String, String>,
        localResetEpoch: Long,
    ): Boolean {
        val remoteEpoch = remoteSnapshot[".epoch"]?.trim()?.toLongOrNull() ?: 0L
        if (remoteSnapshot.isEmpty()) return false
        if (remoteEpoch < localResetEpoch) {
            Timber.d("ClueReciprocitySync: skip stale remote ledgers epoch=%d < local=%d", remoteEpoch, localResetEpoch)
            return false
        }
        if (!mirrorDir.exists() && !mirrorDir.mkdirs()) return false
        var changed = false
        for ((name, content) in remoteSnapshot) {
            if (!isAllowedFile(name)) continue
            val target = File(mirrorDir, name)
            val current = if (target.isFile) runCatching { target.readText(Charsets.UTF_8) }.getOrNull() else null
            if (current == content) continue
            if (writeAtomic(target, content)) changed = true
        }
        mirrorDir.listFiles()?.forEach { file ->
            if (!file.isFile || !isAllowedFile(file.name)) return@forEach
            if (file.name !in remoteSnapshot && file.delete()) changed = true
        }
        return changed
    }

    internal fun readDirectorySnapshot(dir: File): Map<String, String> {
        if (!dir.isDirectory) return emptyMap()
        val result = linkedMapOf<String, String>()
        dir.listFiles()?.forEach { file ->
            if (!file.isFile || !isAllowedFile(file.name) || file.length() > MAX_FILE_BYTES) return@forEach
            runCatching { result[file.name] = file.readText(Charsets.UTF_8) }
        }
        return result
    }

    internal fun encodeSnapshot(files: Map<String, String>): String =
        JsonObject(files.mapValues { JsonPrimitive(it.value) }).toString()

    internal fun decodeSnapshot(rawJson: String): Map<String, String> {
        val obj = runCatching { Json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyMap()
        val result = linkedMapOf<String, String>()
        for ((name, value) in obj) {
            if (!isAllowedFile(name)) continue
            val content = runCatching { value.jsonPrimitive.content }.getOrNull() ?: continue
            if (content.length <= MAX_FILE_BYTES) result[name] = content
        }
        return result
    }

    private fun resolveMirrorDir(context: Context): File =
        context.getExternalFilesDir(null)?.let { File(it, "Maa/$LEDGER_DIR_NAME") }
            ?: File(context.filesDir, "Maa/$LEDGER_DIR_NAME")

    private fun writeAtomic(target: File, content: String): Boolean {
        val temp = File(target.parentFile, "${target.name}.tmp")
        val ok = runCatching {
            temp.writeText(content, Charsets.UTF_8)
            temp.renameTo(target) || (target.delete() && temp.renameTo(target))
        }.getOrDefault(false)
        if (!ok) temp.delete()
        return ok
    }

    private fun isAllowedFile(name: String): Boolean {
        if (name.isEmpty() || '/' in name || '\\' in name || ".." in name) return false
        return name == ".epoch" || name.endsWith(".json") || (name.startsWith("last_player_") && name.endsWith(".txt"))
    }
}
