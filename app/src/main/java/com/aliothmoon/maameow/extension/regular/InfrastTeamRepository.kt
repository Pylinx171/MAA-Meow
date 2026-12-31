package com.aliothmoon.maameow.extension.regular

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.data.repository.ProfileShardStore
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/** 单支基建预设队列记录。 */
@Serializable
data class InfrastTeamRecord(
    val queueIndex: Int,
    val operators: List<String> = emptyList(),
)

/** 单个基建房间的队伍列表（同名设施已按进驻总览顺序编号）。 */
@Serializable
data class InfrastRoomTeams(
    val roomKey: String,
    val displayName: String,
    val teams: List<InfrastTeamRecord> = emptyList(),
    val product: String = "",
)

/** 用户为单个房间勾选的主力一队与目标二队索引（1-based，0 表示未选择）。 */
@Serializable
data class InfrastRoomSelection(
    val primaryQueueIndex: Int = 0,
    val secondaryQueueIndex: Int = 0,
)

/** 已消耗菲亚配对但尚未确认回岗的目标；独立重试，禁止再次配对。 */
@Serializable
data class PendingFiammettaReapply(
    val targetOperator: String,
    val roomKey: String,
    val displayName: String,
    val primaryQueue: Int,
    val protectQueue: Int = 0,
    val attempts: Int = 1,
)

/** 单个 Profile 下的基建队伍与宿舍空位识别快照。 */
@Serializable
data class InfrastTeamSnapshot(
    val dormCount: Int = 0,
    val dormCapacity: Int = 0,
    val dormNames: List<String> = emptyList(),
    val rooms: List<InfrastRoomTeams> = emptyList(),
    val selections: Map<String, InfrastRoomSelection> = emptyMap(),
    val pendingShiftOutRooms: List<String> = emptyList(),
    val pendingShiftBackRooms: List<String> = emptyList(),
    val lastShiftOutGameDay: String = "",
    val selectionOrder: List<String> = emptyList(),
    val hasShownCandidateHint: Boolean = false,
    val fiammettaNextIndex: Int = 0,
    val fiammettaRecoverAtMs: Long = 0L,
    val fiammettaDeferred: Boolean = false,
    val pendingFiammettaReapply: PendingFiammettaReapply? = null,
    val syncTimeMillis: Long = 0L,
) {
    val hasSynced: Boolean get() = syncTimeMillis > 0L

    /** 判断按每天 04:00 切日的今日是否已执行过定时换班。 */
    fun hasShiftedOutToday(
        nowMs: Long = System.currentTimeMillis(),
        zoneId: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    ): Boolean = lastShiftOutGameDay == RegularInfrastShiftPlanner.currentGameDay(nowMs, zoneId)


}

/**
 * 基建队伍与宿舍空位分片仓库：
 * 参照 [com.aliothmoon.maameow.data.repository.OperBoxRepository] 按 Profile 隔离持久化，
 * 供「更新数据 · 队伍识别」写入及「定期除草 · 定时换班」读取与保存主力队勾选状态。
 */
class InfrastTeamRepository(
    store: DataStore<Preferences>,
    taskChainState: TaskChainState,
) {
    private val shards = ProfileShardStore(
        store = store,
        taskChainState = taskChainState,
        keyPrefix = KEY_PREFIX,
        serializer = InfrastTeamSnapshot.serializer(),
        empty = ::InfrastTeamSnapshot,
    )

    val snapshot: StateFlow<InfrastTeamSnapshot> get() = shards.snapshot

    val allSnapshots: StateFlow<Map<String, InfrastTeamSnapshot>> get() = shards.all

    val isLoaded: StateFlow<Boolean> get() = shards.isLoaded

    /** 读取指定配置档快照；未指定时读取当前档，不跨页面借用数据。 */
    fun snapshotOf(profileId: String?): InfrastTeamSnapshot =
        if (profileId.isNullOrEmpty()) snapshot.value
        else shards.all.value[profileId] ?: InfrastTeamSnapshot()

    /** 启动分片加载与删除事件订阅。 */
    fun start() = shards.start()

    /** 保存最新识别到的基建队伍与宿舍空位，并保留仍存在房间的历史勾选状态。 */
    fun setScanResult(
        dormCount: Int,
        dormCapacity: Int,
        dormNames: List<String>,
        rooms: List<InfrastRoomTeams>,
        profileId: String? = null,
    ) {
        val validKeys = rooms.mapTo(HashSet()) { it.roomKey }
        val transform: (InfrastTeamSnapshot) -> InfrastTeamSnapshot = { prev ->
            InfrastTeamSnapshot(
                dormCount = dormCount,
                dormCapacity = dormCapacity,
                dormNames = dormNames,
                rooms = rooms.map { room -> room.copy(product = room.product.ifBlank {
                    prev.rooms.firstOrNull { it.roomKey == room.roomKey }?.product.orEmpty()
                }) },
                selections = prev.selections.filterKeys { it in validKeys },
                pendingShiftBackRooms = prev.pendingShiftBackRooms.filter { it in validKeys },
                lastShiftOutGameDay = prev.lastShiftOutGameDay,
                selectionOrder = prev.selectionOrder.filter { it in validKeys },
                hasShownCandidateHint = prev.hasShownCandidateHint,
                pendingShiftOutRooms = prev.pendingShiftOutRooms.filter { it in validKeys },
                fiammettaNextIndex = prev.fiammettaNextIndex,
                fiammettaRecoverAtMs = prev.fiammettaRecoverAtMs,
                fiammettaDeferred = prev.fiammettaDeferred,
                pendingFiammettaReapply = prev.pendingFiammettaReapply,
                syncTimeMillis = System.currentTimeMillis(),
            )
        }
        if (profileId.isNullOrEmpty()) shards.mutate(transform) else shards.mutate(profileId, transform)
    }

    /** 用已知标准干员名表清洗已落盘快照中的 OCR 脏名；无变化时不触发写盘。 */
    fun sanitizeStoredOperators(knownNames: Collection<String>, profileId: String? = null) {
        if (knownNames.isEmpty()) return
        val current = snapshotOf(profileId)
        val cleanedRooms = RegularInfrastShiftPlanner.sanitizeRooms(current.rooms, knownNames)
        if (cleanedRooms == current.rooms) return
        val transform: (InfrastTeamSnapshot) -> InfrastTeamSnapshot = { prev ->
            prev.copy(rooms = RegularInfrastShiftPlanner.sanitizeRooms(prev.rooms, knownNames))
        }
        if (profileId.isNullOrEmpty()) shards.mutate(transform) else shards.mutate(profileId, transform)
    }

    /** 只更新真实房间的产物；轻量识别不改队伍、勾选与任何定时。 */
    fun updateRoomProduct(roomKey: String, product: String, profileId: String? = null) {
        val transform: (InfrastTeamSnapshot) -> InfrastTeamSnapshot = { prev ->
            val rooms = if (prev.rooms.any { it.roomKey == roomKey }) prev.rooms.map {
                if (it.roomKey == roomKey) it.copy(product = product) else it
            } else prev.rooms + InfrastRoomTeams(roomKey, roomKey, product = product)
            prev.copy(rooms = rooms)
        }
        if (profileId.isNullOrEmpty()) shards.mutate(transform) else shards.mutate(profileId, transform)
    }

    /** 更新指定房间的主力一队 / 目标二队勾选状态。 */
    fun updateSelection(
        roomKey: String,
        selection: InfrastRoomSelection,
        profileId: String? = null,
    ) {
        val transform: (InfrastTeamSnapshot) -> InfrastTeamSnapshot = { prev ->
            val updated = prev.selections.toMutableMap()
            if (selection.primaryQueueIndex <= 0 && selection.secondaryQueueIndex <= 0) {
                updated.remove(roomKey)
            } else {
                updated[roomKey] = selection
            }
            // 旧档首次编辑先保留既有勾选顺序，再追加新房间，避免老主队被挤到候选。
            val prior = prev.selectionOrder + prev.rooms.filter {
                (prev.selections[it.roomKey]?.primaryQueueIndex ?: 0) > 0
            }.map { it.roomKey }.filterNot { it in prev.selectionOrder }
            val order = prior.filterNot { it == roomKey && selection.primaryQueueIndex <= 0 }
            prev.copy(selections = updated, selectionOrder =
                if (selection.primaryQueueIndex > 0 && roomKey !in order) order + roomKey else order)
        }
        if (profileId.isNullOrEmpty()) shards.mutate(transform) else shards.mutate(profileId, transform)
    }

    /** 保存超宿舍容量顺延待换下的房间键列表。 */
    fun updatePendingShiftOutRooms(rooms: List<String>, profileId: String? = null) {
        val transform: (InfrastTeamSnapshot) -> InfrastTeamSnapshot = { prev ->
            prev.copy(pendingShiftOutRooms = rooms)
        }
        if (profileId.isNullOrEmpty()) shards.mutate(transform) else shards.mutate(profileId, transform)
    }

    /** 保存已换下但尚未换回一队的房间键列表（停止定时任务时保留，取消勾选定时换班时清空）。 */
    fun updatePendingShiftBackRooms(rooms: List<String>, profileId: String? = null) {
        val deduped = rooms.distinct()
        val transform: (InfrastTeamSnapshot) -> InfrastTeamSnapshot = { prev ->
            prev.copy(pendingShiftBackRooms = deduped)
        }
        if (profileId.isNullOrEmpty()) shards.mutate(transform) else shards.mutate(profileId, transform)
    }

    /** 记录今日（按 04:00 切日）已执行过定时换班。 */
    fun markShiftedOutToday(
        nowMs: Long = System.currentTimeMillis(),
        profileId: String? = null,
    ) {
        val gameDay = RegularInfrastShiftPlanner.currentGameDay(nowMs)
        val transform: (InfrastTeamSnapshot) -> InfrastTeamSnapshot = { prev ->
            prev.copy(lastShiftOutGameDay = gameDay)
        }
        if (profileId.isNullOrEmpty()) shards.mutate(transform) else shards.mutate(profileId, transform)
    }

    /** 用户确认一次候选提示后按配置档持久化，后续超容量勾选不再打扰。 */
    fun markCandidateHintShown(profileId: String? = null) {
        val transform: (InfrastTeamSnapshot) -> InfrastTeamSnapshot = { it.copy(hasShownCandidateHint = true) }
        if (profileId.isNullOrEmpty()) shards.mutate(transform) else shards.mutate(profileId, transform)
    }

    /** 保存菲亚换心情下一轮目标游标（0 / 1 交替）。 */
    fun updateFiammettaNextIndex(nextIndex: Int, profileId: String? = null) {
        val safe = nextIndex.coerceAtLeast(0)
        val transform: (InfrastTeamSnapshot) -> InfrastTeamSnapshot = { prev ->
            prev.copy(fiammettaNextIndex = safe)
        }
        if (profileId.isNullOrEmpty()) shards.mutate(transform) else shards.mutate(profileId, transform)
    }

    /** 保存上次读取的菲亚梅塔回满时间与是否因临近换班被延后的状态。 */
    fun updateFiammettaStatus(
        recoverAtMs: Long,
        deferred: Boolean,
        profileId: String? = null,
    ) {
        val transform: (InfrastTeamSnapshot) -> InfrastTeamSnapshot = { prev ->
            prev.copy(fiammettaRecoverAtMs = recoverAtMs, fiammettaDeferred = deferred)
        }
        if (profileId.isNullOrEmpty()) shards.mutate(transform) else shards.mutate(profileId, transform)
    }

    /** 按档案保存或清除待回岗目标，沿用分片持久化以跨重启恢复。 */
    fun updatePendingFiammettaReapply(pending: PendingFiammettaReapply?, profileId: String? = null) {
        val transform: (InfrastTeamSnapshot) -> InfrastTeamSnapshot = { it.copy(pendingFiammettaReapply = pending) }
        if (profileId.isNullOrEmpty()) shards.mutate(transform) else shards.mutate(profileId, transform)
    }

    companion object {
        private const val KEY_PREFIX = "infrast_teams_"

        private val Context.infrastTeamStore: DataStore<Preferences> by preferencesDataStore(
            name = "infrast_teams",
            corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        )

        /** 创建独立基建分片仓库并启动加载。 */
        fun create(context: Context, taskChainState: TaskChainState) =
            InfrastTeamRepository(context.infrastTeamStore, taskChainState)
    }
}
