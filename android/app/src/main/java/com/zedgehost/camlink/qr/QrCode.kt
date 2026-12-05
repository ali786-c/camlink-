package com.zedgehost.camlink.qr

import kotlin.math.abs

/**
 * Minimal QR Code generator, pure Kotlin, no third-party library.
 * Byte mode, error-correction level M, versions 1-5 (enough for the
 * CamLink pairing string, ~45 bytes; version 4 holds 64 data codewords).
 * Based on the published QR specification (ISO/IEC 18004): finder/timing/
 * alignment patterns, Reed-Solomon ECC over GF(256), data masking with
 * penalty scoring, and BCH format information.
 */
class QrCode private constructor(
    val version: Int,
    private val modules: Array<BooleanArray>,
    private val isFunction: Array<BooleanArray>
) {
    val size: Int get() = version * 4 + 17

    fun getModule(x: Int, y: Int): Boolean {
        if (x !in 0 until size || y !in 0 until size) return false
        return modules[y][x]
    }

    companion object {
        // version -> (total codewords, ecc codewords per block, number of blocks) for level M
        private val VERSION_TABLE = mapOf(
            1 to Triple(26, 10, 1),
            2 to Triple(44, 16, 1),
            3 to Triple(70, 26, 1),
            4 to Triple(100, 18, 2),
            5 to Triple(134, 24, 2)
        )
        private val ALIGNMENT_POSITIONS = mapOf(
            2 to intArrayOf(6, 18),
            3 to intArrayOf(6, 22),
            4 to intArrayOf(6, 26),
            5 to intArrayOf(6, 30)
        )

        fun encodeText(text: String): QrCode {
            val data = text.toByteArray(Charsets.UTF_8)
            val version = (1..5).firstOrNull { v ->
                val (_, _, blocks) = VERSION_TABLE.getValue(v)
                val (total, eccPerBlock, _) = VERSION_TABLE.getValue(v)
                val dataLen = total - eccPerBlock * blocks
                dataBitsCapacity(dataLen) >= 4 + 8 + data.size * 8
            } ?: throw IllegalArgumentException("Text too long for QR version 5 (max ~86 bytes)")
            return encode(data, version)
        }

        private fun dataBitsCapacity(dataCodewords: Int) = dataCodewords * 8

        private fun encode(data: ByteArray, version: Int): QrCode {
            val (total, eccPerBlock, numBlocks) = VERSION_TABLE.getValue(version)
            val dataLen = total - eccPerBlock * numBlocks
            val size = version * 4 + 17

            // --- Data codewords: mode 0100, 8-bit length, bytes, terminator, pad ---
            val bits = BitBuffer()
            bits.appendBits(0b0100, 4)
            bits.appendBits(data.size, 8)
            for (b in data) bits.appendBits(b.toInt() and 0xFF, 8)
            val capacity = dataLen * 8
            bits.appendBits(0, minOf(4, capacity - bits.size))
            bits.appendBits(0, (8 - bits.size % 8) % 8)
            val padBytes = byteArrayOf(0xEC.toByte(), 0x11)
            var padIndex = 0
            while (bits.size < capacity) {
                bits.appendBits(padBytes[padIndex].toInt() and 0xFF, 8)
                padIndex = padIndex xor 1
            }
            val dataCodewords = bits.toByteArray()

            // --- Split into blocks, Reed-Solomon ECC per block, interleave ---
            val shortBlockLen = dataLen / numBlocks
            val numShortBlocks = numBlocks - dataLen % numBlocks
            val blocks = ArrayList<ByteArray>()
            val eccBlocks = ArrayList<ByteArray>()
            var offset = 0
            for (i in 0 until numBlocks) {
                val len = shortBlockLen + if (i < numShortBlocks) 0 else 1
                val block = dataCodewords.copyOfRange(offset, offset + len)
                offset += len
                blocks.add(block)
                eccBlocks.add(reedSolomonComputeDivisor(eccPerBlock).let { divisor ->
                    reedSolomonComputeRemainder(block, divisor)
                })
            }
            val result = ArrayList<Byte>()
            for (i in 0 until shortBlockLen + 1) {
                for (j in blocks.indices) {
                    if (i < blocks[j].size) result.add(blocks[j][i])
                }
            }
            for (i in 0 until eccPerBlock) {
                for (j in eccBlocks.indices) result.add(eccBlocks[j][i])
            }
            val finalBits = BitBuffer()
            for (b in result) finalBits.appendBits(b.toInt() and 0xFF, 8)
            // Remainder bits for versions 1-5: 0, 7, 7, 7, 7
            val remainderBits = intArrayOf(0, 7, 7, 7, 7)[version - 1]
            finalBits.appendBits(0, remainderBits)

            // --- Matrix: function patterns, then data, then masking + format ---
            val modules = Array(size) { BooleanArray(size) }
            val isFunction = Array(size) { BooleanArray(size) }
            val qr = QrCode(version, modules, isFunction)
            qr.drawFunctionPatterns()
            val dataBits = finalBits.toBitList()
            var bitIndex = 0
            var y = size - 1
            var upward = true
            var x = size - 1
            while (x > 0) {
                if (x == 6) x--
                for (i in 0 until size) {
                    val yy = if (upward) size - 1 - i else i
                    for (xx in intArrayOf(x, x - 1)) {
                        if (!isFunction[yy][xx] && bitIndex < dataBits.size) {
                            modules[yy][xx] = dataBits[bitIndex]
                            bitIndex++
                        }
                    }
                }
                x -= 2
                upward = !upward
            }
            var bestMask = 0
            var bestPenalty = Int.MAX_VALUE
            for (mask in 0..7) {
                qr.applyMask(mask)
                val penalty = qr.penaltyScore()
                if (penalty < bestPenalty) {
                    bestMask = mask
                    bestPenalty = penalty
                }
                qr.applyMask(mask) // undo (masking is its own inverse)
            }
            qr.applyMask(bestMask)
            qr.drawFormatBits(bestMask)
            return qr
        }

        // --- Galois field tables (generator 0x11D) ---
        private val EXP = IntArray(512).also { exp ->
            var x = 1
            for (i in 0 until 255) {
                exp[i] = x
                x = x shl 1
                if (x and 0x100 != 0) x = x xor 0x11D
            }
            for (i in 255 until 512) exp[i] = exp[i - 255]
        }
        private val LOG = IntArray(256).also { log ->
            for (i in 0 until 255) log[EXP[i]] = i
        }

        private fun gfMultiply(a: Int, b: Int): Int =
            if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]

        // Polynomial of degree `degree` whose roots are 0x01, 0x02, 0x04, ...,
        // returned as `degree` coefficients (leading 1 omitted). The loop is
        // in-place and reads result[j+1] before it is updated in this pass.
        private fun reedSolomonComputeDivisor(degree: Int): IntArray {
            val result = IntArray(degree)
            result[degree - 1] = 1
            var root = 1
            repeat(degree) {
                for (j in 0 until degree) {
                    result[j] = gfMultiply(result[j], root)
                    if (j + 1 < degree) result[j] = result[j] xor result[j + 1]
                }
                root = gfMultiply(root, 2)
            }
            return result
        }

        private fun reedSolomonComputeRemainder(data: ByteArray, divisor: IntArray): ByteArray {
            val result = ByteArray(divisor.size)
            for (b in data) {
                val factor = (b.toInt() and 0xFF) xor (result[0].toInt() and 0xFF)
                result.copyInto(result, 0, 1)
                result[result.size - 1] = 0
                for (i in result.indices) {
                    result[i] = (result[i].toInt() xor gfMultiply(divisor[i], factor)).toByte()
                }
            }
            return result
        }
    }

    private fun setFunctionModule(x: Int, y: Int, value: Boolean) {
        modules[y][x] = value
        isFunction[y][x] = true
    }

    private fun drawFunctionPatterns() {
        val s = size
        // Timing patterns
        for (i in 0 until s) {
            setFunctionModule(6, i, i % 2 == 0)
            setFunctionModule(i, 6, i % 2 == 0)
        }
        // Finder patterns (3 corners) + separators
        drawFinderPattern(3, 3)
        drawFinderPattern(s - 4, 3)
        drawFinderPattern(3, s - 4)
        // Alignment patterns
        ALIGNMENT_POSITIONS[version]?.let { positions ->
            val count = positions.size
            for (i in 0 until count) for (j in 0 until count) {
                val skip = (i == 0 && j == 0) || (i == 0 && j == count - 1) || (i == count - 1 && j == 0)
                if (!skip) drawAlignmentPattern(positions[i], positions[j])
            }
        }
        // Reserve format-info areas + dark module
        for (i in 0..8) {
            if (i != 6) {
                setFunctionModule(8, i, false)
                setFunctionModule(i, 8, false)
            }
        }
        for (i in 0..7) {
            setFunctionModule(s - 1 - i, 8, false)
            setFunctionModule(8, s - 1 - i, false)
        }
        setFunctionModule(8, s - 8, true)
    }

    private fun drawFinderPattern(cx: Int, cy: Int) {
        for (dy in -4..4) for (dx in -4..4) {
            val dist = maxOf(abs(dx), abs(dy))
            val xx = cx + dx
            val yy = cy + dy
            if (xx in 0 until size && yy in 0 until size) {
                setFunctionModule(xx, yy, dist != 2 && dist != 4)
            }
        }
    }

    private fun drawAlignmentPattern(cx: Int, cy: Int) {
        for (dy in -2..2) for (dx in -2..2) {
            setFunctionModule(cx + dx, cy + dy, maxOf(abs(dx), abs(dy)) != 1)
        }
    }

    private fun applyMask(mask: Int) {
        for (y in 0 until size) for (x in 0 until size) {
            if (isFunction[y][x]) continue
            val invert = when (mask) {
                0 -> (x + y) % 2 == 0
                1 -> y % 2 == 0
                2 -> x % 3 == 0
                3 -> (x + y) % 3 == 0
                4 -> (x / 3 + y / 2) % 2 == 0
                5 -> (x * y) % 2 + (x * y) % 3 == 0
                6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
            }
            if (invert) modules[y][x] = !modules[y][x]
        }
    }

    private fun penaltyScore(): Int {
        var result = 0
        // Rule 1: runs of 5+ same-colour modules in rows and columns
        for (y in 0 until size) {
            var runColor = modules[y][0]
            var runLength = 1
            for (x in 1 until size) {
                if (modules[y][x] == runColor) runLength++ else {
                    if (runLength >= 5) result += 3 + (runLength - 5)
                    runColor = modules[y][x]; runLength = 1
                }
            }
            if (runLength >= 5) result += 3 + (runLength - 5)
        }
        for (x in 0 until size) {
            var runColor = modules[0][x]
            var runLength = 1
            for (y in 1 until size) {
                if (modules[y][x] == runColor) runLength++ else {
                    if (runLength >= 5) result += 3 + (runLength - 5)
                    runColor = modules[y][x]; runLength = 1
                }
            }
            if (runLength >= 5) result += 3 + (runLength - 5)
        }
        // Rule 2: 2x2 blocks of the same colour
        for (y in 0 until size - 1) for (x in 0 until size - 1) {
            if (modules[y][x] == modules[y][x + 1] && modules[y][x] == modules[y + 1][x] &&
                modules[y][x] == modules[y + 1][x + 1]
            ) result += 3
        }
        // Rule 3: finder-like patterns 1011101 with 4 light modules before/after
        for (y in 0 until size) for (x in 0 until size - 6) {
            val row = (0..6).map { modules[y][x + it] }
            if (row == listOf(true, false, true, true, true, false, true)) {
                val before = x >= 4 && (x - 4 until x).all { !modules[y][it] }
                val after = x + 11 <= size && (x + 7 until x + 11).all { !modules[y][it] }
                if (before || after) result += 40
            }
        }
        for (x in 0 until size) for (y in 0 until size - 6) {
            val col = (0..6).map { modules[y + it][x] }
            if (col == listOf(true, false, true, true, true, false, true)) {
                val before = y >= 4 && (y - 4 until y).all { !modules[it][x] }
                val after = y + 11 <= size && (y + 7 until y + 11).all { !modules[it][x] }
                if (before || after) result += 40
            }
        }
        // Rule 4: dark-module proportion
        val dark = modules.sumOf { row -> row.count { it } }
        val total = size * size
        val percent = dark * 100 / total
        val prevMultiple = percent / 5 * 5
        val nextMultiple = prevMultiple + 5
        result += minOf(abs(prevMultiple - 50), abs(nextMultiple - 50)) / 5 * 10
        return result
    }

    private fun drawFormatBits(mask: Int) {
        // Level M = 00. Format data = ecc bits (2) + mask (3), BCH(15,5), XOR mask 0x5412.
        var data = 0 shl 3 or mask // ecc level M = 0b00
        var rem = data
        for (i in 0 until 10) rem = (rem shl 1) xor ((rem shr 9) * 0x537)
        val bits = (data shl 10 or rem) xor 0x5412
        for (i in 0..5) setFunctionModule(8, i, getBit(bits, i))
        setFunctionModule(8, 7, getBit(bits, 6))
        setFunctionModule(8, 8, getBit(bits, 7))
        setFunctionModule(7, 8, getBit(bits, 8))
        for (i in 9..14) setFunctionModule(14 - i, 8, getBit(bits, i))
        for (i in 0..7) setFunctionModule(size - 1 - i, 8, getBit(bits, i))
        for (i in 8..14) setFunctionModule(8, size - 15 + i, getBit(bits, i))
        setFunctionModule(size - 8, 8, true) // dark module, always black
    }

    private fun getBit(value: Int, index: Int) = (value ushr index) and 1 != 0

    private class BitBuffer {
        private val bytes = ArrayList<Byte>()
        var size = 0
            private set

        fun appendBits(value: Int, length: Int) {
            require(length in 0..31 && value ushr length == 0)
            for (i in length - 1 downTo 0) {
                val bit = (value ushr i) and 1
                if (size % 8 == 0) bytes.add(0)
                if (bit == 1) bytes[bytes.size - 1] = (bytes.last().toInt() or (1 shl (7 - size % 8))).toByte()
                size++
            }
        }

        fun toByteArray(): ByteArray = bytes.toByteArray()
        fun toBitList(): List<Boolean> =
            (0 until size).map { i -> (bytes[i / 8].toInt() ushr (7 - i % 8)) and 1 == 1 }
    }
}
