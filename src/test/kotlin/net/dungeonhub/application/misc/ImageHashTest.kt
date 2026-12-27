package net.dungeonhub.application.misc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ImageHashTest {
    @Test
    fun `hamming distance counts differing bits`() {
        val zero = ImageHash.of(List(ImageHash.BIT_COUNT) { false })
        val firstBit = ImageHash.of(List(ImageHash.BIT_COUNT) { it == 0 })
        val all = ImageHash.of(List(ImageHash.BIT_COUNT) { true })

        assertEquals(0, zero.hammingDistance(zero))
        assertEquals(1, zero.hammingDistance(firstBit))
        assertEquals(ImageHash.BIT_COUNT, zero.hammingDistance(all))
    }

    @Test
    fun `similarity scales inversely with distance`() {
        val zero = ImageHash.of(List(ImageHash.BIT_COUNT) { false })
        val half = ImageHash.of(List(ImageHash.BIT_COUNT) { it < ImageHash.BIT_COUNT / 2 })

        assertEquals(1.0, zero.similarity(zero))
        assertEquals(0.5, zero.similarity(half))
        assertEquals(0.0, zero.similarity(ImageHash.of(List(ImageHash.BIT_COUNT) { true })))
    }

    @Test
    fun `toString renders as 64 hex characters`() {
        val hash = ImageHash.of(List(ImageHash.BIT_COUNT) { it % 2 == 0 })

        assertEquals("5555555555555555".repeat(4), hash.toString())
    }

    @Test
    fun `fromHex round-trips with toString`() {
        val hash = ImageHash.of(List(ImageHash.BIT_COUNT) { it % 3 == 0 })

        assertEquals(hash, ImageHash.fromHex(hash.toString()))
    }

    @Test
    fun `fromHex rejects wrong hex lengths`() {
        assertFailsWith<IllegalArgumentException> { ImageHash.fromHex("abc") }
        assertFailsWith<IllegalArgumentException> { ImageHash.fromHex("0".repeat(65)) }
    }

    @Test
    fun `of rejects wrong bit counts`() {
        assertFailsWith<IllegalArgumentException> { ImageHash.of(List(ImageHash.BIT_COUNT - 1) { false }) }
        assertFailsWith<IllegalArgumentException> { ImageHash.of(List(ImageHash.BIT_COUNT + 1) { false }) }
    }
}
