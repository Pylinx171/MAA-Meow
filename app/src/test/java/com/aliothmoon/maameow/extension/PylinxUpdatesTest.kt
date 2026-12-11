package com.aliothmoon.maameow.extension

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 个人更新协议的纯文本与文件哈希回归，不请求网络或触发安装。 */
class PylinxUpdatesTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private val hash = "a".repeat(64)
    private val manifest = """
        {
          "schema":1,
          "app":{"versionName":"0.29.0","versionCode":1016,"abi":"arm64-v8a",
                 "asset":{"url":"https://github.com/Pylinx171/MAA-Meow/releases/download/v0.29.0-1016/MaaMeow-v0.29.0-1016-arm64-v8a.apk","sha256":"$hash"}},
          "resource":{"core":"v6.23.2","version":"2026-11-23 12:34:56.000",
                 "asset":{"url":"https://github.com/Pylinx171/MAA-Meow/releases/download/v0.29.0-1016/MaaResource.zip","sha256":"$hash"}}
        }
    """.trimIndent()

    /** 有效清单保留应用、核心版本与哈希，并格式化展示版本。 */
    @Test
    fun forkIndexContainsExpectedVersions() {
        val index = PylinxUpdates.parseIndex(manifest)
        assertEquals(1016, index.app.versionCode)
        assertEquals("v6.23.2", index.resource.core)
        assertEquals(hash, index.resource.asset.sha256)
        assertEquals("v0.29.0 (1016)", formatPylinxDisplayVersion("0.29.0", 1016))
    }

    /** 来源不匹配或校验值不完整时必须拒绝清单。 */
    @Test
    fun indexRejectsAnUnexpectedSourceOrChecksum() {
        assertThrows(IllegalArgumentException::class.java) {
            PylinxUpdates.parseIndex(manifest.replace("Pylinx171/MAA-Meow", "Aliothmoon/MAA-Meow"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PylinxUpdates.parseIndex(manifest.replace(hash, "incorrect"))
        }
    }

    /** 真实字节摘要一致才通过，文件被改写后必须失败。 */
    @Test
    fun hashCheckRejectsChangedBytes() = runBlocking {
        val file = temporaryFolder.newFile()
        file.writeText("abc")
        val asset = UpdateAsset("unused", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        assertTrue(asset.verifies(file))
        file.writeText("changed")
        assertFalse(asset.verifies(file))
    }
}
