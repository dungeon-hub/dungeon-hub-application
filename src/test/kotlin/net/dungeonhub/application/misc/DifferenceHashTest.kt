package net.dungeonhub.application.misc

import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DifferenceHashTest {
    @Test
    fun `identical images produce identical hashes`() {
        val first = DifferenceHash.hash(gradientImage())
        val second = DifferenceHash.hash(gradientImage())

        assertEquals(first, second)
        assertEquals(1.0, first.similarity(second))
    }

    @Test
    fun `slightly modified images produce highly similar hashes`() {
        val original = gradientImage()
        val modified = gradientImage()
        modified.setRGB(0, 0, (8 shl 16) or (8 shl 8) or 8)

        val similarity = DifferenceHash.hash(original).similarity(DifferenceHash.hash(modified))

        assertTrue(similarity >= 0.9, "Expected similarity >= 0.9 but was $similarity")
    }

    @Test
    fun `mirrored gradients produce maximally different hashes`() {
        val original = DifferenceHash.hash(gradientImage())
        val mirrored = DifferenceHash.hash(gradientImage(inverted = true))

        assertEquals(ImageHash.BIT_COUNT, original.hammingDistance(mirrored))
        assertEquals(0.0, original.similarity(mirrored))
    }

    private fun gradientImage(inverted: Boolean = false): BufferedImage {
        val image = BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)

        for (x in 0 until 64) {
            for (y in 0 until 64) {
                val value = if (inverted) (64 - 1 - x) * 4 else x * 4
                image.setRGB(x, y, (value shl 16) or (value shl 8))
            }
        }

        return image
    }
}
