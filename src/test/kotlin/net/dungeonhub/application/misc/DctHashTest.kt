package net.dungeonhub.application.misc

import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DctHashTest {
    @Test
    fun `identical images produce identical hashes`() {
        val first = DctHash.hash(gradientImage())
        val second = DctHash.hash(gradientImage())

        assertEquals(first, second)
        assertEquals(1.0, first.similarity(second))
    }

    @Test
    fun `resized copies produce identical hashes`() {
        val original = DctHash.hash(gradientImage(size = 64))
        val resized = DctHash.hash(gradientImage(size = 128))

        assertEquals(original, resized)
    }

    @Test
    fun `slightly modified images produce highly similar hashes`() {
        val original = gradientImage()
        val modified = gradientImage()
        modified.setRGB(0, 0, (8 shl 16) or (8 shl 8) or 8)

        val similarity = DctHash.hash(original).similarity(DctHash.hash(modified))

        assertTrue(similarity >= 0.9, "Expected similarity >= 0.9 but was $similarity")
    }

    @Test
    fun `different images produce different hashes`() {
        val gradient = DctHash.hash(gradientImage())
        val inverted = DctHash.hash(gradientImage(inverted = true))

        assertNotEquals(gradient, inverted)
        assertTrue(gradient.hammingDistance(inverted) > 32, "Expected a large distance but was ${gradient.hammingDistance(inverted)}")
    }

    private fun gradientImage(size: Int = 64, inverted: Boolean = false): BufferedImage {
        val image = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)

        for (x in 0 until size) {
            for (y in 0 until size) {
                val value = (if (inverted) (size - 1 - x) else x) * 256 / size
                image.setRGB(x, y, (value shl 16) or (value shl 8))
            }
        }

        return image
    }
}
