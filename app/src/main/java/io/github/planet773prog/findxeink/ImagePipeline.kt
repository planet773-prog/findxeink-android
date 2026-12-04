package io.github.planet773prog.findxeink

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Palettes, adjustments, dithering, quantisation and bit packing — a Kotlin port
 * of image.js from https://github.com/DatDraggy/web-findXeink-f15 (MIT).
 *
 *   2 bpp: codes 0 = RED, 1 = YELLOW, 2 = WHITE, 3 = BLACK; 4 px per byte, MSB first.
 *   1 bpp: 8 px per byte, MSB first, a set bit means black.
 *   Flat pixel stream, no row padding. Row-major, except model 4 (F20):
 *   column-major from the right edge.
 *
 * Pure: works on plain arrays so it can be unit tested on the JVM.
 */
data class Ink(val id: String, val code: Int, val r: Int, val g: Int, val b: Int, val label: String) {
    val argb: Int get() = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

enum class Dither(val label: String) {
    FS("Floyd-Steinberg"),
    ATKINSON("Atkinson"),
    ORDERED("Ordered 8×8"),
    NONE("Keins (nächste Farbe)"),
}

object ImagePipeline {
    val RED = Ink("red", 0, 220, 40, 40, "Rot")
    val YELLOW = Ink("yellow", 1, 240, 205, 50, "Gelb")
    val WHITE = Ink("white", 2, 255, 255, 255, "Weiss")
    val BLACK = Ink("black", 3, 0, 0, 0, "Schwarz")

    /** All inks, in firmware code order. */
    val INKS = listOf(RED, YELLOW, WHITE, BLACK)

    private val BAYER8 = intArrayOf(
        0, 32, 8, 40, 2, 34, 10, 42,
        48, 16, 56, 24, 50, 18, 58, 26,
        12, 44, 4, 36, 14, 46, 6, 38,
        60, 28, 52, 20, 62, 30, 54, 22,
        3, 35, 11, 43, 1, 33, 9, 41,
        51, 19, 59, 27, 49, 17, 57, 25,
        15, 47, 7, 39, 13, 45, 5, 37,
        63, 31, 55, 23, 61, 29, 53, 21,
    )

    fun paletteFor(bpp: Int): List<Ink> = if (bpp == 1) listOf(WHITE, BLACK) else INKS

    fun bufferSize(width: Int, height: Int, bpp: Int): Int =
        ((width.toLong() * height * bpp + 7) / 8).toInt()

    private fun byte(n: Double): Int = if (n <= 0) 0 else if (n >= 255) 255 else n.roundToInt()

    /**
     * Brightness/contrast -100..100 (0 neutral), saturation 0..300 (100 neutral),
     * gamma 10..300 (100 neutral). Mutates [rgba] (r,g,b,a per pixel) in place.
     */
    fun adjust(rgba: IntArray, brightness: Int = 0, contrast: Int = 0, saturation: Int = 100, gamma: Int = 100) {
        val bri = brightness.coerceIn(-100, 100) * 2.55
        val con = contrast.coerceIn(-100, 100) / 100.0
        val sat = saturation.coerceIn(0, 300) / 100.0
        val gam = gamma.coerceIn(10, 300)
        val cf = (1.015 * (con + 1)) / (1.015 - con)
        val lut: IntArray? = if (gam == 100) null else {
            val exp = 100.0 / gam
            IntArray(256) { byte(255 * (it / 255.0).pow(exp)) }
        }
        if (bri == 0.0 && con == 0.0 && sat == 1.0 && lut == null) return

        var i = 0
        while (i + 3 < rgba.size) {
            var r = rgba[i].toDouble()
            var g = rgba[i + 1].toDouble()
            var b = rgba[i + 2].toDouble()
            if (lut != null) {
                r = lut[byte(r)].toDouble(); g = lut[byte(g)].toDouble(); b = lut[byte(b)].toDouble()
            }
            if (sat != 1.0) {
                val l = 0.2126 * r + 0.7152 * g + 0.0722 * b
                r = l + (r - l) * sat; g = l + (g - l) * sat; b = l + (b - l) * sat
            }
            if (cf != 1.0) {
                r = cf * (r - 128) + 128; g = cf * (g - 128) + 128; b = cf * (b - 128) + 128
            }
            if (bri != 0.0) {
                r += bri; g += bri; b += bri
            }
            rgba[i] = byte(r); rgba[i + 1] = byte(g); rgba[i + 2] = byte(b)
            i += 4
        }
    }

    /** Luminance-weighted nearest ink (0.30/0.59/0.11) — found by eye on real hardware. */
    private fun nearest(palette: List<Ink>, r: Double, g: Double, b: Double): Int {
        var best = 0
        var bd = Double.MAX_VALUE
        for (i in palette.indices) {
            val p = palette[i]
            val dr = (r - p.r) * 0.30
            val dg = (g - p.g) * 0.59
            val db = (b - p.b) * 0.11
            val d = dr * dr + dg * dg + db * db
            if (d < bd) { bd = d; best = i }
        }
        return best
    }

    private val KERNEL_FS = arrayOf(
        doubleArrayOf(1.0, 0.0, 7 / 16.0), doubleArrayOf(-1.0, 1.0, 3 / 16.0),
        doubleArrayOf(0.0, 1.0, 5 / 16.0), doubleArrayOf(1.0, 1.0, 1 / 16.0),
    )
    private val KERNEL_ATKINSON = arrayOf(
        doubleArrayOf(1.0, 0.0, 1 / 8.0), doubleArrayOf(2.0, 0.0, 1 / 8.0), doubleArrayOf(-1.0, 1.0, 1 / 8.0),
        doubleArrayOf(0.0, 1.0, 1 / 8.0), doubleArrayOf(1.0, 1.0, 1 / 8.0), doubleArrayOf(0.0, 2.0, 1 / 8.0),
    )

    /** Quantise RGBA to palette indices. */
    fun quantize(
        rgba: IntArray, width: Int, height: Int, palette: List<Ink>,
        dither: Dither = Dither.NONE, strength: Double = 1.0, serpentine: Boolean = true,
    ): ByteArray {
        val n = width * height
        require(rgba.size >= n * 4)
        val s = strength.coerceIn(0.0, 1.0)
        val out = ByteArray(n)

        if (dither == Dither.NONE || dither == Dither.ORDERED) {
            val span = (255.0 / maxOf(1, palette.size - 1)) * s * 2
            for (y in 0 until height) for (x in 0 until width) {
                val i = (y * width + x) * 4
                var r = rgba[i].toDouble(); var g = rgba[i + 1].toDouble(); var b = rgba[i + 2].toDouble()
                if (dither == Dither.ORDERED && span != 0.0) {
                    val t = (BAYER8[(y and 7) * 8 + (x and 7)] / 64.0 - 0.5) * span
                    r += t; g += t; b += t
                }
                out[y * width + x] = nearest(palette, r, g, b).toByte()
            }
            return out
        }

        val kernel = if (dither == Dither.FS) KERNEL_FS else KERNEL_ATKINSON
        val buf = FloatArray(n * 3)
        for (p in 0 until n) {
            buf[p * 3] = rgba[p * 4].toFloat()
            buf[p * 3 + 1] = rgba[p * 4 + 1].toFloat()
            buf[p * 3 + 2] = rgba[p * 4 + 2].toFloat()
        }
        for (y in 0 until height) {
            val ltr = !serpentine || (y and 1) == 0
            val dir = if (ltr) 1 else -1
            var x = if (ltr) 0 else width - 1
            for (k in 0 until width) {
                val j = (y * width + x) * 3
                val r = buf[j].toDouble(); val g = buf[j + 1].toDouble(); val b = buf[j + 2].toDouble()
                val idx = nearest(palette, r, g, b)
                out[y * width + x] = idx.toByte()
                val ink = palette[idx]
                val er = (r - ink.r) * s
                val eg = (g - ink.g) * s
                val eb = (b - ink.b) * s
                if (er != 0.0 || eg != 0.0 || eb != 0.0) {
                    for (q in kernel) {
                        val kx = x + q[0].toInt() * dir
                        val ky = y + q[1].toInt()
                        if (kx < 0 || kx >= width || ky >= height) continue
                        val f = q[2]
                        val t = (ky * width + kx) * 3
                        buf[t] = (buf[t] + er * f).toFloat()
                        buf[t + 1] = (buf[t + 1] + eg * f).toFloat()
                        buf[t + 2] = (buf[t + 2] + eb * f).toFloat()
                    }
                }
                x += dir
            }
        }
        return out
    }

    private inline fun eachInDeviceOrder(width: Int, height: Int, model: Int, fn: (p: Int, n: Int) -> Unit) {
        if (model == 4) {
            var n = 0
            for (x in width - 1 downTo 0) for (y in 0 until height) fn(y * width + x, n++)
        } else {
            for (p in 0 until width * height) fn(p, p)
        }
    }

    /** Pack palette indices into the wire format. */
    fun pack(indices: ByteArray, width: Int, height: Int, palette: List<Ink>, bpp: Int, model: Int): ByteArray {
        require(indices.size >= width * height)
        val bytes = ByteArray(bufferSize(width, height, bpp))
        if (bpp == 2) {
            val codes = IntArray(palette.size) { palette[it].code }
            eachInDeviceOrder(width, height, model) { p, n ->
                val c = codes[indices[p].toInt()]
                bytes[n shr 2] = (bytes[n shr 2].toInt() or (c shl (6 - 2 * (n and 3)))).toByte()
            }
        } else {
            val black = BooleanArray(palette.size) { palette[it].code == BLACK.code }
            eachInDeviceOrder(width, height, model) { p, n ->
                if (black[indices[p].toInt()]) {
                    bytes[n shr 3] = (bytes[n shr 3].toInt() or (0x80 shr (n and 7))).toByte()
                }
            }
        }
        return bytes
    }

    /** Expand indices to ARGB for the on-screen preview. */
    fun indicesToArgb(indices: ByteArray, palette: List<Ink>): IntArray =
        IntArray(indices.size) { palette[indices[it].toInt()].argb }
}
