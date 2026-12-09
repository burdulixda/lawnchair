package app.lawnchair.icons

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.util.Log
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Transforms Android adaptive (and optionally legacy) icons into iOS-style dark-mode icons
 * while preserving each app's brand colors and identity.
 *
 * Strategy:
 * 1. Already-dark background -> left untouched.
 * 2. Neutral light/gray background -> replaced with dark charcoal gradient plate; foreground
 *    brand colors are kept, while exposed dark-neutral foreground shapes (e.g. black logos/text)
 *    are lightened for contrast.
 * 3. Colored brand background + neutral foreground -> replaced with dark charcoal gradient plate,
 *    projecting the original background's brand colors/gradients onto the foreground glyph
 *    (brightened for dark-plate legibility).
 * 4. Colored brand background + colorful foreground -> replaced with a deeply darkened, subtly
 *    brand-tinted plate (or neutral dark charcoal for pale pastel backgrounds), keeping the
 *    colorful foreground intact.
 */
object DarkAdaptiveIconTransformer {

    private const val TAG = "DarkAdaptiveIcon"
    private const val ANALYSIS_SIZE = 72
    private const val MIN_RENDER_SIZE = 162
    private const val MAX_RENDER_SIZE = 324
    private const val LEGACY_VISIBLE_RATIO = 0.56f

    private enum class BgCategory {
        ALREADY_DARK,
        NEUTRAL_LIGHT,
        NEUTRAL_GRAY,
        BRAND_COLOR,
    }

    private data class BgStats(
        val category: BgCategory,
        val meanValue: Float,
        val meanLightness: Float,
        val meanChroma: Float,
        val dominantColor: Int,
        val uniformRatio: Float,
        val lightnessRange: Float,
    )

    private data class FgStats(
        val coverage: Float,
        val borderOpaqueRatio: Float,
        val whiteRatio: Float,
        val darkNeutralRatio: Float,
        val darkChromaticRatio: Float,
        val neutralRatio: Float,
        val colorfulRatio: Float,
        val meanValue: Float,
        val meanLightness: Float,
        val meanChroma: Float,
        val meanColor: Int,
        val centroidOffset: Float,
        val borderUniformLight: Boolean,
        val borderMedianColor: Int,
        val borderIsDark: Boolean,
    )

    fun transform(
        context: Context,
        drawable: Drawable,
        iconDpi: Int,
        wrapLegacy: Boolean,
    ): Drawable {
        return try {
            when (drawable) {
                is AdaptiveIconDrawable -> transformAdaptiveIcon(context, drawable, iconDpi)

                else -> if (wrapLegacy) {
                    transformLegacyIcon(context, drawable, iconDpi)
                } else {
                    drawable
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to transform icon into dark variant", t)
            drawable
        }
    }

    /**
     * Darkens a clock adaptive icon while preserving its [LayerDrawable] foreground so
     * [com.android.launcher3.icons.ClockDrawableWrapper] continues animating live clock hands.
     */
    fun transformClockAdaptiveIcon(
        context: Context,
        drawable: Drawable,
        iconDpi: Int,
    ): Drawable {
        return try {
            val adaptive = drawable as? AdaptiveIconDrawable ?: return drawable
            val bg = adaptive.background ?: return drawable
            val fg = adaptive.foreground ?: return drawable

            val bgBitmap = renderAdaptiveVisibleViewport(bg, ANALYSIS_SIZE)
            val bgStats: BgStats
            val bgFgStats: FgStats
            try {
                bgStats = analyzeBackground(bgBitmap)
                bgFgStats = analyzeForeground(bgBitmap)
            } finally {
                bgBitmap.recycle()
            }

            if (bgStats.category == BgCategory.ALREADY_DARK) {
                return drawable
            }

            val darkBg = if (bgFgStats.borderUniformLight && bgFgStats.whiteRatio >= 0.25f && bgFgStats.colorfulRatio >= 0.15f) {
                // Clock icons like Google Clock draw a colored circular clock dial on a white
                // background layer. Replace the white exterior with our dark charcoal gradient
                // and darken the dial itself so the clock face stays clearly visible.
                createDarkClockFaceBackground(
                    context = context,
                    bg = bg,
                    borderColor = bgFgStats.borderMedianColor,
                    renderSize = computeRenderSize(iconDpi),
                ) ?: DarkIconPlateDrawable()
            } else if (bgStats.category == BgCategory.BRAND_COLOR && bgStats.meanLightness < 0.72f) {
                createTintedDarkPlate(bgStats.dominantColor)
            } else {
                DarkIconPlateDrawable()
            }

            val darkFg = fg.mutate()
            if (darkFg is LayerDrawable) {
                adjustDarkClockLayers(darkFg)
            }

            val mono = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                adaptive.monochrome
            } else {
                null
            }
            CustomAdaptiveIconDrawable(darkBg, darkFg, mono)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to transform clock icon", t)
            drawable
        }
    }

    private fun createDarkClockFaceBackground(
        context: Context,
        bg: Drawable,
        borderColor: Int,
        renderSize: Int,
    ): Drawable? {
        val bitmap = renderDrawableToSquare(bg, renderSize)
        val pixels = IntArray(renderSize * renderSize)
        bitmap.getPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)

        val inset = renderSize / 6
        val stripped = stripUniformLightBorder(pixels, renderSize, borderColor, inset)
        if (!stripped) {
            bitmap.recycle()
            return null
        }

        val topR = Color.red(DarkIconPlateDrawable.DEFAULT_TOP_COLOR)
        val topG = Color.green(DarkIconPlateDrawable.DEFAULT_TOP_COLOR)
        val topB = Color.blue(DarkIconPlateDrawable.DEFAULT_TOP_COLOR)
        val botR = Color.red(DarkIconPlateDrawable.DEFAULT_BOTTOM_COLOR)
        val botG = Color.green(DarkIconPlateDrawable.DEFAULT_BOTTOM_COLOR)
        val botB = Color.blue(DarkIconPlateDrawable.DEFAULT_BOTTOM_COLOR)
        val vpSpan = (renderSize - 2 * inset).coerceAtLeast(1).toFloat()
        val hsl = FloatArray(3)

        for (y in 0 until renderSize) {
            val t = ((y - inset) / vpSpan).coerceIn(0f, 1f)
            val plateR = (topR + (botR - topR) * t).roundToInt()
            val plateG = (topG + (botG - topG) * t).roundToInt()
            val plateB = (topB + (botB - topB) * t).roundToInt()
            val rowOffset = y * renderSize
            for (x in 0 until renderSize) {
                val idx = rowOffset + x
                val p = pixels[idx]
                val a = Color.alpha(p)
                if (a == 0) {
                    pixels[idx] = Color.rgb(plateR, plateG, plateB)
                    continue
                }
                ColorUtils.colorToHSL(p, hsl)
                // Darken the circular clock dial while keeping its subtle brand tint.
                val dialL = (0.20f + hsl[2] * 0.14f).coerceIn(0.20f, 0.34f)
                val dialS = min(hsl[1] * 0.55f, 0.45f)
                hsl[1] = dialS
                hsl[2] = dialL
                val dialRgb = ColorUtils.HSLToColor(hsl)
                if (a >= 250) {
                    pixels[idx] = dialRgb
                } else {
                    val af = a / 255f
                    val outR = (Color.red(dialRgb) * af + plateR * (1f - af)).roundToInt().coerceIn(0, 255)
                    val outG = (Color.green(dialRgb) * af + plateG * (1f - af)).roundToInt().coerceIn(0, 255)
                    val outB = (Color.blue(dialRgb) * af + plateB * (1f - af)).roundToInt().coerceIn(0, 255)
                    pixels[idx] = Color.rgb(outR, outG, outB)
                }
            }
        }

        bitmap.setPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)
        return BitmapDrawable(context.resources, bitmap)
    }

    private fun adjustDarkClockLayers(layerDrawable: LayerDrawable) {
        val count = layerDrawable.numberOfLayers
        for (i in 0 until count) {
            val child = layerDrawable.getDrawable(i) ?: continue
            val bitmap = renderAdaptiveVisibleViewport(child, ANALYSIS_SIZE)
            val stats = try {
                analyzeForeground(bitmap)
            } finally {
                bitmap.recycle()
            }
            if (stats.coverage < 0.002f) continue
            if (stats.darkNeutralRatio >= 0.65f && stats.colorfulRatio < 0.15f) {
                // Invert dark neutral clock hands/ticks to crisp off-white while preserving alpha.
                val invertMatrix = ColorMatrix(
                    floatArrayOf(
                        -0.85f, 0f, 0f, 0f, 238f,
                        0f, -0.85f, 0f, 0f, 238f,
                        0f, 0f, -0.85f, 0f, 238f,
                        0f, 0f, 0f, 1f, 0f,
                    ),
                )
                child.mutate().colorFilter = ColorMatrixColorFilter(invertMatrix)
            } else if (stats.meanValue < 0.44f && stats.meanLightness < 0.36f) {
                // Dark chromatic clock hands (e.g. Google Clock's deep navy hour hand #191F4E):
                // lift into a bright legible version of the same brand hue.
                val lifted = boostBrandColorForDarkPlate(stats.meanColor)
                child.mutate().colorFilter = PorterDuffColorFilter(lifted, PorterDuff.Mode.SRC_IN)
            }
        }
    }

    private fun transformAdaptiveIcon(
        context: Context,
        adaptive: AdaptiveIconDrawable,
        iconDpi: Int,
    ): Drawable {
        val bg = adaptive.background
        val fg = adaptive.foreground
        if (bg == null && fg == null) return adaptive

        val mono = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            adaptive.monochrome
        } else {
            null
        }

        val bgBitmap = bg?.let { renderAdaptiveVisibleViewport(it, ANALYSIS_SIZE) }
        val fgBitmap = fg?.let { renderAdaptiveVisibleViewport(it, ANALYSIS_SIZE) }

        val bgStats: BgStats?
        val fgStats: FgStats?
        try {
            bgStats = bgBitmap?.let { analyzeBackground(it) }
            fgStats = fgBitmap?.let { analyzeForeground(it) }
        } finally {
            bgBitmap?.recycle()
            fgBitmap?.recycle()
        }

        // If foreground is missing, only darken non-dark neutral backgrounds.
        if (fg == null || fgStats == null || fgStats.coverage < 0.005f) {
            if (bgStats != null && (bgStats.category == BgCategory.NEUTRAL_LIGHT || bgStats.category == BgCategory.NEUTRAL_GRAY)) {
                return CustomAdaptiveIconDrawable(DarkIconPlateDrawable(), fg, mono)
            }
            return adaptive
        }

        val renderSize = computeRenderSize(iconDpi)

        // Inverted dark stencil or full-bleed dark foreground (outer viewport border is already
        // opaque and dark, e.g. a black mask with a colored logo cut out through the middle).
        if (fgStats.borderOpaqueRatio >= 0.85f && fgStats.borderIsDark) {
            return adaptive
        }

        // Full-bleed opaque foreground (app baked both background and logo into foreground layer).
        if (fgStats.coverage >= 0.90f && fgStats.borderOpaqueRatio >= 0.85f) {
            val extracted = extractBakedInPlate(
                context = context,
                drawable = fg,
                renderSize = renderSize,
                inset = renderSize / 6,
                bgDominantColor = bgStats?.dominantColor,
            )
            if (extracted != null) {
                return CustomAdaptiveIconDrawable(DarkIconPlateDrawable(), extracted, mono)
            }
            return adaptive
        }

        val effectiveBgStats = bgStats ?: BgStats(
            category = BgCategory.NEUTRAL_LIGHT,
            meanValue = 1f,
            meanLightness = 1f,
            meanChroma = 0f,
            dominantColor = Color.WHITE,
            uniformRatio = 1f,
            lightnessRange = 0f,
        )

        return when (effectiveBgStats.category) {
            BgCategory.ALREADY_DARK -> adaptive

            BgCategory.NEUTRAL_LIGHT, BgCategory.NEUTRAL_GRAY -> {
                val darkPlate = DarkIconPlateDrawable()
                // Also catch adaptive icons with a neutral/white background whose foreground
                // bakes in a large square plate (including standard 54/72 = 0.75 asset-studio boxes).
                if (fgStats.coverage >= 0.52f) {
                    val extracted = extractBakedInPlate(
                        context = context,
                        drawable = fg,
                        renderSize = renderSize,
                        inset = renderSize / 6,
                        bgDominantColor = effectiveBgStats.dominantColor,
                    )
                    if (extracted != null) {
                        return CustomAdaptiveIconDrawable(darkPlate, extracted, mono)
                    }
                }
                val adjustedFg = adjustForegroundForDarkPlate(
                    context = context,
                    fg = fg,
                    fgStats = fgStats,
                    renderSize = renderSize,
                )
                CustomAdaptiveIconDrawable(darkPlate, adjustedFg, mono)
            }

            BgCategory.BRAND_COLOR -> {
                val isNeutralGlyph = fgStats.neutralRatio >= 0.78f && fgStats.colorfulRatio < 0.15f
                val hasStructuredBgWithOffsetAccent = isNeutralGlyph &&
                    bg != null &&
                    fgStats.coverage < 0.28f &&
                    fgStats.centroidOffset >= 0.14f &&
                    effectiveBgStats.uniformRatio < 0.72f &&
                    effectiveBgStats.lightnessRange >= 0.16f
                if (hasStructuredBgWithOffsetAccent && bg != null) {
                    // Icons that draw multi-tone structural art (e.g. a two-tone folder) on the
                    // background layer with a small off-center emblem in the foreground: darken
                    // the background layer directly so the silhouette detail is preserved.
                    val darkenedBg = createDarkenedStructuredBackground(
                        context = context,
                        bg = bg,
                        renderSize = renderSize,
                    )
                    CustomAdaptiveIconDrawable(darkenedBg, fg, mono)
                } else if (isNeutralGlyph && bg != null) {
                    val projectedFg = projectBackgroundOntoNeutralGlyph(
                        context = context,
                        bg = bg,
                        fg = fg,
                        fgStats = fgStats,
                        dominantBgColor = effectiveBgStats.dominantColor,
                        renderSize = renderSize,
                    )
                    CustomAdaptiveIconDrawable(DarkIconPlateDrawable(), projectedFg, mono)
                } else {
                    if (fgStats.coverage >= 0.52f) {
                        val extracted = extractBakedInPlate(
                            context = context,
                            drawable = fg,
                            renderSize = renderSize,
                            inset = renderSize / 6,
                            bgDominantColor = effectiveBgStats.dominantColor,
                        )
                        if (extracted != null) {
                            return CustomAdaptiveIconDrawable(
                                DarkIconPlateDrawable(),
                                extracted,
                                mono,
                            )
                        }
                    }

                    val plate = if (effectiveBgStats.meanLightness >= 0.72f) {
                        DarkIconPlateDrawable()
                    } else {
                        createTintedDarkPlate(effectiveBgStats.dominantColor)
                    }
                    val adjustedFg = adjustForegroundForDarkPlate(
                        context = context,
                        fg = fg,
                        fgStats = fgStats,
                        renderSize = renderSize,
                    )
                    CustomAdaptiveIconDrawable(plate, adjustedFg, mono)
                }
            }
        }
    }

    private fun transformLegacyIcon(
        context: Context,
        drawable: Drawable,
        iconDpi: Int,
    ): Drawable {
        val analysis = renderDrawableToSquare(drawable, ANALYSIS_SIZE)
        val stats = try {
            analyzeForeground(analysis)
        } finally {
            analysis.recycle()
        }

        if (stats.coverage < 0.01f) return drawable

        val renderSize = computeRenderSize(iconDpi)
        val innerSize = (renderSize * LEGACY_VISIBLE_RATIO).roundToInt().coerceAtLeast(64)

        // Already-dark legacy icon: wrap on dark plate so Lawnchair won't add a white backdrop.
        if (stats.coverage >= 0.80f && stats.borderIsDark) {
            return CustomAdaptiveIconDrawable(
                DarkIconPlateDrawable(),
                createCenteredInsetDrawable(drawable, LEGACY_VISIBLE_RATIO),
            )
        }

        // Legacy icon with baked-in white or solid/gradient colored square plate.
        if (stats.coverage >= 0.52f) {
            val extracted = extractBakedInPlate(
                context = context,
                drawable = drawable,
                renderSize = innerSize,
                inset = 0,
                bgDominantColor = null,
            )
            if (extracted != null) {
                val fgDrawable = createCenteredInsetDrawable(extracted, LEGACY_VISIBLE_RATIO)
                return CustomAdaptiveIconDrawable(DarkIconPlateDrawable(), fgDrawable)
            }
        }

        // Transparent-surround legacy icon: lighten dark-neutral shapes if needed and place on dark plate.
        val needsForegroundAdjustment = stats.darkNeutralRatio >= 0.02f || stats.darkChromaticRatio >= 0.03f
        val fgDrawable = if (needsForegroundAdjustment) {
            val bitmap = renderDrawableToSquare(drawable, innerSize)
            val pixels = IntArray(innerSize * innerSize)
            bitmap.getPixels(pixels, 0, innerSize, 0, 0, innerSize, innerSize)
            val modified = lightenExposedDarkPixels(
                pixels = pixels,
                size = innerSize,
                forceAllDarkNeutral = stats.darkNeutralRatio >= 0.70f && stats.colorfulRatio < 0.12f,
            )
            if (modified) {
                bitmap.setPixels(pixels, 0, innerSize, 0, 0, innerSize, innerSize)
                createCenteredInsetDrawable(
                    BitmapDrawable(context.resources, bitmap),
                    LEGACY_VISIBLE_RATIO,
                )
            } else {
                bitmap.recycle()
                createCenteredInsetDrawable(drawable, LEGACY_VISIBLE_RATIO)
            }
        } else {
            createCenteredInsetDrawable(drawable, LEGACY_VISIBLE_RATIO)
        }

        return CustomAdaptiveIconDrawable(DarkIconPlateDrawable(), fgDrawable)
    }

    private fun createCenteredInsetDrawable(drawable: Drawable, scale: Float): Drawable {
        val h = drawable.intrinsicHeight.toFloat()
        val w = drawable.intrinsicWidth.toFloat()
        var scaleX = scale
        var scaleY = scale
        if (h > w && w > 0f) {
            scaleX *= w / h
        } else if (w > h && h > 0f) {
            scaleY *= h / w
        }
        val insetX = ((1f - scaleX) / 2f).coerceIn(0f, 0.45f)
        val insetY = ((1f - scaleY) / 2f).coerceIn(0f, 0.45f)
        return InsetDrawable(drawable, insetX, insetY, insetX, insetY)
    }

    /**
     * Keeps the original vector/drawable foreground untouched when it already has good contrast on
     * a dark plate, or rasterizes and lightens exposed dark-neutral / ultra-dark foreground regions.
     */
    private fun adjustForegroundForDarkPlate(
        context: Context,
        fg: Drawable,
        fgStats: FgStats,
        renderSize: Int,
    ): Drawable {
        val forceAllDark = fgStats.darkNeutralRatio >= 0.70f && fgStats.colorfulRatio < 0.12f
        val hasPotentialDarkShapes =
            forceAllDark || fgStats.darkNeutralRatio >= 0.015f || fgStats.darkChromaticRatio >= 0.025f
        if (!hasPotentialDarkShapes) {
            // Fast path: bright brand colors (Google, Gmail, Maps, YouTube, Chrome) keep vector crispness.
            return fg
        }

        val bitmap = renderDrawableToSquare(fg, renderSize)
        val pixels = IntArray(renderSize * renderSize)
        bitmap.getPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)

        val changed = lightenExposedDarkPixels(
            pixels = pixels,
            size = renderSize,
            forceAllDarkNeutral = forceAllDark,
        )
        if (!changed) {
            bitmap.recycle()
            return fg
        }

        bitmap.setPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)
        return BitmapDrawable(context.resources, bitmap)
    }

    /**
     * Detects and strips a baked-in uniform or single-hue-gradient plate inside a foreground or
     * legacy icon (whether full-bleed or an inset >=58% viewport square), returning a clean
     * foreground ready to sit on [DarkIconPlateDrawable], or null if the icon is not a baked-in plate.
     */
    private fun extractBakedInPlate(
        context: Context,
        drawable: Drawable,
        renderSize: Int,
        inset: Int,
        bgDominantColor: Int?,
    ): Drawable? {
        val bitmap = renderDrawableToSquare(drawable, renderSize)
        val total = renderSize * renderSize
        val pixels = IntArray(total)
        bitmap.getPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)

        val minBound = inset.coerceIn(0, renderSize - 1)
        val maxBound = (renderSize - 1 - inset).coerceIn(minBound, renderSize - 1)
        val vpSize = (maxBound - minBound + 1).coerceAtLeast(1)
        val visibleTotal = vpSize * vpSize

        var opaqueCount = 0
        var minX = maxBound
        var maxX = minBound
        var minY = maxBound
        var maxY = minBound

        var perimCount = 0
        var perimLightCount = 0
        var perimLightR = 0L
        var perimLightG = 0L
        var perimLightB = 0L

        var perimChromCount = 0
        var perimChromR = 0L
        var perimChromG = 0L
        var perimChromB = 0L
        var perimChromSin = 0.0
        var perimChromCos = 0.0
        var perimChromL = 0f

        val isPerim = BooleanArray(total)
        val hsl = FloatArray(3)

        for (y in minBound..maxBound) {
            val row = y * renderSize
            val onEdgeY = y <= minBound + 1 || y >= maxBound - 1
            for (x in minBound..maxBound) {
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
                val onOuterEdge = onEdgeY || x <= minBound + 1 || x >= maxBound - 1 ||
                    Color.alpha(pixels[idx - 1]) < 32 ||
                    Color.alpha(pixels[idx + 1]) < 32 ||
                    Color.alpha(pixels[idx - renderSize]) < 32 ||
                    Color.alpha(pixels[idx + renderSize]) < 32
                if (!onOuterEdge) continue

                isPerim[idx] = true
                perimCount++

                val l = pixelLightness(p)
                val v = pixelValue(p)
                val chroma = pixelChroma(p)
                if (l >= 0.80f && chroma <= 0.14f) {
                    perimLightCount++
                    perimLightR += Color.red(p)
                    perimLightG += Color.green(p)
                    perimLightB += Color.blue(p)
                } else if (chroma >= 0.16f && v >= 0.28f) {
                    perimChromCount++
                    perimChromR += Color.red(p)
                    perimChromG += Color.green(p)
                    perimChromB += Color.blue(p)
                    perimChromL += l
                    ColorUtils.colorToHSL(p, hsl)
                    val rad = Math.toRadians(hsl[0].toDouble())
                    perimChromSin += sin(rad)
                    perimChromCos += cos(rad)
                }
            }
        }

        val coverage = opaqueCount.toFloat() / visibleTotal.toFloat()
        val bboxW = if (opaqueCount > 0) (maxX - minX + 1) else 0
        val bboxH = if (opaqueCount > 0) (maxY - minY + 1) else 0
        val bboxArea = (bboxW * bboxH).coerceAtLeast(1)
        val fillRatio = opaqueCount.toFloat() / bboxArea.toFloat()
        val isPlateGeometry = coverage >= 0.52f &&
            bboxW >= (vpSize * 0.72f) &&
            bboxH >= (vpSize * 0.72f) &&
            (coverage >= 0.75f || fillRatio >= 0.82f) &&
            perimCount >= 24

        if (!isPlateGeometry) {
            bitmap.recycle()
            return null
        }

        // Case A: Majority light neutral perimeter (handles baked-in white boxes even when wide
        // wordmarks touch left/right edges).
        val lightPerimRatio = perimLightCount.toFloat() / perimCount.toFloat()
        if (lightPerimRatio >= 0.65f && perimLightCount > 0) {
            val lightColor = Color.rgb(
                (perimLightR / perimLightCount).toInt(),
                (perimLightG / perimLightCount).toInt(),
                (perimLightB / perimLightCount).toInt(),
            )
            val stripped = stripUniformLightBorder(pixels, renderSize, lightColor, inset)
            if (stripped) {
                clearTinyDarkSurroundedLightCounters(pixels, renderSize, lightColor, minBound, maxBound)
                lightenExposedDarkPixels(pixels, renderSize, forceAllDarkNeutral = false)
                bitmap.setPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)
                return BitmapDrawable(context.resources, bitmap)
            }
            bitmap.recycle()
            return null
        }

        // Case B: Single-hue solid or smooth-gradient chromatic brand plate perimeter.
        val chromPerimRatio = perimChromCount.toFloat() / perimCount.toFloat()
        if (chromPerimRatio < 0.70f || perimChromCount == 0) {
            bitmap.recycle()
            return null
        }

        val plateAvgColor = Color.rgb(
            (perimChromR / perimChromCount).toInt(),
            (perimChromG / perimChromCount).toInt(),
            (perimChromB / perimChromCount).toInt(),
        )
        val plateMeanL = perimChromL / perimChromCount
        val meanHueDeg = ((Math.toDegrees(atan2(perimChromSin, perimChromCos)) + 360.0) % 360.0).toFloat()
        val pr = Color.red(plateAvgColor)
        val pg = Color.green(plateAvgColor)
        val pb = Color.blue(plateAvgColor)

        var coherentPerim = 0
        var uniformPerim = 0
        for (i in 0 until total) {
            if (!isPerim[i]) continue
            val p = pixels[i]
            if (pixelChroma(p) >= 0.14f) {
                ColorUtils.colorToHSL(p, hsl)
                if (hueAngleDistance(hsl[0], meanHueDeg) <= 28f) {
                    coherentPerim++
                }
            }
            if (manhattanRgb(p, pr, pg, pb) <= 45) {
                uniformPerim++
            }
        }
        val coherentRatio = coherentPerim.toFloat() / perimCount.toFloat()
        val uniformPerimRatio = uniformPerim.toFloat() / perimCount.toFloat()
        if (coherentRatio < 0.70f) {
            bitmap.recycle()
            return null
        }

        // BFS from exterior / transparent-adjacent perimeter pixels across connected plate pixels.
        val visited = BooleanArray(total)
        val removed = BooleanArray(total)
        val queue = IntArray(total)
        var head = 0
        var tail = 0

        fun matchesPlate(p: Int): Boolean {
            val a = Color.alpha(p)
            if (a < 32) return true
            if (manhattanRgb(p, pr, pg, pb) <= 45) return true
            val chroma = pixelChroma(p)
            val l = pixelLightness(p)
            if (chroma < 0.14f) return false
            ColorUtils.colorToHSL(p, hsl)
            return hueAngleDistance(hsl[0], meanHueDeg) <= 26f && abs(l - plateMeanL) <= 0.24f
        }

        fun tryEnqueue(idx: Int) {
            if (visited[idx]) return
            if (matchesPlate(pixels[idx])) {
                visited[idx] = true
                queue[tail++] = idx
            }
        }

        for (i in 0 until renderSize) {
            tryEnqueue(i)
            tryEnqueue((renderSize - 1) * renderSize + i)
            tryEnqueue(i * renderSize)
            tryEnqueue(i * renderSize + (renderSize - 1))
        }
        for (i in minBound..maxBound) {
            tryEnqueue(minBound * renderSize + i)
            tryEnqueue(maxBound * renderSize + i)
            tryEnqueue(i * renderSize + minBound)
            tryEnqueue(i * renderSize + maxBound)
        }
        for (i in 0 until total) {
            if (isPerim[i]) tryEnqueue(i)
        }

        while (head < tail) {
            val idx = queue[head++]
            removed[idx] = true
            val x = idx % renderSize
            val y = idx / renderSize
            if (x > 0) tryEnqueue(idx - 1)
            if (x + 1 < renderSize) tryEnqueue(idx + 1)
            if (y > 0) tryEnqueue(idx - renderSize)
            if (y + 1 < renderSize) tryEnqueue(idx + renderSize)
        }

        // Inspect remaining interior pixels inside the visible viewport.
        var remainingCount = 0
        var remainingNeutralCount = 0
        var remainingWhiteCount = 0
        var remainingDarkCount = 0
        var interiorPlateCutoutCount = 0

        for (y in minBound..maxBound) {
            val row = y * renderSize
            for (x in minBound..maxBound) {
                val idx = row + x
                if (removed[idx]) continue
                val p = pixels[idx]
                if (Color.alpha(p) < 48) continue
                if (matchesPlate(p)) {
                    interiorPlateCutoutCount++
                    continue
                }
                remainingCount++
                val chroma = pixelChroma(p)
                val l = pixelLightness(p)
                if (chroma <= 0.22f) {
                    remainingNeutralCount++
                    if (l >= 0.72f) remainingWhiteCount++
                    if (l <= 0.30f) remainingDarkCount++
                }
            }
        }

        val remainingViewportRatio = remainingCount.toFloat() / visibleTotal.toFloat()
        if (remainingCount == 0 || remainingViewportRatio < 0.025f || remainingViewportRatio > 0.68f) {
            bitmap.recycle()
            return null
        }

        val remainingNeutralRatio = remainingNeutralCount.toFloat() / remainingCount.toFloat()

        // Subcase B1: Neutral interior glyph (white, black, or white+black pill/text) on brand plate.
        if (remainingNeutralRatio >= 0.65f) {
            val boosted = boostBrandColorForDarkPlate(plateAvgColor, hsl)
            val isDarkGlyphOnly =
                remainingDarkCount > remainingWhiteCount && remainingWhiteCount < remainingCount / 5
            val isMixedLightAndDark =
                remainingWhiteCount >= remainingCount / 6 && remainingDarkCount >= remainingCount / 14
            val refR = if (isDarkGlyphOnly) 0 else 255
            val refG = if (isDarkGlyphOnly) 0 else 255
            val refB = if (isDarkGlyphOnly) 0 else 255
            val fullDist = (abs(refR - pr) + abs(refG - pg) + abs(refB - pb)).coerceAtLeast(80)

            for (i in 0 until total) {
                if (removed[i]) {
                    pixels[i] = Color.TRANSPARENT
                    continue
                }
                val p = pixels[i]
                val a = Color.alpha(p)
                if (a == 0) continue

                if (matchesPlate(p)) {
                    // Punch out interior brand-colored cutouts (e.g. lion eyes, letter holes).
                    pixels[i] = Color.TRANSPARENT
                    continue
                }

                val dist = manhattanRgb(p, pr, pg, pb)
                val chroma = pixelChroma(p)
                val l = pixelLightness(p)
                if (chroma > 0.16f && dist < fullDist) {
                    // Smoothly de-matte anti-aliased transition pixels between glyph and brand plate.
                    val coverageFactor = ((dist - 45f) / (fullDist - 45f).coerceAtLeast(40f)).coerceIn(0f, 1f)
                    val outAlpha = (a * coverageFactor).roundToInt().coerceIn(0, 255)
                    pixels[i] = (outAlpha shl 24) or (boosted and 0x00FFFFFF)
                } else if (isDarkGlyphOnly) {
                    val shade = (1.0f - l * 0.25f).coerceIn(0.75f, 1.0f)
                    val rgb = scaleRgb(boosted, shade)
                    pixels[i] = (a shl 24) or (rgb and 0x00FFFFFF)
                } else if (isMixedLightAndDark) {
                    if (l >= 0.50f) {
                        val shade = (0.78f + 0.22f * l).coerceIn(0.78f, 1.0f)
                        val rgb = scaleRgb(boosted, shade)
                        pixels[i] = (a shl 24) or (rgb and 0x00FFFFFF)
                    } else {
                        pixels[i] = (a shl 24) or 0x00141416
                    }
                } else {
                    val shade = (0.65f + 0.35f * l).coerceIn(0.65f, 1.0f)
                    val rgb = scaleRgb(boosted, shade)
                    pixels[i] = (a shl 24) or (rgb and 0x00FFFFFF)
                }
            }

            bitmap.setPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)
            return BitmapDrawable(context.resources, bitmap)
        }

        // Subcase B2: Colorful illustration sitting on a flat uniform pastel/light colored plate,
        // or on an inset solid box whose color duplicates the adaptive background (box-in-a-box).
        val duplicatesBgPlate = bgDominantColor != null &&
            uniformPerimRatio >= 0.82f &&
            manhattanRgb(
                plateAvgColor,
                Color.red(bgDominantColor),
                Color.green(bgDominantColor),
                Color.blue(bgDominantColor),
            ) <= 45
        if ((uniformPerimRatio >= 0.78f && plateMeanL >= 0.60f) || duplicatesBgPlate) {
            for (i in 0 until total) {
                if (removed[i]) {
                    pixels[i] = Color.TRANSPARENT
                }
            }
            for (y in 0 until renderSize) {
                val row = y * renderSize
                for (x in 0 until renderSize) {
                    val idx = row + x
                    if (removed[idx]) continue
                    val p = pixels[idx]
                    val a = Color.alpha(p)
                    if (a < 16) continue
                    val touchesRemoved = (x > 0 && removed[idx - 1]) ||
                        (x + 1 < renderSize && removed[idx + 1]) ||
                        (y > 0 && removed[idx - renderSize]) ||
                        (y + 1 < renderSize && removed[idx + renderSize])
                    if (touchesRemoved) {
                        val dist = manhattanRgb(p, pr, pg, pb)
                        if (dist < 110) {
                            val factor = ((dist - 24f) / 86f).coerceIn(0f, 1f)
                            val newAlpha = (a * factor).roundToInt().coerceIn(0, 255)
                            pixels[idx] = Color.argb(newAlpha, Color.red(p), Color.green(p), Color.blue(p))
                        }
                    }
                }
            }
            lightenExposedDarkPixels(pixels, renderSize, forceAllDarkNeutral = false)
            bitmap.setPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)
            return BitmapDrawable(context.resources, bitmap)
        }

        bitmap.recycle()
        return null
    }

    /**
     * Clears tiny enclosed background-white pockets (e.g. counters inside letters like 'b', 'o', 'e')
     * that are predominantly surrounded by dark-neutral pixels so they don't merge into solid white
     * blobs once the dark lettering is lightened for dark mode.
     */
    private fun clearTinyDarkSurroundedLightCounters(
        pixels: IntArray,
        size: Int,
        lightColor: Int,
        minBound: Int,
        maxBound: Int,
    ) {
        val total = size * size
        val vpArea = (maxBound - minBound + 1).coerceAtLeast(1).let { it * it }
        val maxDarkCounterPixels = (vpArea * 0.025f).roundToInt().coerceAtLeast(16)
        val maxColorCounterPixels = (vpArea * 0.006f).roundToInt().coerceAtLeast(8)
        val lr = Color.red(lightColor)
        val lg = Color.green(lightColor)
        val lb = Color.blue(lightColor)

        val visited = BooleanArray(total)
        val queue = IntArray(total)

        for (y in minBound..maxBound) {
            val row = y * size
            for (x in minBound..maxBound) {
                val startIdx = row + x
                if (visited[startIdx]) continue
                val sp = pixels[startIdx]
                if (Color.alpha(sp) < 128 || manhattanRgb(sp, lr, lg, lb) > 34) continue

                var head = 0
                var tail = 0
                visited[startIdx] = true
                queue[tail++] = startIdx

                var borderSamples = 0
                var darkBorderSamples = 0
                var touchesTransparent = false

                while (head < tail) {
                    val idx = queue[head++]
                    val cx = idx % size
                    val cy = idx / size

                    fun inspectNeighbor(nx: Int, ny: Int) {
                        val nIdx = ny * size + nx
                        val np = pixels[nIdx]
                        val na = Color.alpha(np)
                        if (na < 32) {
                            touchesTransparent = true
                            return
                        }
                        if (manhattanRgb(np, lr, lg, lb) <= 34) {
                            if (!visited[nIdx]) {
                                visited[nIdx] = true
                                queue[tail++] = nIdx
                            }
                        } else {
                            borderSamples++
                            if (pixelChroma(np) <= 0.18f && pixelLightness(np) <= 0.42f) {
                                darkBorderSamples++
                            }
                        }
                    }

                    if (cx > 0) inspectNeighbor(cx - 1, cy)
                    if (cx + 1 < size) inspectNeighbor(cx + 1, cy)
                    if (cy > 0) inspectNeighbor(cx, cy - 1)
                    if (cy + 1 < size) inspectNeighbor(cx, cy + 1)
                }

                val isDarkLetterCounter = tail <= maxDarkCounterPixels &&
                    borderSamples >= 6 &&
                    darkBorderSamples.toFloat() / borderSamples.toFloat() >= 0.72f
                val isTinyTrappedHole = tail <= maxColorCounterPixels && borderSamples >= 6
                if (!touchesTransparent && (isDarkLetterCounter || isTinyTrappedHole)) {
                    for (k in 0 until tail) {
                        pixels[queue[k]] = Color.TRANSPARENT
                    }
                }
            }
        }
    }

    /**
     * Flood-fills away edge-connected pixels matching [borderColor] (a baked-in uniform white/light
     * box) and feathers the 1px transition boundary for smooth anti-aliasing on dark plates.
     */
    private fun stripUniformLightBorder(
        pixels: IntArray,
        size: Int,
        borderColor: Int,
        inset: Int,
    ): Boolean {
        val total = size * size
        val visited = BooleanArray(total)
        val removed = BooleanArray(total)
        val queue = IntArray(total)
        var head = 0
        var tail = 0

        val br = Color.red(borderColor)
        val bg = Color.green(borderColor)
        val bb = Color.blue(borderColor)

        fun tryEnqueue(x: Int, y: Int) {
            val idx = y * size + x
            if (visited[idx]) return
            val p = pixels[idx]
            val a = Color.alpha(p)
            if (a < 32 || manhattanRgb(p, br, bg, bb) <= 34) {
                visited[idx] = true
                queue[tail++] = idx
            }
        }

        // Seed from outer image boundary and the visible viewport boundary.
        val minBound = inset.coerceIn(0, size - 1)
        val maxBound = (size - 1 - inset).coerceIn(minBound, size - 1)
        for (i in 0 until size) {
            tryEnqueue(i, 0)
            tryEnqueue(i, size - 1)
            tryEnqueue(0, i)
            tryEnqueue(size - 1, i)
        }
        for (i in minBound..maxBound) {
            tryEnqueue(i, minBound)
            tryEnqueue(i, maxBound)
            tryEnqueue(minBound, i)
            tryEnqueue(maxBound, i)
        }

        while (head < tail) {
            val idx = queue[head++]
            removed[idx] = true
            val x = idx % size
            val y = idx / size
            if (x > 0) tryEnqueue(x - 1, y)
            if (x + 1 < size) tryEnqueue(x + 1, y)
            if (y > 0) tryEnqueue(x, y - 1)
            if (y + 1 < size) tryEnqueue(x, y + 1)
        }

        // Validate remaining visible content ratio before mutating pixels.
        var visibleTotal = 0
        var visibleRemaining = 0
        for (y in minBound..maxBound) {
            val rowOffset = y * size
            for (x in minBound..maxBound) {
                visibleTotal++
                val idx = rowOffset + x
                if (!removed[idx] && Color.alpha(pixels[idx]) >= 32) {
                    visibleRemaining++
                }
            }
        }
        if (visibleTotal == 0) return false
        val remainingRatio = visibleRemaining.toFloat() / visibleTotal.toFloat()
        if (remainingRatio < 0.03f || remainingRatio > 0.88f) {
            return false
        }

        // Clear removed background pixels and soften anti-aliased white fringes along the boundary.
        for (idx in 0 until total) {
            if (removed[idx]) {
                pixels[idx] = Color.TRANSPARENT
            }
        }
        for (y in 0 until size) {
            val rowOffset = y * size
            for (x in 0 until size) {
                val idx = rowOffset + x
                if (removed[idx]) continue
                val p = pixels[idx]
                val a = Color.alpha(p)
                if (a < 16) continue
                val touchesRemoved = (x > 0 && removed[idx - 1]) ||
                    (x + 1 < size && removed[idx + 1]) ||
                    (y > 0 && removed[idx - size]) ||
                    (y + 1 < size && removed[idx + size])
                if (touchesRemoved) {
                    val dist = manhattanRgb(p, br, bg, bb)
                    if (dist < 110) {
                        val factor = ((dist - 24f) / 86f).coerceIn(0f, 1f)
                        val newAlpha = (a * factor).roundToInt().coerceIn(0, 255)
                        pixels[idx] = Color.argb(newAlpha, Color.red(p), Color.green(p), Color.blue(p))
                    }
                }
            }
        }
        return true
    }

    /**
     * Projects the original background's brand color (or gradient!) onto a neutral foreground glyph
     * so icons like WhatsApp, Instagram, Telegram, Discord, Spotify, and Snapchat turn into
     * dark-plate + brand-colored glyphs just like iOS dark icons.
     */
    private fun projectBackgroundOntoNeutralGlyph(
        context: Context,
        bg: Drawable,
        fg: Drawable,
        fgStats: FgStats,
        dominantBgColor: Int,
        renderSize: Int,
    ): Drawable {
        val bgBitmap = renderDrawableToSquare(bg, renderSize)
        val fgBitmap = renderDrawableToSquare(fg, renderSize)

        val total = renderSize * renderSize
        val bgPixels = IntArray(total)
        val fgPixels = IntArray(total)
        try {
            bgBitmap.getPixels(bgPixels, 0, renderSize, 0, 0, renderSize, renderSize)
            fgBitmap.getPixels(fgPixels, 0, renderSize, 0, 0, renderSize, renderSize)
        } finally {
            bgBitmap.recycle()
        }

        val fallbackColor = boostBrandColorForDarkPlate(dominantBgColor)
        val isDarkGlyphOnly = fgStats.darkNeutralRatio > fgStats.whiteRatio && fgStats.whiteRatio < 0.20f
        val isMixedLightAndDark = fgStats.whiteRatio >= 0.20f && fgStats.darkNeutralRatio >= 0.12f
        val hsl = FloatArray(3)

        for (i in 0 until total) {
            val fp = fgPixels[i]
            val fa = Color.alpha(fp)
            if (fa == 0) continue

            val bp = bgPixels[i]
            val brandColor = if (Color.alpha(bp) >= 128 && pixelChroma(bp) >= 0.12f) {
                boostBrandColorForDarkPlate(bp, hsl)
            } else {
                fallbackColor
            }

            val fgL = pixelLightness(fp)
            val fgChroma = pixelChroma(fp)

            val outRgb = when {
                // Keep small chromatic interior details of a distinct hue; if they match the
                // background brand hue (e.g. orange eyes on a white mascot over an orange plate),
                // render them as dark cutouts so they remain legible once the glyph takes the brand color.
                fgChroma >= 0.26f -> {
                    if (colorHueDistance(fp, brandColor, hsl) > 35f) fp else 0xFF1A1A1D.toInt()
                }

                isDarkGlyphOnly -> {
                    // e.g. Spotify green bg + black waves -> vibrant Spotify green waves.
                    // Subtle inverse shading for dark-gray gradients inside the glyph.
                    val shade = (1.0f - fgL * 0.25f).coerceIn(0.75f, 1.0f)
                    scaleRgb(brandColor, shade)
                }

                isMixedLightAndDark -> {
                    // e.g. Snapchat yellow bg + white ghost with black outline ->
                    // yellow ghost with crisp dark outline.
                    if (fgL >= 0.50f) {
                        val shade = (0.78f + 0.22f * fgL).coerceIn(0.78f, 1.0f)
                        scaleRgb(brandColor, shade)
                    } else {
                        0xFF141416.toInt()
                    }
                }

                else -> {
                    // Mostly-white glyph (WhatsApp, Instagram, Telegram, Discord, Facebook, etc.).
                    if (fgL >= 0.42f) {
                        // Preserve subtle 3D fold shading (e.g. Telegram paper plane wing).
                        val shade = (0.62f + 0.38f * fgL).coerceIn(0.62f, 1.0f)
                        scaleRgb(brandColor, shade)
                    } else {
                        // Subtle dark-tinted brand shade keeps attached dark badge shapes
                        // (e.g. shields/hearts overlapping a white glyph) legible on charcoal.
                        scaleRgb(brandColor, 0.46f)
                    }
                }
            }

            fgPixels[i] = (fa shl 24) or (outRgb and 0x00FFFFFF)
        }

        fgBitmap.setPixels(fgPixels, 0, renderSize, 0, 0, renderSize, renderSize)
        return BitmapDrawable(context.resources, fgBitmap)
    }

    /**
     * Lightens dark-neutral pixels that are exposed to the transparent foreground surround
     * (and would otherwise vanish on a dark plate) while leaving colorful brand pixels and
     * interior dark details (e.g. mascot eyes inside a white face) untouched.
     */
    private fun lightenExposedDarkPixels(
        pixels: IntArray,
        size: Int,
        forceAllDarkNeutral: Boolean,
    ): Boolean {
        val total = size * size
        val hsl = FloatArray(3)
        var modified = false

        if (forceAllDarkNeutral) {
            for (i in 0 until total) {
                val p = pixels[i]
                val a = Color.alpha(p)
                if (a < 8) continue
                val chroma = pixelChroma(p)
                val l = pixelLightness(p)
                if (chroma <= 0.18f && l <= 0.42f) {
                    val lifted = ((0.94f - l * 0.42f) * 255f).roundToInt().coerceIn(170, 244)
                    pixels[i] = Color.argb(a, lifted, lifted, (lifted + 2).coerceAtMost(246))
                    modified = true
                }
            }
            return modified
        }

        // BFS from solid opaque dark-neutral pixels adjacent to transparency so interior black
        // details (like eyes) AND soft semi-transparent drop shadows remain untouched.
        val isSolidDarkNeutral = BooleanArray(total)
        val exposed = BooleanArray(total)
        val queue = IntArray(total)
        var head = 0
        var tail = 0

        for (i in 0 until total) {
            val p = pixels[i]
            val a = Color.alpha(p)
            if (a >= 200 && pixelChroma(p) <= 0.17f && pixelLightness(p) <= 0.34f) {
                isSolidDarkNeutral[i] = true
            }
        }

        for (y in 0 until size) {
            val row = y * size
            for (x in 0 until size) {
                val idx = row + x
                if (!isSolidDarkNeutral[idx]) continue
                val touchesTransparent = x == 0 || x == size - 1 || y == 0 || y == size - 1 ||
                    Color.alpha(pixels[idx - 1]) < 160 ||
                    Color.alpha(pixels[idx + 1]) < 160 ||
                    Color.alpha(pixels[idx - size]) < 160 ||
                    Color.alpha(pixels[idx + size]) < 160
                if (touchesTransparent) {
                    exposed[idx] = true
                    queue[tail++] = idx
                }
            }
        }

        while (head < tail) {
            val idx = queue[head++]
            val x = idx % size
            val y = idx / size
            if (x > 0 && isSolidDarkNeutral[idx - 1] && !exposed[idx - 1]) {
                exposed[idx - 1] = true
                queue[tail++] = idx - 1
            }
            if (x + 1 < size && isSolidDarkNeutral[idx + 1] && !exposed[idx + 1]) {
                exposed[idx + 1] = true
                queue[tail++] = idx + 1
            }
            if (y > 0 && isSolidDarkNeutral[idx - size] && !exposed[idx - size]) {
                exposed[idx - size] = true
                queue[tail++] = idx - size
            }
            if (y + 1 < size && isSolidDarkNeutral[idx + size] && !exposed[idx + size]) {
                exposed[idx + size] = true
                queue[tail++] = idx + size
            }
        }

        if (tail > 0) {
            // Also include 1px semi-transparent anti-aliasing fringe directly bordering exposed
            // solid dark-neutral shapes (never broad drop-shadow clouds).
            val aaFringe = BooleanArray(total)
            for (y in 0 until size) {
                val row = y * size
                for (x in 0 until size) {
                    val idx = row + x
                    if (exposed[idx]) continue
                    val p = pixels[idx]
                    val a = Color.alpha(p)
                    if (a in 20..199 && pixelChroma(p) <= 0.17f && pixelLightness(p) <= 0.34f) {
                        val touchesSolidExposed = (x > 0 && exposed[idx - 1]) ||
                            (x + 1 < size && exposed[idx + 1]) ||
                            (y > 0 && exposed[idx - size]) ||
                            (y + 1 < size && exposed[idx + size])
                        if (touchesSolidExposed) {
                            aaFringe[idx] = true
                        }
                    }
                }
            }

            for (i in 0 until total) {
                if (!exposed[i] && !aaFringe[i]) continue
                val p = pixels[i]
                val a = Color.alpha(p)
                val l = pixelLightness(p)
                val lifted = ((0.94f - l * 0.42f) * 255f).roundToInt().coerceIn(170, 244)
                pixels[i] = Color.argb(a, lifted, lifted, (lifted + 2).coerceAtMost(246))
                modified = true
            }
        }

        // Also gently lift solid opaque ultra-dark chromatic shapes (e.g. dark navy text) so they
        // remain readable on charcoal, without brightening semi-transparent shadows.
        for (y in 1 until size - 1) {
            val row = y * size
            for (x in 1 until size - 1) {
                val idx = row + x
                if (exposed[idx]) continue
                val p = pixels[idx]
                val a = Color.alpha(p)
                if (a >= 200 && pixelChroma(p) > 0.17f && pixelValue(p) < 0.34f && pixelLightness(p) < 0.24f) {
                    val lifted = boostBrandColorForDarkPlate(p, hsl)
                    pixels[idx] = (a shl 24) or (lifted and 0x00FFFFFF)
                    modified = true
                }
            }
        }

        return modified
    }

    private fun createDarkenedStructuredBackground(
        context: Context,
        bg: Drawable,
        renderSize: Int,
    ): Drawable {
        val bitmap = renderDrawableToSquare(bg, renderSize)
        val total = renderSize * renderSize
        val pixels = IntArray(total)
        bitmap.getPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)

        val hsl = FloatArray(3)
        for (i in 0 until total) {
            val p = pixels[i]
            val a = Color.alpha(p)
            if (a == 0) continue
            ColorUtils.colorToHSL(p, hsl)
            // Compress lightness into a rich dark-mode range while preserving relative tone steps
            // (e.g. two-tone folder flap vs body) and keeping recognizable brand hue.
            hsl[1] = min(hsl[1] * 0.65f, 0.55f)
            hsl[2] = (0.10f + hsl[2] * 0.26f).coerceIn(0.10f, 0.32f)
            val darkened = ColorUtils.HSLToColor(hsl)
            pixels[i] = (a shl 24) or (darkened and 0x00FFFFFF)
        }

        bitmap.setPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)
        return BitmapDrawable(context.resources, bitmap)
    }

    private fun createTintedDarkPlate(brandColor: Int): DarkIconPlateDrawable {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(brandColor, hsl)
        val hue = hsl[0]
        // Darkened yellow/orange/olive hues look muddy brown; prefer clean neutral dark charcoal.
        if (hue in 25f..90f) {
            return DarkIconPlateDrawable()
        }
        val sat = min(hsl[1] * 0.32f, 0.26f)

        hsl[0] = hue
        hsl[1] = sat
        hsl[2] = 0.18f
        val top = ColorUtils.HSLToColor(hsl)

        hsl[2] = 0.10f
        val bottom = ColorUtils.HSLToColor(hsl)
        return DarkIconPlateDrawable(topColor = top, bottomColor = bottom)
    }

    private fun boostBrandColorForDarkPlate(color: Int, scratchHsl: FloatArray = FloatArray(3)): Int {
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

    private fun analyzeBackground(bitmap: Bitmap): BgStats {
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
        var sumX = 0.0
        var sumY = 0.0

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

            if (chroma >= 0.16f) {
                chromCount++
                chromR += r
                chromG += g
                chromB += b
            }
        }

        if (count == 0) {
            return BgStats(
                category = BgCategory.NEUTRAL_LIGHT,
                meanValue = 1f,
                meanLightness = 1f,
                meanChroma = 0f,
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
            meanV < 0.22f || (meanV < 0.27f && meanL < 0.23f) -> BgCategory.ALREADY_DARK
            meanL >= 0.76f && meanChroma <= 0.20f -> BgCategory.NEUTRAL_LIGHT
            meanChroma < 0.12f -> BgCategory.NEUTRAL_GRAY
            else -> BgCategory.BRAND_COLOR
        }

        return BgStats(
            category = category,
            meanValue = meanV,
            meanLightness = meanL,
            meanChroma = meanChroma,
            dominantColor = dominantColor,
            uniformRatio = uniformRatio,
            lightnessRange = (maxL - minL).coerceAtLeast(0f),
        )
    }

    private fun analyzeForeground(bitmap: Bitmap): FgStats {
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
        var sumChroma = 0f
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
                sumChroma += chroma
                sumR += r
                sumG += g
                sumB += b

                if (chroma <= 0.16f) {
                    neutralCount++
                    if (l >= 0.78f) whiteCount++
                    if (l <= 0.30f) darkNeutralCount++
                } else {
                    if (v < 0.36f && l < 0.25f) darkChromaticCount++
                    if (chroma >= 0.22f) colorfulCount++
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
            borderIsDark = bMeanV < 0.22f || (bMeanV < 0.27f && bMeanL < 0.23f)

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
            meanChroma = sumChroma / denom,
            meanColor = meanColor,
            centroidOffset = centroidOffset,
            borderUniformLight = borderUniformLight,
            borderMedianColor = borderAvgColor,
            borderIsDark = borderIsDark,
        )
    }

    /**
     * Renders the visible 72/108 inner viewport of an adaptive layer onto a [size]x[size] bitmap.
     */
    private fun renderAdaptiveVisibleViewport(drawable: Drawable, size: Int): Bitmap {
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

    private fun renderDrawableToSquare(drawable: Drawable, size: Int): Bitmap {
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

    private fun computeRenderSize(iconDpi: Int): Int {
        val dpi = if (iconDpi > 0) iconDpi else 320
        val raw = (108f * dpi / 160f).roundToInt()
        val aligned = ((raw + 5) / 6) * 6
        return aligned.coerceIn(MIN_RENDER_SIZE, MAX_RENDER_SIZE)
    }

    private fun pixelChroma(color: Int): Float {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        return (max(r, max(g, b)) - min(r, min(g, b))) / 255f
    }

    private fun pixelValue(color: Int): Float {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        return max(r, max(g, b)) / 255f
    }

    private fun pixelLightness(color: Int): Float {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        return (max(r, max(g, b)) + min(r, min(g, b))) / 510f
    }

    private fun manhattanRgb(color: Int, r: Int, g: Int, b: Int): Int {
        return abs(Color.red(color) - r) + abs(Color.green(color) - g) + abs(Color.blue(color) - b)
    }

    private fun scaleRgb(color: Int, factor: Float): Int {
        val r = (Color.red(color) * factor).roundToInt().coerceIn(0, 255)
        val g = (Color.green(color) * factor).roundToInt().coerceIn(0, 255)
        val b = (Color.blue(color) * factor).roundToInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    private fun colorHueDistance(c1: Int, c2: Int, scratch: FloatArray): Float {
        ColorUtils.colorToHSL(c1, scratch)
        val h1 = scratch[0]
        ColorUtils.colorToHSL(c2, scratch)
        val h2 = scratch[0]
        return hueAngleDistance(h1, h2)
    }

    private fun hueAngleDistance(h1: Float, h2: Float): Float {
        val diff = abs(h1 - h2)
        return min(diff, 360f - diff)
    }
}
