package com.aliothmoon.maameow.extension.assets

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 只回放真实 K60 黄金样本与其缩放；解码适配不替代 Android 真机验收。 */
class DepotTicketOcrTest {
    private val positive = "k60_vd_1280x720_depot_all_pos_3_13.jpg"
    private val expected = DepotTicketResult(singleTicket = 13, tenTicket = 3)

    @Test
    fun realDepotAndScaledFrameRecognizeBothTickets() {
        val image = load(positive)
        assertEquals(expected, recognize(image))
        val scaled = BufferedImage(1920, 1080, BufferedImage.TYPE_INT_RGB)
        val graphics = scaled.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.drawImage(image, 0, 0, 1920, 1080, null)
        } finally { graphics.dispose() }
        assertEquals(expected, recognize(scaled))
    }

    @Test
    fun nonDepotGoldenFramesNeverClearInventory() {
        listOf("k60_home_pos_209510_1525.jpg", "k60_vd_1280x720_pos_209510_1525.jpg",
            "k60_non_home_neg.jpg").forEach { assertNull(it, recognize(load(it))) }
    }

    @Test
    fun jpegEntryUsesTheSameRealPixels() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/assets_ocr/$positive")).use { it.readBytes() }
        val image = bytes.inputStream().use { ImageIO.read(it) }
        // JVM 仅适配 Android 解码边界，识别过程仍使用完整真实截图。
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
            assertEquals(expected, DepotTicketOcr.recognize(bytes))
        } finally { unmockkStatic(BitmapFactory::class) }
    }

    private fun recognize(image: BufferedImage) = DepotTicketOcr.recognizeFromArgb(
        image.getRGB(0, 0, image.width, image.height, null, 0, image.width), image.width, image.height)

    private fun load(name: String): BufferedImage =
        requireNotNull(javaClass.getResourceAsStream("/assets_ocr/$name")).use { ImageIO.read(it) }
}
