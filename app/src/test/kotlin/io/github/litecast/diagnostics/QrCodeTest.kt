/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCodeTest {

    // ISO/IEC 18004 Table C.1 reference format strings for Error Correction Level M (masks 0..7)
    private val expectedFormatBitsM = intArrayOf(
        0x5412, 0x5125, 0x5E7C, 0x5B4B, 0x45F9, 0x40CE, 0x4F97, 0x4AA0,
    )

    @Test
    fun formatBitsMatchIsoStandardForAllMasks() {
        for (mask in 0..7) {
            assertEquals(expectedFormatBitsM[mask], QrCode.formatBitsForMaskM(mask))
        }
    }

    @Test
    fun encodesLanUrlsWithValidStructureAndDecodesBackExactly() {
        val token = LogShareServer.generateToken()
        assertTrue(token.matches(Regex("[0-9a-f]{32}")))
        val longestLanUrl = "http://192.168.100.200:65535/log/$token"
        assertEquals(65, longestLanUrl.toByteArray(Charsets.UTF_8).size)
        val samples = listOf(
            longestLanUrl to 37,                                     // 65 bytes -> V5 (37x37)
            "http://10.0.0.1:8/a" to 25,                             // 19 bytes -> V2 (25x25)
            "http://192.168.1.20:54321/log/a1b2c3d4" to 29,          // 38 bytes -> V3 (29x29)
            "http://192.168.100.200:65535/log/1234567890abcdef" to 33, // 50 bytes -> V4 (33x33)
            "http://192.168.1.2/log/" + "a".repeat(50) to 37,        // 73 bytes -> V5 (37x37)
            "http://192.168.1.2/log/" + "b".repeat(75) to 41,        // 98 bytes -> V6 (41x41)
            "hi" to 21,                                              // 2 bytes  -> V1 (21x21)
        )

        for ((url, expectedSize) in samples) {
            val matrix = QrCode.encode(url)
            assertEquals("Unexpected size for $url", expectedSize, matrix.size)
            assertFinderPatterns(matrix)
            assertTimingAndDarkModule(matrix)
            val mask = assertFormatCopiesAndExtractMask(matrix)
            val decoded = decodeByteModeMatrix(matrix, mask)
            assertEquals("Round-trip QR decode mismatch", url, decoded)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsEmptyPayload() {
        QrCode.encode("")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOverlongPayload() {
        QrCode.encode("a".repeat(120))
    }

    private fun assertFinderPatterns(m: QrCode.Matrix) {
        val origins = listOf(0 to 0, 0 to m.size - 7, m.size - 7 to 0)
        for ((top, left) in origins) {
            for (dr in 0 until 7) {
                for (dc in 0 until 7) {
                    val dist = maxOf(kotlin.math.abs(dr - 3), kotlin.math.abs(dc - 3))
                    assertEquals(dist != 2, m[top + dr, left + dc])
                }
            }
        }
    }

    private fun assertTimingAndDarkModule(m: QrCode.Matrix) {
        for (i in 8 until m.size - 8) {
            assertEquals(i % 2 == 0, m[6, i])
            assertEquals(i % 2 == 0, m[i, 6])
        }
        val version = (m.size - 17) / 4
        assertTrue(m[4 * version + 9, 8])
        if (version >= 2) {
            val align = m.size - 7
            for (dr in -2..2) {
                for (dc in -2..2) {
                    val dist = maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc))
                    assertEquals(dist != 1, m[align + dr, align + dc])
                }
            }
        }
    }

    private fun assertFormatCopiesAndExtractMask(m: QrCode.Matrix): Int {
        var copy1 = 0
        for (i in 0..5) if (m[i, 8]) copy1 = copy1 or (1 shl i)
        if (m[7, 8]) copy1 = copy1 or (1 shl 6)
        if (m[8, 8]) copy1 = copy1 or (1 shl 7)
        if (m[8, 7]) copy1 = copy1 or (1 shl 8)
        for (i in 9..14) if (m[8, 14 - i]) copy1 = copy1 or (1 shl i)

        var copy2 = 0
        for (i in 0..7) if (m[8, m.size - 1 - i]) copy2 = copy2 or (1 shl i)
        for (i in 8..14) if (m[m.size - 15 + i, 8]) copy2 = copy2 or (1 shl i)

        assertEquals("Format info copies must match", copy1, copy2)
        val mask = expectedFormatBitsM.indexOf(copy1)
        assertTrue("Format bits 0x${copy1.toString(16)} not valid Level M", mask in 0..7)
        return mask
    }

    // Independent ISO/IEC 18004 reader + RS syndrome verifier for V1..V6 Level M
    private fun decodeByteModeMatrix(m: QrCode.Matrix, mask: Int): String {
        val size = m.size
        val version = (size - 17) / 4
        val isFunc = BooleanArray(size * size)
        fun mark(r: Int, c: Int) {
            if (r in 0 until size && c in 0 until size) isFunc[r * size + c] = true
        }
        for (i in 0 until size) { mark(6, i); mark(i, 6) }
        for ((top, left) in listOf(0 to 0, 0 to size - 7, size - 7 to 0)) {
            for (dr in -1..7) for (dc in -1..7) mark(top + dr, left + dc)
        }
        if (version >= 2) {
            val align = size - 7
            for (dr in -2..2) for (dc in -2..2) mark(align + dr, align + dc)
        }
        for (i in 0..5) { mark(i, 8); mark(8, i) }
        mark(7, 8); mark(8, 7); mark(8, 8)
        for (i in 0..7) mark(8, size - 1 - i)
        for (i in 0..6) mark(size - 1 - i, 8)
        mark(4 * version + 9, 8)

        val rawBits = ArrayList<Int>()
        var upward = true
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (step in 0 until size) {
                val r = if (upward) size - 1 - step else step
                for (offset in 0..1) {
                    val c = right - offset
                    if (!isFunc[r * size + c]) {
                        val inv = when (mask) {
                            0 -> (r + c) % 2 == 0
                            1 -> r % 2 == 0
                            2 -> c % 3 == 0
                            3 -> (r + c) % 3 == 0
                            4 -> (r / 2 + c / 3) % 2 == 0
                            5 -> (r * c) % 2 + (r * c) % 3 == 0
                            6 -> ((r * c) % 2 + (r * c) % 3) % 2 == 0
                            7 -> ((r + c) % 2 + (r * c) % 3) % 2 == 0
                            else -> false
                        }
                        rawBits.add(if (m[r, c] xor inv) 1 else 0)
                    }
                }
            }
            upward = !upward
            right -= 2
        }

        val (numBlocks, dataPerBlock, ecPerBlock) = when (version) {
            1 -> Triple(1, 16, 10)
            2 -> Triple(1, 28, 16)
            3 -> Triple(1, 44, 26)
            4 -> Triple(2, 32, 18)
            5 -> Triple(2, 43, 24)
            6 -> Triple(4, 27, 16)
            else -> error("Unsupported version $version")
        }
        val totalCodewords = numBlocks * (dataPerBlock + ecPerBlock)
        val cw = IntArray(totalCodewords) { i ->
            var v = 0
            for (b in 0 until 8) v = (v shl 1) or rawBits[i * 8 + b]
            v
        }

        // De-interleave blocks and verify Reed-Solomon syndromes == 0 on every block!
        val gfExp = IntArray(512)
        val gfLog = IntArray(256)
        var x = 1
        for (i in 0 until 255) {
            gfExp[i] = x; gfLog[x] = i
            x = x shl 1; if (x >= 256) x = x xor 0x11D
        }
        for (i in 255 until 512) gfExp[i] = gfExp[i - 255]
        fun gfMul(a: Int, b: Int) = if (a == 0 || b == 0) 0 else gfExp[gfLog[a] + gfLog[b]]

        val dataStream = ByteArray(numBlocks * dataPerBlock)
        for (b in 0 until numBlocks) {
            val block = IntArray(dataPerBlock + ecPerBlock)
            for (i in 0 until dataPerBlock) {
                block[i] = cw[i * numBlocks + b]
                dataStream[b * dataPerBlock + i] = block[i].toByte()
            }
            val ecOffset = numBlocks * dataPerBlock
            for (i in 0 until ecPerBlock) {
                block[dataPerBlock + i] = cw[ecOffset + i * numBlocks + b]
            }
            for (k in 0 until ecPerBlock) {
                val root = gfExp[k]
                var syndrome = 0
                for (byte in block) syndrome = gfMul(syndrome, root) xor byte
                assertEquals("Non-zero RS syndrome in V$version block $b at root $k", 0, syndrome)
            }
        }

        // Parse Byte mode: 4-bit mode (0100) + 8-bit length + bytes
        fun bitAt(idx: Int): Int = ((dataStream[idx ushr 3].toInt() ushr (7 - (idx and 7))) and 1)
        fun readBits(start: Int, count: Int): Int {
            var v = 0
            for (i in 0 until count) v = (v shl 1) or bitAt(start + i)
            return v
        }
        assertEquals(0b0100, readBits(0, 4))
        val byteLen = readBits(4, 8)
        assertFalse(byteLen <= 0)
        val out = ByteArray(byteLen) { i -> readBits(12 + i * 8, 8).toByte() }
        return String(out, Charsets.UTF_8)
    }
}
