package com.aliothmoon.maameow.extension

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.content.res.AssetManager
import android.os.ParcelFileDescriptor
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.core.CoreMountPlanner
import com.aliothmoon.maameow.data.resource.MaaFileSystem
import com.aliothmoon.maameow.data.resource.PackFormat
import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import com.aliothmoon.maameow.remote.CoreMount
import com.aliothmoon.maameow.remote.RemoteRuntimePaths
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 验证礼尚往来账本快照编解码、白名单过滤与重置代数保护。 */
class ClueReciprocitySyncTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun encodeAndDecodeSnapshot_filtersDisallowedNames() {
        val raw = ClueReciprocitySync.encodeSnapshot(
            mapOf(
                ".epoch" to "2",
                "player_Official_148937471.json" to """{"gifts":[{"sender":"Choco#0198"}]}""",
                "last_player_abc.txt" to "148937471",
                "../escape.json" to "bad",
                "notes.txt" to "bad",
            )
        )
        val decoded = ClueReciprocitySync.decodeSnapshot(raw)
        assertEquals(setOf(".epoch", "player_Official_148937471.json", "last_player_abc.txt"), decoded.keys)
        assertEquals("148937471", decoded["last_player_abc.txt"])
    }

    @Test
    fun applyRemoteSnapshot_mirrorsNewFilesAndDeletesStaleOnes() {
        val dir = tempFolder.newFolder("clue-reciprocity")
        File(dir, "stale.json").writeText("{}")
        val snapshot = mapOf(
            ".epoch" to "1",
            "player_Official_148937471.json" to """{"gifts":[{"sender":"Choco#0198"}]}""",
            "last_player_3036.txt" to "148937471",
        )
        assertTrue(ClueReciprocitySync.applyRemoteSnapshot(dir, snapshot, localResetEpoch = 1L))
        assertFalse(File(dir, "stale.json").exists())
        assertEquals(snapshot, ClueReciprocitySync.readDirectorySnapshot(dir))
        // 内容未变化时返回 false，避免多余 UI 刷新
        assertFalse(ClueReciprocitySync.applyRemoteSnapshot(dir, snapshot, localResetEpoch = 1L))
    }

    @Test
    fun applyRemoteSnapshot_skipsStaleEpochAfterLocalReset() {
        val dir = tempFolder.newFolder("clue-reciprocity-reset")
        val staleRemote = mapOf(
            ".epoch" to "1",
            "player_Official_148937471.json" to """{"gifts":[{"sender":"OldFriend#0001"}]}""",
        )
        assertFalse(ClueReciprocitySync.applyRemoteSnapshot(dir, staleRemote, localResetEpoch = 2L))
        assertTrue(ClueReciprocitySync.readDirectorySnapshot(dir).isEmpty())
    }

    /** 锁死上游 USER_DIR 挂载路径契约，防止路径漂移导致礼尚往来账本再次静默失效。 */
    @Test
    fun coreMountPlanner_mountsUserDirToWorkerUserDir() {
        val internalFiles = tempFolder.newFolder("contract_internal")
        val internalCache = tempFolder.newFolder("contract_cache")
        val externalFiles = tempFolder.newFolder("contract_external")
        val assets = mockk<AssetManager>(relaxed = true) {
            every { openFd(PackFormat.BASE_PACK_FILE_NAME) } returns mockk<AssetFileDescriptor>(relaxed = true)
        }
        val ctx = mockk<Context>(relaxed = true) {
            every { filesDir } returns internalFiles
            every { cacheDir } returns internalCache
            every { getExternalFilesDir(null) } returns externalFiles
            every { getAssets() } returns assets
        }
        val pathConfig = MaaPathConfig(ctx)
        val fileSystem = mockk<MaaFileSystem>(relaxed = true)
        mockkStatic(ParcelFileDescriptor::class)
        val plan = try {
            every { ParcelFileDescriptor.open(any(), any()) } returns mockk(relaxed = true)
            every { ParcelFileDescriptor.dup(any()) } returns mockk(relaxed = true)
            CoreMountPlanner(ctx, pathConfig, fileSystem).build("Official", emptyMap(), overridesEnabled = false)
        } finally {
            unmockkStatic(ParcelFileDescriptor::class)
        }
        val userDirMount = plan.mounts.single { it.vpath == MaaVfsPaths.USER_DIR }
        val driftHint = "上游修改了 USER_DIR 挂载策略，请同步检查 CoreHostImpl 与 ClueReciprocitySync"
        assertEquals(driftHint, CoreMount.KIND_LOCAL, userDirMount.kind)
        assertEquals(driftHint, RemoteRuntimePaths.WORKER_USER_DIR, userDirMount.extraPath)
    }
}
