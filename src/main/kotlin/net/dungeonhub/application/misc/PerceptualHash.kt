package net.dungeonhub.application.misc

import java.awt.image.BufferedImage

object PerceptualHash {
    const val HASH_SIZE = 8
    const val BIT_COUNT = HASH_SIZE * HASH_SIZE

    fun hash(image: BufferedImage): Long {
        val scaled = BufferedImage(HASH_SIZE + 1, HASH_SIZE, BufferedImage.TYPE_INT_RGB)

        val graphics = scaled.createGraphics()
        graphics.drawImage(image, 0, 0, HASH_SIZE + 1, HASH_SIZE, null)
        graphics.dispose()

        var hash = 0L

        for (y in 0 until HASH_SIZE) {
            for (x in 0 until HASH_SIZE) {
                hash = hash shl 1

                if (brightness(scaled.getRGB(x, y)) > brightness(scaled.getRGB(x + 1, y))) {
                    hash = hash or 1L
                }
            }
        }

        return hash
    }

    fun hammingDistance(first: Long, second: Long): Int {
        return java.lang.Long.bitCount(first xor second)
    }

    fun similarity(first: Long, second: Long): Double {
        return 1.0 - hammingDistance(first, second).toDouble() / BIT_COUNT
    }

    private fun brightness(rgb: Int): Double {
        val red = (rgb shr 16) and 0xFF
        val green = (rgb shr 8) and 0xFF
        val blue = rgb and 0xFF

        return 0.299 * red + 0.587 * green + 0.114 * blue
    }
}
