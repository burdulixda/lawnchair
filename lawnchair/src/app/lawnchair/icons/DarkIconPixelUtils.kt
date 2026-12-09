package app.lawnchair.icons

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Drawable
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal enum class BgCategory {
    ALREADY_DARK,
    NEUTRAL_LIGHT,
    NEUTRAL_GRAY,
    BRAND_COLOR,
}

internal data class BgStats(
    val category: BgCategory,
    val meanLightness: Float,
    val dominantColor: Int,
    val uniformRatio: Float,
    val lightnessRange: Float,
)

internal data class FgStats(
    val coverage: Float,
    val borderOpaqueRatio: Float,
    val whiteRatio: Float,
    val darkNeutralRatio: Float,
    val darkChromaticRatio: Float,
    val neutralRatio: Float,
    val colorfulRatio: Float,
    val meanValue: Float,
    val meanLightness: Float,
    val meanColor: Int,
    val centroidOffset: Float,
    val borderUniformLight: Boolean,
    val borderAvgColor: Int,
    val borderIsDark: Boolean,
)

/**
 * Reusable per-thread BFS scratch buffers to minimize GC churn during full icon-cache rebuilds.
 */
internal class DarkIconScratch {
    var queue = IntArray(0)
        private set
    var flags = ByteArray(0)
        private set

    fun acquireFlags(size: Int): ByteArray {
        if (flags.size < size) {
            flags = ByteArray(size)
        } else {
            flags.fill(0, 0, size)
        }
        return flags
    }

    fun acquireQueue(size: Int): IntArray {
        if (queue.size < size) {
            queue = IntArray(size)
        }
        return queue
    }

    companion object {
        private val local = ThreadLocal.withInitial { DarkIconScratch() }

        fun current(): DarkIconScratch = local.get()!!
    }
}

internal object DarkIconPixelUtils {

    const val ANALYSIS_SIZE = 72
    const val MIN_RENDER_SIZE = 162
    const val MAX_RENDER_SIZE = 324

    // Color classification thresholds.
    const val NEUTRAL_CHROMA_MAX = 0.16f
    const val COLORFUL_CHROMA_MIN = 0.22f
    const val WHITE_LIGHTNESS_MIN = 0.78f
    const val DARK_NEUTRAL_LIGHTNESS_MAX = 0.30f

    // Plate geometry thresholds (0.75 * 0.75 = 0.5625 covers 54/72 asset-studio plates).
    const val PLATE_COVERAGE_MIN = 0.52f
    const val PLATE_BBOX_MIN = 0.72f
    const val PLATE_FILL_RATIO_MIN = 0.82f

    fun isDarkTone(meanValue: Float, meanLightness: Float): Boolean = meanValue < 0.22f || (meanValue < 0.27f && meanLightness < 0.23f)

    fun computeRenderSize(iconDpi: Int): Int {
        val dpi = if (iconDpi > 0) iconDpi else 320
        val raw = (108f * dpi / 160f).roundToInt()
        val aligned = ((raw + 5) / 6) * 6
        return aligned.coerceIn(MIN_RENDER_SIZE, MAX_RENDER_SIZE)
    }

    /**
     * Transfers ownership of [bitmap] to the returned value when [block] succeeds and recycles
     * [bitmap] automatically if [block] returns `null` or throws an exception.
     */
    inline fun <T> withOwnedBitmap(bitmap: Bitmap, block: (Bitmap) -> T?): T? {
        var transferred = false
        return try {
            val result = block(bitmap)
            transferred = result != null
            result
        } finally {
            if (!transferred && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    /** Renders the visible 72/108 inner viewport of an adaptive layer onto a [size]x[size] bitmap. */
    fun renderAdaptiveVisibleViewport(drawable: Drawable, size: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val inset = size / 4
        val oldBounds = Rect(drawable.bounds)
        try {
            drawable.setBounds(-inset, -inset, size + inset, size + inset)
            drawable.draw(canvas)
        } finally {
            drawable.bounds = oldBounds
        }
        return bitmap
    }

    fun renderDrawableToSquare(drawable: Drawable, size: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val oldBounds = Rect(drawable.bounds)
        try {
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
        } finally {
            drawable.bounds = oldBounds
        }
        return bitmap
    }

    /**
     * Renders [drawable] centered inside a [size]x[size] transparent bitmap while preserving its
     * intrinsic aspect ratio (so wide or tall legacy icons are never stretched).
     */
    fun renderDrawableFittedInSquare(drawable: Drawable, size: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val intrinsicW = drawable.intrinsicWidth
        val intrinsicH = drawable.intrinsicHeight
        var drawW = size
        var drawH = size
        if (intrinsicW > 0 && intrinsicH > 0 && intrinsicW != intrinsicH) {
            if (intrinsicW > intrinsicH) {
                drawH = (size.toFloat() * intrinsicH / intrinsicW).roundToInt().coerceIn(1, size)
            } else {
                drawW = (size.toFloat() * intrinsicW / intrinsicH).roundToInt().coerceIn(1, size)
            }
        }
        val left = (size - drawW) / 2
        val top = (size - drawH) / 2
        val oldBounds = Rect(drawable.bounds)
        try {
            drawable.setBounds(left, top, left + drawW, top + drawH)
            drawable.draw(canvas)
        } finally {
            drawable.bounds = oldBounds
        }
        return bitmap
    }

    fun analyzeBackground(bitmap: Bitmap): BgStats {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        var count = 0
        var sumV = 0f
        var sumL = 0f
        var minL = 1f
        var maxL = 0f
        var sumChroma = 0f

        var sumR = 0L
        var sumG = 0L
        var sumB = 0L

        var chromCount = 0
        var chromR = 0L
        var chromG = 0L
        var chromB = 0L

        for (p in pixels) {
            if (Color.alpha(p) < 128) continue
            val r = Color.red(p)
            val g = Color.green(p)
            val b = Color.blue(p)
            val maxC = max(r, max(g, b))
            val minC = min(r, min(g, b))
            val chroma = (maxC - minC) / 255f
            val l = (maxC + minC) / 510f

            count++
            sumV += maxC / 255f
            sumL += l
            if (l < minL) minL = l
            if (l > maxL) maxL = l
            sumChroma += chroma
            sumR += r
            sumG += g
            sumB += b

            if (chroma >= NEUTRAL_CHROMA_MAX) {
                chromCount++
                chromR += r
                chromG += g
                chromB += b
            }
        }

        if (count == 0) {
            return BgStats(
                category = BgCategory.NEUTRAL_LIGHT,
                meanLightness = 1f,
                dominantColor = Color.WHITE,
                uniformRatio = 1f,
                lightnessRange = 0f,
            )
        }

        val meanV = sumV / count
        val meanL = sumL / count
        val meanChroma = sumChroma / count
        val dominantColor = if (chromCount > count / 10) {
            Color.rgb((chromR / chromCount).toInt(), (chromG / chromCount).toInt(), (chromB / chromCount).toInt())
        } else {
            Color.rgb((sumR / count).toInt(), (sumG / count).toInt(), (sumB / count).toInt())
        }

        val dr = Color.red(dominantColor)
        val dg = Color.green(dominantColor)
        val db = Color.blue(dominantColor)
        var uniformCount = 0
        for (p in pixels) {
            if (Color.alpha(p) >= 128 && manhattanRgb(p, dr, dg, db) <= 36) {
                uniformCount++
            }
        }
        val uniformRatio = uniformCount.toFloat() / count.toFloat()

        val category = when {
            isDarkTone(meanV, meanL) -> BgCategory.ALREADY_DARK
            meanL >= 0.76f && meanChroma <= 0.20f -> BgCategory.NEUTRAL_LIGHT
            meanChroma < 0.12f -> BgCategory.NEUTRAL_GRAY
            else -> BgCategory.BRAND_COLOR
        }

        return BgStats(
            category = category,
            meanLightness = meanL,
            dominantColor = dominantColor,
            uniformRatio = uniformRatio,
            lightnessRange = (maxL - minL).coerceAtLeast(0f),
        )
    }

    fun analyzeForeground(bitmap: Bitmap): FgStats {
        val w = bitmap.width
        val h = bitmap.height
        val total = w * h
        val pixels = IntArray(total)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        var opaqueCount = 0
        var whiteCount = 0
        var darkNeutralCount = 0
        var darkChromaticCount = 0
        var neutralCount = 0
        var colorfulCount = 0
        var sumV = 0f
        var sumL = 0f
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var sumX = 0.0
        var sumY = 0.0

        var borderTotal = 0
        var borderOpaque = 0
        var borderSumR = 0L
        var borderSumG = 0L
        var borderSumB = 0L
        var borderSumV = 0f
        var borderSumL = 0f
        var borderSumChroma = 0f

        for (y in 0 until h) {
            val row = y * w
            val isBorderY = y < 2 || y >= h - 2
            for (x in 0 until w) {
                val p = pixels[row + x]
                val a = Color.alpha(p)
                val isBorder = isBorderY || x < 2 || x >= w - 2

                if (isBorder) {
                    borderTotal++
                    if (a >= 200) {
                        val r = Color.red(p)
                        val g = Color.green(p)
                        val b = Color.blue(p)
                        val maxC = max(r, max(g, b))
                        val minC = min(r, min(g, b))
                        borderOpaque++
                        borderSumR += r
                        borderSumG += g
                        borderSumB += b
                        borderSumV += maxC / 255f
                        borderSumL += (maxC + minC) / 510f
                        borderSumChroma += (maxC - minC) / 255f
                    }
                }

                if (a < 48) continue
                opaqueCount++
                sumX += x
                sumY += y

                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val v = maxC / 255f
                val l = (maxC + minC) / 510f
                val chroma = (maxC - minC) / 255f

                sumV += v
                sumL += l
                sumR += r
                sumG += g
                sumB += b

                if (chroma <= NEUTRAL_CHROMA_MAX) {
                    neutralCount++
                    if (l >= WHITE_LIGHTNESS_MIN) whiteCount++
                    if (l <= DARK_NEUTRAL_LIGHTNESS_MAX) darkNeutralCount++
                } else {
                    if (v < 0.36f && l < 0.25f) darkChromaticCount++
                    if (chroma >= COLORFUL_CHROMA_MIN) colorfulCount++
                }
            }
        }

        val borderAvgColor = if (borderOpaque > 0) {
            Color.rgb(
                (borderSumR / borderOpaque).toInt(),
                (borderSumG / borderOpaque).toInt(),
                (borderSumB / borderOpaque).toInt(),
            )
        } else {
            Color.TRANSPARENT
        }

        var borderUniformLight = false
        var borderIsDark = false
        if (borderOpaque > 0) {
            val bMeanV = borderSumV / borderOpaque
            val bMeanL = borderSumL / borderOpaque
            val bMeanChroma = borderSumChroma / borderOpaque
            borderIsDark = isDarkTone(bMeanV, bMeanL)

            if (bMeanL >= 0.82f && bMeanChroma <= 0.14f) {
                val br = Color.red(borderAvgColor)
                val bg = Color.green(borderAvgColor)
                val bb = Color.blue(borderAvgColor)
                var closeCount = 0
                for (y in 0 until h) {
                    val row = y * w
                    val isBorderY = y < 2 || y >= h - 2
                    for (x in 0 until w) {
                        if (!isBorderY && x >= 2 && x < w - 2) continue
                        val p = pixels[row + x]
                        if (Color.alpha(p) >= 200 && manhattanRgb(p, br, bg, bb) <= 36) {
                            closeCount++
                        }
                    }
                }
                borderUniformLight = closeCount.toFloat() / borderOpaque.toFloat() >= 0.90f
            }
        }

        val denom = opaqueCount.coerceAtLeast(1).toFloat()
        val meanColor = if (opaqueCount > 0) {
            Color.rgb(
                (sumR / opaqueCount).toInt(),
                (sumG / opaqueCount).toInt(),
                (sumB / opaqueCount).toInt(),
            )
        } else {
            Color.TRANSPARENT
        }
        val centroidOffset = if (opaqueCount > 0 && w > 0 && h > 0) {
            val cx = (sumX / opaqueCount) / w.toDouble()
            val cy = (sumY / opaqueCount) / h.toDouble()
            hypot(cx - 0.5, cy - 0.5).toFloat()
        } else {
            0f
        }
        return FgStats(
            coverage = opaqueCount.toFloat() / total.toFloat(),
            borderOpaqueRatio = if (borderTotal > 0) borderOpaque.toFloat() / borderTotal.toFloat() else 0f,
            whiteRatio = whiteCount / denom,
            darkNeutralRatio = darkNeutralCount / denom,
            darkChromaticRatio = darkChromaticCount / denom,
            neutralRatio = neutralCount / denom,
            colorfulRatio = colorfulCount / denom,
            meanValue = sumV / denom,
            meanLightness = sumL / denom,
            meanColor = meanColor,
            centroidOffset = centroidOffset,
            borderUniformLight = borderUniformLight,
            borderAvgColor = borderAvgColor,
            borderIsDark = borderIsDark,
        )
    }

    /**
     * Fast 72x72 pre-screen to avoid full-resolution rasterization when a high-coverage
     * foreground is clearly not a baked-in uniform/gradient plate.
     */
    fun isPlateCandidate(analysisBitmap: Bitmap): Boolean {
        val w = analysisBitmap.width
        val h = analysisBitmap.height
        val total = w * h
        val pixels = IntArray(total)
        analysisBitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        var opaqueCount = 0
        var minX = w - 1
        var maxX = 0
        var minY = h - 1
        var maxY = 0
        var perimCount = 0
        var perimLight = 0
        var perimChrom = 0
        var chromSin = 0.0
        var chromCos = 0.0
        val hsl = FloatArray(3)

        for (y in 0 until h) {
            val row = y * w
            val onEdgeY = y <= 1 || y >= h - 2
            for (x in 0 until w) {
                val idx = row + x
                val p = pixels[idx]
                val a = Color.alpha(p)
                if (a < 48) continue
                opaqueCount++
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                if (a < 200) continue

                val onEdge = onEdgeY || x <= 1 || x >= w - 2 ||
                    Color.alpha(pixels[idx - 1]) < 32 ||
                    Color.alpha(pixels[idx + 1]) < 32 ||
                    Color.alpha(pixels[idx - w]) < 32 ||
                    Color.alpha(pixels[idx + w]) < 32
                if (!onEdge) continue

                perimCount++
                val l = pixelLightness(p)
                val v = pixelValue(p)
                val chroma = pixelChroma(p)
                if (l >= 0.78f && chroma <= 0.16f) {
                    perimLight++
                } else if (chroma >= 0.14f && v >= 0.26f) {
                    perimChrom++
                    ColorUtils.colorToHSL(p, hsl)
                    val rad = Math.toRadians(hsl[0].toDouble())
                    chromSin += sin(rad)
                    chromCos += cos(rad)
                }
            }
        }

        if (opaqueCount == 0 || perimCount < 12) return false
        val coverage = opaqueCount.toFloat() / total.toFloat()
        val bboxW = maxX - minX + 1
        val bboxH = maxY - minY + 1
        val fillRatio = opaqueCount.toFloat() / (bboxW * bboxH).coerceAtLeast(1).toFloat()
        if (
            coverage < PLATE_COVERAGE_MIN - 0.03f ||
            bboxW < w * (PLATE_BBOX_MIN - 0.04f) ||
            bboxH < h * (PLATE_BBOX_MIN - 0.04f) ||
            (coverage < 0.75f && fillRatio < PLATE_FILL_RATIO_MIN - 0.04f)
        ) {
            return false
        }

        if (perimLight.toFloat() / perimCount.toFloat() >= 0.58f) return true
        if (perimChrom.toFloat() / perimCount.toFloat() >= 0.62f) {
            // Confirm perimeter hues are reasonably coherent (vector mean length >= 0.60).
            val meanLen = hypot(chromSin, chromCos) / perimChrom.toDouble()
            return meanLen >= 0.60
        }
        return false
    }

    /** Softens 1px boundary pixels adjacent to removed exterior background pixels. */
    fun featherBoundaryFringe(
        pixels: IntArray,
        flags: ByteArray,
        removedBit: Int,
        size: Int,
        refR: Int,
        refG: Int,
        refB: Int,
    ) {
        for (y in 0 until size) {
            val rowOffset = y * size
            for (x in 0 until size) {
                val idx = rowOffset + x
                if ((flags[idx].toInt() and removedBit) != 0) continue
                val p = pixels[idx]
                val a = Color.alpha(p)
                if (a < 16) continue
                val touchesRemoved = (x > 0 && (flags[idx - 1].toInt() and removedBit) != 0) ||
                    (x + 1 < size && (flags[idx + 1].toInt() and removedBit) != 0) ||
                    (y > 0 && (flags[idx - size].toInt() and removedBit) != 0) ||
                    (y + 1 < size && (flags[idx + size].toInt() and removedBit) != 0)
                if (touchesRemoved) {
                    val dist = manhattanRgb(p, refR, refG, refB)
                    if (dist < 110) {
                        val factor = ((dist - 24f) / 86f).coerceIn(0f, 1f)
                        val newAlpha = (a * factor).roundToInt().coerceIn(0, 255)
                        pixels[idx] = Color.argb(newAlpha, Color.red(p), Color.green(p), Color.blue(p))
                    }
                }
            }
        }
    }

    /** Maps a neutral foreground pixel onto [brandColor], preserving shading and contrast. */
    fun shadeNeutralGlyphPixel(
        brandColor: Int,
        fgLightness: Float,
        isDarkGlyphOnly: Boolean,
        isMixedLightAndDark: Boolean,
    ): Int = when {
        isDarkGlyphOnly -> {
            val shade = (1.0f - fgLightness * 0.25f).coerceIn(0.75f, 1.0f)
            scaleRgb(brandColor, shade)
        }

        isMixedLightAndDark -> {
            if (fgLightness >= 0.50f) {
                val shade = (0.78f + 0.22f * fgLightness).coerceIn(0.78f, 1.0f)
                scaleRgb(brandColor, shade)
            } else {
                0xFF141416.toInt()
            }
        }

        else -> {
            if (fgLightness >= 0.42f) {
                val shade = (0.62f + 0.38f * fgLightness).coerceIn(0.62f, 1.0f)
                scaleRgb(brandColor, shade)
            } else {
                // Deeper brand tone keeps dark accent badges overlapping a white glyph legible.
                scaleRgb(brandColor, 0.46f)
            }
        }
    }

    /** Lifts a dark-neutral pixel to crisp off-white while preserving its alpha. */
    fun liftDarkNeutralPixel(alpha: Int, lightness: Float): Int {
        val lifted = ((0.94f - lightness * 0.42f) * 255f).roundToInt().coerceIn(170, 244)
        return Color.argb(alpha, lifted, lifted, (lifted + 2).coerceAtMost(246))
    }

    fun boostBrandColorForDarkPlate(color: Int, scratchHsl: FloatArray = FloatArray(3)): Int {
        ColorUtils.colorToHSL(color, scratchHsl)
        val h = scratchHsl[0]
        var s = scratchHsl[1]
        var l = scratchHsl[2]

        // Hue-aware perceptual minimum lightness: blues/purples appear darker than greens/yellows
        // at equal HSL lightness, so lift them slightly higher against the charcoal plate.
        val minL = when {
            h in 205f..275f -> 0.58f
            h >= 330f || h <= 25f -> 0.54f
            else -> 0.48f
        }
        val maxL = 0.78f

        val originalL = l
        if (l < minL) {
            l = minL + (l / minL) * 0.05f
        } else if (l > maxL) {
            l = maxL
        }

        if (s > 0.15f) {
            val liftedBy = l - originalL
            s = if (liftedBy > 0.15f) {
                s.coerceIn(0.60f, 0.85f)
            } else {
                max(s, min(s * 1.12f, 0.92f))
            }
        }

        scratchHsl[0] = h
        scratchHsl[1] = s.coerceIn(0f, 1f)
        scratchHsl[2] = l.coerceIn(0f, 1f)
        return ColorUtils.HSLToColor(scratchHsl)
    }

    fun pixelChroma(color: Int): Float {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        return (max(r, max(g, b)) - min(r, min(g, b))) / 255f
    }

    fun pixelValue(color: Int): Float {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        return max(r, max(g, b)) / 255f
    }

    fun pixelLightness(color: Int): Float {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        return (max(r, max(g, b)) + min(r, min(g, b))) / 510f
    }

    fun manhattanRgb(color: Int, r: Int, g: Int, b: Int): Int = abs(Color.red(color) - r) + abs(Color.green(color) - g) + abs(Color.blue(color) - b)

    fun scaleRgb(color: Int, factor: Float): Int {
        val r = (Color.red(color) * factor).roundToInt().coerceIn(0, 255)
        val g = (Color.green(color) * factor).roundToInt().coerceIn(0, 255)
        val b = (Color.blue(color) * factor).roundToInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    fun colorHueDistance(c1: Int, c2: Int, scratch: FloatArray): Float {
        ColorUtils.colorToHSL(c1, scratch)
        val h1 = scratch[0]
        ColorUtils.colorToHSL(c2, scratch)
        val h2 = scratch[0]
        return hueAngleDistance(h1, h2)
    }

    fun hueAngleDistance(h1: Float, h2: Float): Float {
        val diff = abs(h1 - h2)
        return min(diff, 360f - diff)
    }
}
