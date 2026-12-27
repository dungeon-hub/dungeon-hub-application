package net.dungeonhub.application.misc

import java.awt.image.BufferedImage

object DifferenceHash : HashAlgorithm {
    private const val WIDTH = ImageHash.BIT_COUNT / 16 + 1
    private const val HEIGHT = ImageHash.BIT_COUNT / 16

    override fun hash(image: BufferedImage): ImageHash {
        val values = luminance(image, WIDTH, HEIGHT)

        val bits = MutableList(ImageHash.BIT_COUNT) { index ->
            val x = index % HEIGHT
            val y = index / HEIGHT

            values[y * WIDTH + x] > values[y * WIDTH + x + 1]
        }

        return ImageHash.of(bits)
    }
}
