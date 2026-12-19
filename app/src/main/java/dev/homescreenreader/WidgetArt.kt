package dev.homescreenreader

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Dynamic cover-derived color palettes, blurred atmospheric backdrops, glowing progress bars,
 * and sculptural radial dial artwork for Unison's atmospheric home-screen widgets.
 */
object WidgetArt {
    data class CoverPalette(
        val deep: Int,
        val mid: Int,
        val accent: Int,
        val accentBright: Int,
        val onAccent: Int,
    )

    val defaultPalette = CoverPalette(
        deep = Color.rgb(10, 29, 43),
        mid = Color.rgb(20, 56, 74),
        accent = Color.rgb(46, 211, 214),
        accentBright = Color.rgb(136, 240, 242),
        onAccent = Color.rgb(6, 36, 48),
    )

    /** Extracts a deep atmospheric backdrop mood + luminous accent color directly from the book's cover art. */
    fun extractPalette(cover: Bitmap?): CoverPalette {
        if (cover == null || cover.width <= 0 || cover.height <= 0) return defaultPalette
        val sample = Bitmap.createScaledBitmap(cover, 24, 24, true)
        val pixels = IntArray(24 * 24)
        sample.getPixels(pixels, 0, 24, 0, 0, 24, 24)
        if (sample !== cover) sample.recycle()

        val hsl = FloatArray(3)
        val hueBins = FloatArray(12)
        val hueSumSin = FloatArray(12)
        val hueSumCos = FloatArray(12)
        val satSum = FloatArray(12)
        var bestAccentScore = -1f
        val bestAccentHsl = floatArrayOf(185f, 0.72f, 0.62f)
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var count = 0

        for (px in pixels) {
            if (Color.alpha(px) < 180) continue
            val r = Color.red(px)
            val g = Color.green(px)
            val b = Color.blue(px)
            sumR += r; sumG += g; sumB += b; count++
            ColorUtils.RGBToHSL(r, g, b, hsl)
            val h = hsl[0]
            val s = hsl[1]
            val l = hsl[2]
            if (s > 0.14f && l in 0.08f..0.92f) {
                val bin = ((h / 30f).toInt()).coerceIn(0, 11)
                val w = s * (1f - abs(l - 0.5f))
                hueBins[bin] += w
                val rad = Math.toRadians(h.toDouble())
                hueSumSin[bin] += (sin(rad) * w).toFloat()
                hueSumCos[bin] += (cos(rad) * w).toFloat()
                satSum[bin] += s * w
            }
            val accentScore = s * s * (1.15f - abs(l - 0.54f) * 1.4f)
            if (s > 0.24f && l in 0.18f..0.85f && accentScore > bestAccentScore) {
                bestAccentScore = accentScore
                bestAccentHsl[0] = h
                bestAccentHsl[1] = s
                bestAccentHsl[2] = l
            }
        }
        if (count == 0) return defaultPalette

        var dominantBin = -1
        var maxWeight = 0f
        for (i in hueBins.indices) {
            if (hueBins[i] > maxWeight) {
                maxWeight = hueBins[i]
                dominantBin = i
            }
        }

        val baseHsl = FloatArray(3)
        if (dominantBin >= 0 && maxWeight > 0.8f) {
            var avgHue = Math.toDegrees(kotlin.math.atan2(hueSumSin[dominantBin].toDouble(), hueSumCos[dominantBin].toDouble())).toFloat()
            if (avgHue < 0f) avgHue += 360f
            baseHsl[0] = avgHue
            baseHsl[1] = (satSum[dominantBin] / maxWeight).coerceIn(0.28f, 0.58f)
            baseHsl[2] = 0.13f
        } else {
            ColorUtils.RGBToHSL((sumR / count).toInt(), (sumG / count).toInt(), (sumB / count).toInt(), baseHsl)
            baseHsl[1] = baseHsl[1].coerceIn(0.16f, 0.42f)
            baseHsl[2] = 0.12f
        }

        val deep = ColorUtils.HSLToColor(floatArrayOf(baseHsl[0], baseHsl[1].coerceIn(0.22f, 0.54f), 0.11f))
        val mid = ColorUtils.HSLToColor(floatArrayOf((baseHsl[0] + 14f) % 360f, (baseHsl[1] * 1.05f).coerceIn(0.24f, 0.58f), 0.21f))

        val accentHsl = if (bestAccentScore > 0.08f) {
            floatArrayOf(
                bestAccentHsl[0],
                bestAccentHsl[1].coerceIn(0.58f, 0.88f),
                bestAccentHsl[2].coerceIn(0.58f, 0.70f),
            )
        } else {
            floatArrayOf((baseHsl[0] + 35f) % 360f, 0.65f, 0.64f)
        }
        val accent = ColorUtils.HSLToColor(accentHsl)
        val accentBright = ColorUtils.HSLToColor(
            floatArrayOf(accentHsl[0], (accentHsl[1] * 0.92f).coerceIn(0.45f, 0.92f), (accentHsl[2] + 0.14f).coerceAtMost(0.84f))
        )
        val darkInk = Color.rgb(11, 18, 24)
        val onAccent = if (ColorUtils.calculateContrast(darkInk, accent) >= 4.5) darkInk else Color.WHITE
        return CoverPalette(deep, mid, accent, accentBright, onAccent)
    }

    /** Full-bleed blurred atmospheric cover backdrop for Ambient Poster and Liquid Glass Bar (compact RGB_565). */
    fun renderAmbientBackdrop(cover: Bitmap?, palette: CoverPalette, width: Int = 320, height: Int = 180): Bitmap {
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        if (cover != null && cover.width > 0 && cover.height > 0) {
            val smallW = 72
            val smallH = max(24, (72f * height / width).toInt())
            val tiny = centerCrop(cover, smallW, smallH)
            val blurred = boxBlur(tiny, 4, 3)
            tiny.recycle()
            canvas.drawBitmap(blurred, null, RectF(0f, 0f, width.toFloat(), height.toFloat()), paint)
            blurred.recycle()
        } else {
            paint.shader = LinearGradient(
                0f, 0f, width.toFloat(), height.toFloat(),
                intArrayOf(palette.mid, palette.deep, Color.rgb(7, 16, 24)),
                floatArrayOf(0f, 0.58f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            paint.shader = null
        }

        // Rich directional scrim so white text & frosted buttons always read cleanly.
        paint.shader = LinearGradient(
            0f, 0f, width.toFloat(), height.toFloat(),
            intArrayOf(
                ColorUtils.setAlphaComponent(palette.deep, 138),
                ColorUtils.setAlphaComponent(palette.deep, 196),
                Color.argb(226, 8, 11, 16),
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)

        // Luminous ambient cover-accent bloom in the upper-left corner.
        paint.shader = RadialGradient(
            width * 0.22f, height * 0.22f, width * 0.65f,
            intArrayOf(ColorUtils.setAlphaComponent(palette.accentBright, 76), Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        paint.shader = null
        return out
    }

    /** Slim luminous two-tone cover-accent progress pill for Liquid Glass Bar, Cinema Poster, and Glow Tile. */
    fun renderGlowBar(progressPermille: Int, palette: CoverPalette, width: Int = 280, height: Int = 10): Bitmap {
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val r = height * 0.5f

        paint.color = Color.argb(64, 255, 255, 255)
        canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, paint)

        val p = progressPermille.coerceIn(0, 1000) / 1000f
        if (p > 0.002f) {
            val fillW = (width * p).coerceAtLeast(height.toFloat())
            paint.color = Color.WHITE
            paint.alpha = 255
            paint.shader = LinearGradient(
                0f, 0f, fillW, 0f,
                palette.accent, palette.accentBright,
                Shader.TileMode.CLAMP,
            )
            canvas.drawRoundRect(RectF(0f, 0f, fillW, height.toFloat()), r, r, paint)
            paint.shader = null
        }
        return out
    }

    /** Dynamic jewel-tone background for Aura Dial (compact RGB_565). */
    fun renderAuraBackdrop(palette: CoverPalette, size: Int = 220): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(
            0f, 0f, size.toFloat(), size.toFloat(),
            intArrayOf(palette.mid, palette.deep, Color.rgb(9, 12, 18)),
            floatArrayOf(0f, 0.62f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
        paint.shader = RadialGradient(
            size * 0.5f, size * 0.42f, size * 0.62f,
            intArrayOf(ColorUtils.setAlphaComponent(palette.accent, 68), Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
        return out
    }

    /** Sculptural circular cover medallion encircled by a luminous radial progress arc for Aura Dial. */
    fun renderAuraDial(cover: Bitmap?, progressPermille: Int, playing: Boolean, palette: CoverPalette): Bitmap {
        val size = 280
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val cx = size * 0.5f
        val cy = size * 0.5f
        val ringR = 114f
        val artR = 92f

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        // Subtle outer glow behind the progress ring.
        paint.shader = RadialGradient(
            cx, cy, ringR + 24f,
            intArrayOf(
                ColorUtils.setAlphaComponent(palette.accent, if (playing) 82 else 48),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, ringR + 24f, paint)
        paint.shader = null

        // Subtle perimeter dial tick marks.
        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(46, 255, 255, 255)
            strokeWidth = 2f
            strokeCap = Paint.Cap.ROUND
        }
        for (i in 0 until 36) {
            val rad = Math.toRadians((i * 10 - 90).toDouble())
            val inner = ringR + 12f
            val outer = ringR + if (i % 9 == 0) 19f else 15.5f
            canvas.drawLine(
                (cx + cos(rad) * inner).toFloat(), (cy + sin(rad) * inner).toFloat(),
                (cx + cos(rad) * outer).toFloat(), (cy + sin(rad) * outer).toFloat(),
                tickPaint,
            )
        }

        // Matte translucent progress ring track.
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 12f
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(44, 255, 255, 255)
        }
        val ringBounds = RectF(cx - ringR, cy - ringR, cx + ringR, cy + ringR)
        canvas.drawOval(ringBounds, ringPaint)

        // Luminous progress sweep arc.
        val sweep = (progressPermille.coerceIn(0, 1000) / 1000f) * 360f
        if (sweep > 0.5f) {
            ringPaint.color = Color.WHITE
            ringPaint.alpha = 255
            val sweepShader = SweepGradient(
                cx, cy,
                intArrayOf(palette.accent, palette.accentBright, Color.WHITE, palette.accent),
                floatArrayOf(0f, 0.45f, 0.92f, 1f),
            )
            val m = Matrix().apply { postRotate(-90f, cx, cy) }
            sweepShader.setLocalMatrix(m)
            ringPaint.shader = sweepShader
            canvas.drawArc(ringBounds, -90f, sweep.coerceAtLeast(5f), false, ringPaint)
            ringPaint.shader = null

            // Glowing jewel bead at the leading tip of the arc.
            val tipRad = Math.toRadians((sweep - 90f).toDouble())
            val tx = (cx + cos(tipRad) * ringR).toFloat()
            val ty = (cy + sin(tipRad) * ringR).toFloat()
            paint.color = ColorUtils.setAlphaComponent(palette.accentBright, 130)
            canvas.drawCircle(tx, ty, 11f, paint)
            paint.color = Color.WHITE
            canvas.drawCircle(tx, ty, 5.2f, paint)
        }

        // Circular cover art centered inside the dial.
        if (cover != null && cover.width > 0 && cover.height > 0) {
            drawCircularBitmap(canvas, cover, cx, cy, artR)
        } else {
            paint.shader = LinearGradient(
                cx - artR, cy - artR, cx + artR, cy + artR,
                palette.mid, palette.deep,
                Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(cx, cy, artR, paint)
            paint.shader = null
            val fallbackRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2.5f
                color = ColorUtils.setAlphaComponent(palette.accentBright, 130)
            }
            canvas.drawCircle(cx, cy, artR * 0.52f, fallbackRing)
            canvas.drawCircle(cx, cy, artR * 0.28f, fallbackRing)
        }

        // Crisp inner glass rim around the circular artwork.
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.argb(92, 255, 255, 255)
        }
        canvas.drawCircle(cx, cy, artR - 1f, rim)
        return out
    }

    /** Formats remaining audiobook listening time (accounting for speed) as a crisp readable phrase. */
    fun formatTimeLeft(remainingMs: Long, speed: Float): String {
        val adj = (remainingMs.coerceAtLeast(0L) / speed.coerceIn(0.5f, 3.0f)).toLong()
        if (adj <= 0L) return "Done"
        val totalMin = adj / 60_000L
        if (totalMin < 1L) return "< 1m left"
        val hours = totalMin / 60L
        val mins = totalMin % 60L
        return if (hours > 0L) "${hours}h ${mins}m left" else "${mins}m left"
    }

    /** Compact remaining duration for small badges (e.g. "2h 14m", "42m"). */
    fun formatCompactLeft(remainingMs: Long, speed: Float): String {
        val adj = (remainingMs.coerceAtLeast(0L) / speed.coerceIn(0.5f, 3.0f)).toLong()
        if (adj <= 0L) return "Done"
        val totalMin = adj / 60_000L
        if (totalMin < 1L) return "<1m"
        val hours = totalMin / 60L
        val mins = totalMin % 60L
        return if (hours > 0L) "${hours}h ${mins}m" else "${mins}m"
    }

    private fun drawCircularBitmap(canvas: Canvas, bitmap: Bitmap, cx: Float, cy: Float, radius: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val d = radius * 2f
        val scale = max(d / bitmap.width, d / bitmap.height)
        val m = Matrix()
        m.setScale(scale, scale)
        m.postTranslate(cx - bitmap.width * scale * 0.5f, cy - bitmap.height * scale * 0.5f)
        shader.setLocalMatrix(m)
        paint.shader = shader
        canvas.drawCircle(cx, cy, radius, paint)
    }

    private fun centerCrop(source: Bitmap, targetW: Int, targetH: Int): Bitmap {
        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val scale = max(targetW.toFloat() / source.width, targetH.toFloat() / source.height)
        val m = Matrix()
        m.setScale(scale, scale)
        m.postTranslate((targetW - source.width * scale) * 0.5f, (targetH - source.height * scale) * 0.5f)
        canvas.drawBitmap(source, m, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    /** Fast separable box blur run `passes` times on a small bitmap (smooth Gaussian approximation in < 2 ms). */
    private fun boxBlur(source: Bitmap, radius: Int, passes: Int): Bitmap {
        val w = source.width
        val h = source.height
        val a = IntArray(w * h)
        val b = IntArray(w * h)
        source.getPixels(a, 0, w, 0, 0, w, h)
        val span = radius * 2 + 1
        repeat(passes) {
            for (y in 0 until h) {
                val row = y * w
                var sr = 0; var sg = 0; var sb = 0
                for (i in -radius..radius) {
                    val px = a[row + i.coerceIn(0, w - 1)]
                    sr += (px shr 16) and 0xFF
                    sg += (px shr 8) and 0xFF
                    sb += px and 0xFF
                }
                for (x in 0 until w) {
                    b[row + x] = (0xFF shl 24) or ((sr / span) shl 16) or ((sg / span) shl 8) or (sb / span)
                    val outPx = a[row + (x - radius).coerceIn(0, w - 1)]
                    val inPx = a[row + (x + radius + 1).coerceIn(0, w - 1)]
                    sr += ((inPx shr 16) and 0xFF) - ((outPx shr 16) and 0xFF)
                    sg += ((inPx shr 8) and 0xFF) - ((outPx shr 8) and 0xFF)
                    sb += (inPx and 0xFF) - (outPx and 0xFF)
                }
            }
            for (x in 0 until w) {
                var sr = 0; var sg = 0; var sb = 0
                for (i in -radius..radius) {
                    val px = b[i.coerceIn(0, h - 1) * w + x]
                    sr += (px shr 16) and 0xFF
                    sg += (px shr 8) and 0xFF
                    sb += px and 0xFF
                }
                for (y in 0 until h) {
                    a[y * w + x] = (0xFF shl 24) or ((sr / span) shl 16) or ((sg / span) shl 8) or (sb / span)
                    val outPx = b[(y - radius).coerceIn(0, h - 1) * w + x]
                    val inPx = b[(y + radius + 1).coerceIn(0, h - 1) * w + x]
                    sr += ((inPx shr 16) and 0xFF) - ((outPx shr 16) and 0xFF)
                    sg += ((inPx shr 8) and 0xFF) - ((outPx shr 8) and 0xFF)
                    sb += (inPx and 0xFF) - (outPx and 0xFF)
                }
            }
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(a, 0, w, 0, 0, w, h)
        return out
    }
}
