package net.dungeonhub.application.misc

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertNotEquals

class PerceptualHashTest {
    @Test
    fun `identical images produce identical hashes`() {
        val first = gradientImage()
        val second = gradientImage()

        assertEquals(PerceptualHash.hash(first), PerceptualHash.hash(second))
        assertEquals(1.0, PerceptualHash.similarity(PerceptualHash.hash(first), PerceptualHash.hash(second)))
    }

    @Test
    fun `slightly modified images produce highly similar hashes`() {
        val image = gradientImage()
        val modified = gradientImage()

        modified.setRGB(0, 0, 0xFF0000.toInt())

        val similarity = PerceptualHash.similarity(PerceptualHash.hash(image), PerceptualHash.hash(modified))

        assertTrue(similarity >= 0.9, "Expected similarity >= 0.9 but was $similarity")
    }

    @Test
    fun `different images produce different hashes`() {
        val gradient = PerceptualHash.hash(gradientImage())

        val inverted = gradientImage(inverted = true)

        val distance = PerceptualHash.hammingDistance(gradient, PerceptualHash.hash(inverted))

        assertTrue(distance > 0, "Expected different hashes but distance was $distance")
        assertTrue(PerceptualHash.similarity(gradient, PerceptualHash.hash(inverted)) < 1.0)
    }

    @Test
    fun `hamming distance counts differing bits`() {
        assertEquals(0, PerceptualHash.hammingDistance(0L, 0L))
        assertEquals(64, PerceptualHash.hammingDistance(0L, -1L))
        assertEquals(1, PerceptualHash.hammingDistance(0L, 1L))
        assertEquals(4, PerceptualHash.hammingDistance(0b1010L, 0b0101L))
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
