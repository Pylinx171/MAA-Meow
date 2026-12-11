package com.aliothmoon.maameow

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Test

/** 运行模式卡迁到设置页后继续校验原有说明文本约束。 */
class HomeViewRunModeCardContractTest {

    /** 约束跟随真实卡片源码，避免只检查已经迁空的首页。 */
    @Test
    fun runModeCard_doesNotRenderSecondaryDescriptionText() {
        val source = resolveSourceFile(
            "src/main/java/com/aliothmoon/maameow/presentation/view/settings/HomeDeviceSettingsSection.kt"
        ).readText()

        assertFalse(source.contains("R.string.home_run_mode_fg_desc"))
        assertFalse(source.contains("R.string.home_run_mode_bg_desc"))
    }

    /** 兼容从仓库根目录和应用模块启动测试。 */
    private fun resolveSourceFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app/$relativePath"),
            File("../app/$relativePath"),
        )
        val file = candidates.firstOrNull { it.isFile }
        checkNotNull(file) { "Source file not found for test: $relativePath" }
        return file
    }
}
