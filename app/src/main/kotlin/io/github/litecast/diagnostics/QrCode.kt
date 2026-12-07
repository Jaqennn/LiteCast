/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.diagnostics

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Lightweight ISO/IEC 18004 QR Code encoder (Byte mode, Error Correction Level M, Versions 1–6).
 * Supports up to 106 UTF-8 bytes — plenty for local LAN URLs (~45 bytes) with zero external
 * dependencies and full Android 5.0+ (API 21) compatibility.
 */
internal object QrCode {

    data class Matrix(val size: Int, val modules: BooleanArray) {
        operator fun get(row: Int, col: Int): Boolean = modules[row * size + col]

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Matrix) return false
            return size == other.size && modules.contentEquals(other.modules)
        }

        override fun hashCode(): Int = 31 * size + modules.contentHashCode()
    }

    private data class VersionSpec(
        val version: Int,
        val size: Int,
        val totalCodewords: Int,
        val numBlocks: Int,
        val dataPerBlock: Int,
        val ecPerBlock: Int,
        val alignmentCenter: Int, // 0 for Version 1 (no alignment pattern)
    ) {
        val totalDataCodewords: Int get() = numBlocks * dataPerBlock
        // Byte mode header for V1–V6: 4-bit mode (0100) + 8-bit length = 12 bits.
        val maxBytes: Int get() = (totalDataCodewords * 8 - 12) / 8
    }

    // ISO/IEC 18004 Table 7 & Table 9 (Error Correction Level M, Versions 1–6)
    private val VERSIONS = arrayOf(
        VersionSpec(version = 1, size = 21, totalCodewords = 26, numBlocks = 1, dataPerBlock = 16, ecPerBlock = 10, alignmentCenter = 0),
        VersionSpec(version = 2, size = 25, totalCodewords = 44, numBlocks = 1, dataPerBlock = 28, ecPerBlock = 16, alignmentCenter = 18),
        VersionSpec(version = 3, size = 29, totalCodewords = 70, numBlocks = 1, dataPerBlock = 44, ecPerBlock = 26, alignmentCenter = 22),
        VersionSpec(version = 4, size = 33, totalCodewords = 100, numBlocks = 2, dataPerBlock = 32, ecPerBlock = 18, alignmentCenter = 26),
        VersionSpec(version = 5, size = 37, totalCodewords = 134, numBlocks = 2, dataPerBlock = 43, ecPerBlock = 24, alignmentCenter = 30),
        VersionSpec(version = 6, size = 41, totalCodewords = 172, numBlocks = 4, dataPerBlock = 27, ecPerBlock = 16, alignmentCenter = 34),
    )

    // GF(256) with primitive polynomial x^8 + x^4 + x^3 + x^2 + 1 (0x11D)
    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if (x >= 256) x = x xor 0x11D
        }
        for (i in 255 until 512) GF_EXP[i] = GF_EXP[i - 255]
    }

    fun encode(text: String): Matrix {
        val payload = text.toByteArray(Charsets.UTF_8)
        require(payload.isNotEmpty()) { "QR payload must not be empty" }
        val spec = VERSIONS.firstOrNull { payload.size <= it.maxBytes }
            ?: throw IllegalArgumentException("QR payload too long (${payload.size} bytes, max ${VERSIONS.last().maxBytes})")

        val dataCodewords = encodeByteModeData(payload, spec.totalDataCodewords)
        val finalCodewords = interleaveWithEc(dataCodewords, spec)

        val size = spec.size
        val base = BooleanArray(size * size)
        val isFunction = BooleanArray(size * size)
        drawFunctionPatterns(base, isFunction, spec)
        placeCodewords(base, isFunction, size, finalCodewords)

        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        var bestModules = BooleanArray(size * size)
        val candidate = BooleanArray(size * size)

        for (mask in 0 until 8) {
            applyMask(base, isFunction, size, mask, candidate)
            drawFormatBits(candidate, size, mask)
            val penalty = computePenalty(candidate, size)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestMask = mask
                candidate.copyInto(bestModules)
            }
        }
        // bestMask already applied and format bits written into bestModules
        check(bestMask in 0..7)
        return Matrix(size, bestModules)
    }

    /** Renders a crisp black-on-white ARGB bitmap with quiet zone (default 4 modules). */
    fun toBitmap(matrix: Matrix, targetPx: Int, quietZoneModules: Int = 4): Bitmap {
        val totalModules = matrix.size + quietZoneModules * 2
        val scale = (targetPx / totalModules).coerceAtLeast(1)
        val bmpSize = totalModules * scale
        val pixels = IntArray(bmpSize * bmpSize) { Color.WHITE }
        for (r in 0 until matrix.size) {
            for (c in 0 until matrix.size) {
                if (!matrix[r, c]) continue
                val startY = (r + quietZoneModules) * scale
                val startX = (c + quietZoneModules) * scale
                for (dy in 0 until scale) {
                    val rowOffset = (startY + dy) * bmpSize + startX
                    for (dx in 0 until scale) {
                        pixels[rowOffset + dx] = Color.BLACK
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, bmpSize, bmpSize, Bitmap.Config.ARGB_8888)
    }

    private fun encodeByteModeData(payload: ByteArray, totalDataCodewords: Int): ByteArray {
        val totalBits = totalDataCodewords * 8
        val bits = BooleanArray(totalBits)
        var pos = 0

        fun appendBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                bits[pos++] = ((value ushr i) and 1) != 0
            }
        }

        appendBits(0b0100, 4) // Byte mode indicator
        appendBits(payload.size, 8) // Character count (V1–V9)
        for (b in payload) appendBits(b.toInt() and 0xFF, 8)

        // Terminator (up to 4 zero bits) and byte alignment
        val terminator = minOf(4, totalBits - pos)
        pos += terminator
        while (pos % 8 != 0) pos++

        val out = ByteArray(totalDataCodewords)
        val usedBytes = pos / 8
        for (i in 0 until usedBytes) {
            var v = 0
            for (b in 0 until 8) {
                v = (v shl 1) or if (bits[i * 8 + b]) 1 else 0
            }
            out[i] = v.toByte()
        }
        var padByte = 0xEC
        for (i in usedBytes until totalDataCodewords) {
            out[i] = padByte.toByte()
            padByte = if (padByte == 0xEC) 0x11 else 0xEC
        }
        return out
    }

    private fun interleaveWithEc(data: ByteArray, spec: VersionSpec): ByteArray {
        val gen = rsGenerator(spec.ecPerBlock)
        val dataBlocks = Array(spec.numBlocks) { b ->
            data.copyOfRange(b * spec.dataPerBlock, (b + 1) * spec.dataPerBlock)
        }
        val ecBlocks = Array(spec.numBlocks) { b ->
            rsRemainder(dataBlocks[b], gen)
        }

        val result = ByteArray(spec.totalCodewords)
        var idx = 0
        for (i in 0 until spec.dataPerBlock) {
            for (b in 0 until spec.numBlocks) {
                result[idx++] = dataBlocks[b][i]
            }
        }
        for (i in 0 until spec.ecPerBlock) {
            for (b in 0 until spec.numBlocks) {
                result[idx++] = ecBlocks[b][i]
            }
        }
        return result
    }

    private fun gfMul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return GF_EXP[GF_LOG[a] + GF_LOG[b]]
    }

    // Returns monic generator coefficients excluding leading 1, highest-to-lowest degree.
    private fun rsGenerator(degree: Int): IntArray {
        val poly = IntArray(degree)
        poly[degree - 1] = 1
        var root = 1
        for (i in 0 until degree) {
            for (j in 0 until degree) {
                poly[j] = gfMul(poly[j], root)
                if (j + 1 < degree) poly[j] = poly[j] xor poly[j + 1]
            }
            root = gfMul(root, 2)
        }
        return poly
    }

    private fun rsRemainder(data: ByteArray, gen: IntArray): ByteArray {
        val rem = IntArray(gen.size)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, rem.size - 1)
            rem[rem.size - 1] = 0
            if (factor != 0) {
                for (i in gen.indices) {
                    rem[i] = rem[i] xor gfMul(gen[i], factor)
                }
            }
        }
        return ByteArray(rem.size) { rem[it].toByte() }
    }

    private fun drawFunctionPatterns(modules: BooleanArray, isFunction: BooleanArray, spec: VersionSpec) {
        val size = spec.size
        fun setFunc(r: Int, c: Int, dark: Boolean) {
            if (r !in 0 until size || c !in 0 until size) return
            modules[r * size + c] = dark
            isFunction[r * size + c] = true
        }

        // Timing patterns
        for (i in 0 until size) {
            setFunc(6, i, i % 2 == 0)
            setFunc(i, 6, i % 2 == 0)
        }

        // 3 finder patterns + 1-module white separators
        fun drawFinder(top: Int, left: Int) {
            for (dr in -1..7) {
                for (dc in -1..7) {
                    val r = top + dr
                    val c = left + dc
                    if (r !in 0 until size || c !in 0 until size) continue
                    val dist = maxOf(kotlin.math.abs(dr - 3), kotlin.math.abs(dc - 3))
                    val dark = dist != 2 && dist != 4
                    setFunc(r, c, dark)
                }
            }
        }
        drawFinder(0, 0)
        drawFinder(0, size - 7)
        drawFinder(size - 7, 0)

        // Single alignment pattern for Versions 2–6 (Versions 1 has none)
        if (spec.alignmentCenter > 0) {
            val center = spec.alignmentCenter
            for (dr in -2..2) {
                for (dc in -2..2) {
                    val dist = maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc))
                    setFunc(center + dr, center + dc, dist != 1)
                }
            }
        }

        // Reserve format info cells (dummy values, overwritten per mask)
        for (i in 0..5) {
            setFunc(i, 8, false)
            setFunc(8, i, false)
        }
        setFunc(7, 8, false)
        setFunc(8, 7, false)
        setFunc(8, 8, false)
        for (i in 0..7) setFunc(8, size - 1 - i, false)
        for (i in 0..6) setFunc(size - 1 - i, 8, false)

        // Fixed dark module
        setFunc(4 * spec.version + 9, 8, true)
    }

    private fun placeCodewords(modules: BooleanArray, isFunction: BooleanArray, size: Int, codewords: ByteArray) {
        var bitIndex = 0
        val totalBits = codewords.size * 8
        var upward = true
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5 // Skip vertical timing pattern column
            for (step in 0 until size) {
                val r = if (upward) size - 1 - step else step
                for (offset in 0..1) {
                    val c = right - offset
                    val idx = r * size + c
                    if (!isFunction[idx]) {
                        val dark = if (bitIndex < totalBits) {
                            ((codewords[bitIndex ushr 3].toInt() ushr (7 - (bitIndex and 7))) and 1) != 0
                        } else {
                            false
                        }
                        modules[idx] = dark
                        bitIndex++
                    }
                }
            }
            upward = !upward
            right -= 2
        }
    }

    private fun applyMask(
        base: BooleanArray,
        isFunction: BooleanArray,
        size: Int,
        mask: Int,
        out: BooleanArray,
    ) {
        for (r in 0 until size) {
            val rowOffset = r * size
            for (c in 0 until size) {
                val idx = rowOffset + c
                val invert = if (isFunction[idx]) false else when (mask) {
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
                out[idx] = base[idx] xor invert
            }
        }
    }

    // ISO/IEC 18004 Annex C: EC Level M format indicator is 0b00.
    internal fun formatBitsForMaskM(mask: Int): Int {
        val data = mask and 0x7 // (0b00 shl 3) or mask
        var rem = data shl 10
        for (i in 4 downTo 0) {
            if (((rem ushr (i + 10)) and 1) != 0) {
                rem = rem xor (0x537 shl i)
            }
        }
        return ((data shl 10) or rem) xor 0x5412
    }

    private fun drawFormatBits(modules: BooleanArray, size: Int, mask: Int) {
        val bits = formatBitsForMaskM(mask)
        fun bit(i: Int) = ((bits ushr i) and 1) != 0

        // Copy 1 (around top-left finder)
        for (i in 0..5) modules[i * size + 8] = bit(i)
        modules[7 * size + 8] = bit(6)
        modules[8 * size + 8] = bit(7)
        modules[8 * size + 7] = bit(8)
        for (i in 9..14) modules[8 * size + (14 - i)] = bit(i)

        // Copy 2 (top-right and bottom-left)
        for (i in 0..7) modules[8 * size + (size - 1 - i)] = bit(i)
        for (i in 8..14) modules[(size - 15 + i) * size + 8] = bit(i)
    }

    private fun computePenalty(modules: BooleanArray, size: Int): Int {
        var penalty = 0

        // Rule 1: adjacent modules in row/column with same color (>= 5)
        for (r in 0 until size) {
            var runColor = modules[r * size]
            var runLen = 1
            for (c in 1 until size) {
                val cur = modules[r * size + c]
                if (cur == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = cur
                    runLen = 1
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }
        for (c in 0 until size) {
            var runColor = modules[c]
            var runLen = 1
            for (r in 1 until size) {
                val cur = modules[r * size + c]
                if (cur == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = cur
                    runLen = 1
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }

        // Rule 2: 2x2 blocks of same color
        for (r in 0 until size - 1) {
            for (c in 0 until size - 1) {
                val v = modules[r * size + c]
                if (v == modules[r * size + c + 1] &&
                    v == modules[(r + 1) * size + c] &&
                    v == modules[(r + 1) * size + c + 1]
                ) {
                    penalty += 3
                }
            }
        }

        // Rule 3: finder-like 1:1:3:1:1 patterns with 4 light modules on either side
        fun matchesFinderPattern(get: (Int) -> Boolean, start: Int): Boolean {
            val a = get(start) && !get(start + 1) && get(start + 2) && get(start + 3) && get(start + 4) &&
                !get(start + 5) && get(start + 6) && !get(start + 7) && !get(start + 8) && !get(start + 9) && !get(start + 10)
            val b = !get(start) && !get(start + 1) && !get(start + 2) && !get(start + 3) &&
                get(start + 4) && !get(start + 5) && get(start + 6) && get(start + 7) && get(start + 8) &&
                !get(start + 9) && get(start + 10)
            return a || b
        }
        for (r in 0 until size) {
            val rowOff = r * size
            for (c in 0..size - 11) {
                if (matchesFinderPattern({ modules[rowOff + it] }, c)) penalty += 40
            }
        }
        for (c in 0 until size) {
            for (r in 0..size - 11) {
                if (matchesFinderPattern({ modules[it * size + c] }, r)) penalty += 40
            }
        }

        // Rule 4: balance of dark modules
        var dark = 0
        for (m in modules) if (m) dark++
        val total = size * size
        val k = kotlin.math.abs(dark * 20 - total * 10) / total
        penalty += k * 10

        return penalty
    }
}
