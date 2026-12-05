package net.dungeonhub.application.misc

class ImageHash private constructor(val words: LongArray) {
    fun hammingDistance(other: ImageHash): Int {
        require(words.size == other.words.size) { "Hashes have different sizes: ${words.size} vs ${other.words.size}" }

        return words.mapIndexed { index, word -> (word xor other.words[index]).countOneBits() }.sum()
    }

    fun similarity(other: ImageHash): Double {
        return 1.0 - hammingDistance(other).toDouble() / BIT_COUNT
    }

    override fun equals(other: Any?): Boolean {
        return other is ImageHash && words.contentEquals(other.words)
    }

    override fun hashCode(): Int {
        return words.contentHashCode()
    }

    override fun toString(): String {
        return words.joinToString("") { "%016x".format(it) }
    }

    companion object {
        const val WORD_COUNT = 4
        const val BIT_COUNT = WORD_COUNT * Long.SIZE_BITS

        fun fromHex(hex: String): ImageHash {
            require(hex.length == WORD_COUNT * 16) { "Expected ${WORD_COUNT * 16} hex characters but got ${hex.length}" }

            val words = LongArray(WORD_COUNT)

            for (index in 0 until WORD_COUNT) {
                words[index] = hex.substring(index * 16, (index + 1) * 16).toULong(16).toLong()
            }

            return ImageHash(words)
        }

        fun of(bits: List<Boolean>): ImageHash {
            require(bits.size == BIT_COUNT) { "Expected $BIT_COUNT bits but got ${bits.size}" }

            val words = LongArray(WORD_COUNT)

            bits.forEachIndexed { index, bit ->
                if (bit) {
                    words[index / Long.SIZE_BITS] = words[index / Long.SIZE_BITS] or (1L shl (index % Long.SIZE_BITS))
                }
            }

            return ImageHash(words)
        }
    }
}
