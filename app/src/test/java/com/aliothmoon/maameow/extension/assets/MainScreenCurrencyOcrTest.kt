package com.aliothmoon.maameow.extension.assets

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 只回放真实设备截图及其尺寸变换；不替代设备端抓帧与持久化验收。 */
class MainScreenCurrencyOcrTest {
    private val expected = MainScreenCurrencyResult(209510, 1525)

    @Test
    fun originalHomeRecognizedExactly() {
        val image = load("k60_home_pos_209510_1525.jpg")
        assertEquals(1280, image.width)
        assertEquals(576, image.height)
        assertEquals(expected, recognize(image))
    }

    @Test
    fun virtualDisplayHomeRecognizedExactly() {
        val bytes = requireNotNull(javaClass.getResourceAsStream(
            "/assets_ocr/k60_vd_1280x720_pos_209510_1525.jpg")).use { it.readBytes() }
        val image = bytes.inputStream().use { requireNotNull(ImageIO.read(it)) }
        assertEquals(1280, image.width)
        assertEquals(720, image.height)
        // JVM 没有 Android 解码器，仅适配解码边界；识别输入仍为真实 JPEG 的完整像素。
        val bitmap = mockk<Bitmap>(relaxed = true)
        every { bitmap.width } returns image.width
        every { bitmap.height } returns image.height
        every { bitmap.getPixels(any(), any(), any(), any(), any(), any(), any()) } answers {
            image.getRGB(arg(3), arg(4), arg(5), arg(6), firstArg<IntArray>(), arg(1), arg(2))
            Unit
        }
        mockkStatic(BitmapFactory::class)
        try {
            every { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) } returns bitmap
            assertEquals(MainScreenCurrencyResult(209510, 1525), MainScreenCurrencyOcr.recognize(bytes))
        } finally { unmockkStatic(BitmapFactory::class) }
    }

    @Test
    fun virtualDisplayFlameHomeRecognizedExactly() {
        val image = load("k60_vd_1280x720_flame_pos_209510_1525.jpg")
        assertEquals(1280, image.width)
        assertEquals(720, image.height)
        assertEquals(MainScreenCurrencyResult(209510, 1525), recognize(image))
    }

    @Test
    fun scaledAndBorderlessHomeRecognizedExactly() {
        for (name in listOf("k60_home_pos_209510_1525.jpg", "k60_vd_1280x720_pos_209510_1525.jpg",
            "k60_vd_1280x720_flame_pos_209510_1525.jpg")) {
            val image = load(name)
            for (scale in listOf(1.5, .75)) {
                val w = (image.width * scale).toInt()
                val h = (image.height * scale).toInt()
                val scaled = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
                val graphics = scaled.createGraphics()
                try {
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                        RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                    graphics.drawImage(image, 0, 0, w, h, null)
                } finally { graphics.dispose() }
                assertEquals("$name ${w}x${h}", expected, recognize(scaled))
            }
            // 原始横屏样本含左右黑边，虚拟屏样本本身已无黑边。
            val borderless = if (name == "k60_home_pos_209510_1525.jpg") image.getSubimage(128, 0, 1024, 576)
                else image
            assertEquals(name, expected, recognize(borderless))
        }
    }

    @Test
    fun nonHomeBlackAndOccludedFramesRejected() {
        assertNull(recognize(load("k60_non_home_neg.jpg")))
        assertNull(MainScreenCurrencyOcr.recognizeFromArgb(IntArray(1280 * 576), 1280, 576))
        val image = load("k60_home_pos_209510_1525.jpg")
        val pixels = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        // 遮住真实截图顶栏，确认缺少锚点时不会覆盖库存。
        pixels.fill(0, 0, image.width * (image.height / 5))
        assertNull(MainScreenCurrencyOcr.recognizeFromArgb(pixels, image.width, image.height))
    }

    @Test
    fun depotAllFrameNeverOverwritesHomeCurrency() {
        val image = load("k60_vd_1280x720_depot_all_pos_3_13.jpg")
        val pixels = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        assertTrue(DepotTicketOcr.isDepotAllFrame(pixels, image.width, image.height))
        assertNull(recognize(image))
    }

    @Test
    fun allTenTemplatesRemainDistinct() {
        val templates = MainScreenCurrencyOcr.templates
        assertEquals(10, templates.size)
        for (i in templates.indices) {
            val self = MainScreenCurrencyOcr.similarity(templates[i], templates[i])
            assertEquals(1.0, self, 0.000001)
            for (j in 0 until i) {
                assertTrue("模板 $i 与 $j 混淆",
                    MainScreenCurrencyOcr.similarity(templates[i], templates[j]) < self - 0.01)
            }
        }
    }

    private fun recognize(image: BufferedImage): MainScreenCurrencyResult? =
        MainScreenCurrencyOcr.recognizeFromArgb(
            image.getRGB(0, 0, image.width, image.height, null, 0, image.width),
            image.width, image.height,
        )

    private fun load(name: String): BufferedImage {
        val stream = javaClass.getResourceAsStream("/assets_ocr/$name")
            ?: File("src/test/resources/assets_ocr/$name").inputStream()
        return stream.use { requireNotNull(ImageIO.read(it)) }
    }
}
