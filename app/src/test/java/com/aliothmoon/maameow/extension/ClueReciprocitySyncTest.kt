package com.aliothmoon.maameow.extension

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
}
