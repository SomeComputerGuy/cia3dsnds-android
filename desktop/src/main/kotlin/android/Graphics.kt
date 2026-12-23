package android.graphics

import java.awt.image.BufferedImage
import java.nio.ByteBuffer

class Bitmap private constructor(internal val image: BufferedImage) {
    enum class Config { ARGB_8888 }

    val width: Int get() = image.width
    val height: Int get() = image.height

    fun setPixels(
        pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int,
    ) = image.setRGB(x, y, width, height, pixels, offset, stride)

    fun copyPixelsFromBuffer(buffer: ByteBuffer) {
        val pixels = IntArray(width * height) {
            val red = buffer.get().toInt() and 0xFF
            val green = buffer.get().toInt() and 0xFF
            val blue = buffer.get().toInt() and 0xFF
            val alpha = buffer.get().toInt() and 0xFF
            (alpha shl 24) or (red shl 16) or (green shl 8) or blue
        }
        setPixels(pixels, 0, width, 0, 0, width, height)
    }

    companion object {
        fun createBitmap(width: Int, height: Int, config: Config): Bitmap =
            Bitmap(BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB))
    }
}
