package net.dungeonhub.application.misc

import java.awt.image.BufferedImage
import kotlin.math.PI
import kotlin.math.cos

object DctHash : HashAlgorithm {
    private const val SIZE = 32
    private const val LOW_FREQUENCY_SIZE = 16

    private val cosineTable = Array(SIZE) { frequency ->
        DoubleArray(SIZE) { sample -> cos((2 * sample + 1) * frequency * PI / (2 * SIZE)) }
    }

    override fun hash(image: BufferedImage): ImageHash {
        val transformed = dct2d(luminance(image, SIZE, SIZE))

        val lowFrequencies = DoubleArray(LOW_FREQUENCY_SIZE * LOW_FREQUENCY_SIZE) { index ->
            transformed[(index / LOW_FREQUENCY_SIZE) * SIZE + (index % LOW_FREQUENCY_SIZE)]
        }

        val acCoefficients = lowFrequencies.copyOfRange(1, lowFrequencies.size).sorted()
        val median = acCoefficients[acCoefficients.size / 2]

        return ImageHash.of(lowFrequencies.map { it > median })
    }

    private fun dct2d(values: DoubleArray): DoubleArray {
        val rows = DoubleArray(values.size)

        for (row in 0 until SIZE) {
            val transformed = dct1d(DoubleArray(SIZE) { column -> values[row * SIZE + column] })

            for (column in 0 until SIZE) {
                rows[row * SIZE + column] = transformed[column]
            }
        }

        val columns = DoubleArray(values.size)

        for (column in 0 until SIZE) {
            val transformed = dct1d(DoubleArray(SIZE) { row -> rows[row * SIZE + column] })

            for (row in 0 until SIZE) {
                columns[row * SIZE + column] = transformed[row]
            }
        }

        return columns
    }

    private fun dct1d(values: DoubleArray): DoubleArray {
        return DoubleArray(SIZE) { frequency ->
            var sum = 0.0

            for (sample in 0 until SIZE) {
                sum += values[sample] * cosineTable[frequency][sample]
            }

            sum
        }
    }
}
