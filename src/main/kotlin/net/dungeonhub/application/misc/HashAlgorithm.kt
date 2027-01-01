package net.dungeonhub.application.misc

import java.awt.image.BufferedImage

fun interface HashAlgorithm {
    fun hash(image: BufferedImage): ImageHash
}

internal fun luminance(image: BufferedImage, width: Int, height: Int): DoubleArray {
    val scaled = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)

    val graphics = scaled.createGraphics()
    graphics.drawImage(image, 0, 0, width, height, null)
    graphics.dispose()

    return DoubleArray(width * height) { index ->
        val rgb = scaled.getRGB(index % width, index / width)

        0.299 * ((rgb shr 16) and 0xFF) + 0.587 * ((rgb shr 8) and 0xFF) + 0.114 * (rgb and 0xFF)
    }
}
