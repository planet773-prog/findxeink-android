package io.github.planet773prog.findxeink

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder

enum class Fit(val label: String) { COVER("Füllen"), CONTAIN("Einpassen"), STRETCH("Strecken") }

data class PhotoSettings(
    val fit: Fit = Fit.COVER,
    val rotate: Int = 0,
    /** 100 = no zoom. */
    val zoom: Int = 100,
    /** -100..100: where the visible window sits inside the overflow. */
    val offsetX: Int = 0,
    val offsetY: Int = 0,
    val brightness: Int = 0,
    val contrast: Int = 0,
    val saturation: Int = 100,
    val dither: Dither = Dither.FS,
)

sealed class Source {
    data class Photo(val bitmap: Bitmap, val s: PhotoSettings) : Source()
    data class Text(val text: String, val fg: Ink, val bg: Ink, val bold: Boolean) : Source()
    data class Qr(val text: String) : Source()
}

class RenderResult(
    val indices: ByteArray,
    val palette: List<Ink>,
    val width: Int,
    val height: Int,
    val packed: ByteArray,
) {
    fun previewBitmap(): Bitmap =
        Bitmap.createBitmap(ImagePipeline.indicesToArgb(indices, palette), width, height, Bitmap.Config.ARGB_8888)
}

/** Port of render.js: compose a source at panel resolution, quantise, pack. */
object Renderer {

    fun render(source: Source, panel: Protocol.Panel): RenderResult {
        val w = panel.width
        val h = panel.height
        val palette = ImagePipeline.paletteFor(panel.bpp)

        val indices: ByteArray = when (source) {
            is Source.Qr -> qrIndices(source.text, w, h, palette)
            else -> {
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                when (source) {
                    is Source.Photo -> {
                        canvas.drawColor(ImagePipeline.WHITE.argb)
                        drawPhoto(canvas, source.bitmap, w, h, source.s)
                    }
                    is Source.Text -> {
                        canvas.drawColor(source.bg.argb)
                        drawText(canvas, source, w, h)
                    }
                    else -> Unit
                }
                val argb = IntArray(w * h)
                bmp.getPixels(argb, 0, w, 0, 0, w, h)
                bmp.recycle()
                val rgba = IntArray(w * h * 4)
                for (p in argb.indices) {
                    val c = argb[p]
                    rgba[p * 4] = (c shr 16) and 0xFF
                    rgba[p * 4 + 1] = (c shr 8) and 0xFF
                    rgba[p * 4 + 2] = c and 0xFF
                    rgba[p * 4 + 3] = 255
                }
                if (source is Source.Photo) {
                    ImagePipeline.adjust(rgba, source.s.brightness, source.s.contrast, source.s.saturation)
                    ImagePipeline.quantize(rgba, w, h, palette, source.s.dither, 1.0, true)
                } else {
                    // Synthetic content is already in palette colours: never dither it.
                    ImagePipeline.quantize(rgba, w, h, palette, Dither.NONE)
                }
            }
        }
        val packed = ImagePipeline.pack(indices, w, h, palette, panel.bpp, panel.model)
        return RenderResult(indices, palette, w, h, packed)
    }

    private fun drawPhoto(canvas: Canvas, bmp: Bitmap, w: Int, h: Int, s: PhotoSettings) {
        val rot = ((s.rotate % 360) + 360) % 360
        val swap = rot == 90 || rot == 270
        val dw = if (swap) h.toFloat() else w.toFloat()
        val dh = if (swap) w.toFloat() else h.toFloat()
        val sw = bmp.width.toFloat()
        val sh = bmp.height.toFloat()

        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        canvas.save()
        canvas.translate(w / 2f, h / 2f)
        canvas.rotate(rot.toFloat())

        val dst: RectF = if (s.fit == Fit.STRETCH) {
            RectF(-dw / 2, -dh / 2, dw / 2, dh / 2)
        } else {
            val base = if (s.fit == Fit.COVER) maxOf(dw / sw, dh / sh) else minOf(dw / sw, dh / sh)
            val scale = base * s.zoom.coerceIn(100, 500) / 100f
            val rw = sw * scale
            val rh = sh * scale
            // Shift by the overflow so the offset sliders pan within the photo.
            val ox = maxOf(0f, (rw - dw) / 2) * (-s.offsetX / 100f)
            val oy = maxOf(0f, (rh - dh) / 2) * (-s.offsetY / 100f)
            RectF(-rw / 2 + ox, -rh / 2 + oy, rw / 2 + ox, rh / 2 + oy)
        }
        canvas.drawBitmap(bmp, null, dst, paint)
        canvas.restore()
    }

    /** Auto-shrink text until every line fits (name badges must never overflow). */
    private fun drawText(canvas: Canvas, src: Source.Text, w: Int, h: Int) {
        val pad = Math.round(minOf(w, h) * 0.06f)
        val lines = src.text.split('\n')
        val maxW = w - pad * 2
        val maxH = h - pad * 2
        // Anti-aliasing off: grey edges would be matched to yellow on the panel.
        val paint = Paint().apply {
            isAntiAlias = false
            color = src.fg.argb
            typeface = Typeface.create(Typeface.SANS_SERIF, if (src.bold) Typeface.BOLD else Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
        }
        var size = (h / maxOf(1, lines.size) * 0.8f).toInt()
        while (size > 6) {
            paint.textSize = size.toFloat()
            val lineH = size * 1.2f
            if (lineH * lines.size <= maxH && lines.all { paint.measureText(it) <= maxW }) break
            size--
        }
        paint.textSize = size.toFloat()
        val lineH = size * 1.2f
        val fm = paint.fontMetrics
        val centreOffset = -(fm.ascent + fm.descent) / 2
        val y0 = h / 2f - ((lines.size - 1) * lineH) / 2
        lines.forEachIndexed { i, line -> canvas.drawText(line, w / 2f, y0 + i * lineH + centreOffset, paint) }
    }

    /** QR codes go straight into index space with integer module scaling. */
    private fun qrIndices(text: String, w: Int, h: Int, palette: List<Ink>): ByteArray {
        val white = palette.indexOf(ImagePipeline.WHITE).toByte()
        val black = palette.indexOf(ImagePipeline.BLACK).toByte()
        val out = ByteArray(w * h) { white }
        if (text.isEmpty()) return out
        val qr = Encoder.encode(text, ErrorCorrectionLevel.M, mapOf(EncodeHintType.CHARACTER_SET to "UTF-8"))
        val m = qr.matrix
        val modules = m.width
        val quiet = 2
        val scale = minOf(w, h) / (modules + quiet * 2)
        require(scale >= 1) { "Text zu lang für diese Displaygrösse" }
        val size = modules * scale
        val ox = (w - size) / 2
        val oy = (h - size) / 2
        for (my in 0 until modules) for (mx in 0 until modules) {
            if (m.get(mx, my).toInt() == 1) {
                for (dy in 0 until scale) for (dx in 0 until scale) {
                    out[(oy + my * scale + dy) * w + ox + mx * scale + dx] = black
                }
            }
        }
        return out
    }
}
