package app.lawnchair.icons

import android.content.Context
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.util.Log
import androidx.core.graphics.ColorUtils
import app.lawnchair.icons.DarkIconPixelUtils.ANALYSIS_SIZE
import app.lawnchair.icons.DarkIconPixelUtils.PLATE_BBOX_MIN
import app.lawnchair.icons.DarkIconPixelUtils.PLATE_COVERAGE_MIN
import app.lawnchair.icons.DarkIconPixelUtils.PLATE_FILL_RATIO_MIN
import app.lawnchair.icons.DarkIconPixelUtils.analyzeBackground
import app.lawnchair.icons.DarkIconPixelUtils.analyzeForeground
import app.lawnchair.icons.DarkIconPixelUtils.boostBrandColorForDarkPlate
import app.lawnchair.icons.DarkIconPixelUtils.colorHueDistance
import app.lawnchair.icons.DarkIconPixelUtils.computeRenderSize
import app.lawnchair.icons.DarkIconPixelUtils.featherBoundaryFringe
import app.lawnchair.icons.DarkIconPixelUtils.hueAngleDistance
import app.lawnchair.icons.DarkIconPixelUtils.isPlateCandidate
import app.lawnchair.icons.DarkIconPixelUtils.liftDarkNeutralPixel
import app.lawnchair.icons.DarkIconPixelUtils.manhattanRgb
import app.lawnchair.icons.DarkIconPixelUtils.pixelChroma
import app.lawnchair.icons.DarkIconPixelUtils.pixelLightness
import app.lawnchair.icons.DarkIconPixelUtils.pixelValue
import app.lawnchair.icons.DarkIconPixelUtils.renderAdaptiveVisibleViewport
import app.lawnchair.icons.DarkIconPixelUtils.renderDrawableFittedInSquare
import app.lawnchair.icons.DarkIconPixelUtils.renderDrawableToSquare
import app.lawnchair.icons.DarkIconPixelUtils.shadeNeutralGlyphPixel
import app.lawnchair.icons.DarkIconPixelUtils.withOwnedBitmap
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Transforms Android adaptive (and optionally legacy) icons into dark-mode icons
 * while preserving each app's brand colors and identity.
 *
 * Strategy:
 * 1. Already-dark background or dark outer stencil -> left untouched.
 * 2. Neutral light/gray background -> replaced with dark charcoal gradient plate; foreground
 *    brand colors are kept, while exposed solid dark foreground shapes are lightened for contrast.
 * 3. Colored brand background + neutral foreground -> replaced with dark charcoal gradient plate,
 *    projecting the original background's brand colors/gradients onto the foreground glyph
 *    (brightened for dark-plate legibility); structured multi-tone backgrounds with small
 *    off-center emblems are darkened directly to preserve silhouette detail.
 * 4. Colored brand background + colorful foreground -> replaced with a deeply darkened, subtly
 *    tinted plate (or neutral dark charcoal for warm/pale backgrounds), keeping colorful artwork
 *    intact; baked-in uniform or single-hue plates inside foregrounds are stripped first.
 */
object DarkAdaptiveIconTransformer {

    private const val TAG = "DarkAdaptiveIcon"
    private const val LEGACY_VISIBLE_RATIO = 0.56f

    // Single-byte BFS flag bits shared via DarkIconScratch.
    private const val FLAG_PERIM = 1
    private const val FLAG_REMOVED = 2

    private const val FLAG_DARK_NEUTRAL = 1
    private const val FLAG_DARK_CHROMATIC = 2
    private const val FLAG_EXPOSED = 4
    private const val FLAG_AA_FRINGE = 8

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
        } catch (e: Exception) {
            Log.w(TAG, "Failed to transform icon into dark variant", e)
            drawable
        }
    }

    /**
     * Darkens a dynamic clock adaptive icon while preserving its [LayerDrawable] foreground and
     * wrapping filtered hand layers in [ColorFilteredDrawableWrapper] so live ticking clocks
     * keep dark-mode hand contrast across `ConstantState.newDrawable()` clones.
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
                createDarkClockFaceBackground(
                    context = context,
                    bg = bg,
                    borderColor = bgFgStats.borderAvgColor,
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
            DarkAdaptiveIconDrawable(darkBg, darkFg, mono, adaptive)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to transform clock icon", e)
            drawable
        }
    }

    private fun createDarkClockFaceBackground(
        context: Context,
        bg: Drawable,
        borderColor: Int,
        renderSize: Int,
    ): Drawable? {
        return withOwnedBitmap(renderDrawableToSquare(bg, renderSize)) { bitmap ->
            val pixels = IntArray(renderSize * renderSize)
            bitmap.getPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)

            val inset = renderSize / 6
            if (!stripUniformLightBorder(pixels, renderSize, borderColor, inset)) {
                return@withOwnedBitmap null
            }

            val vpSpan = (renderSize - 2 * inset).coerceAtLeast(1).toFloat()
            val hsl = FloatArray(3)

            for (y in 0 until renderSize) {
                val plateColor = DarkIconPlateDrawable.interpolateDefaultPlateColor((y - inset) / vpSpan)
                val plateR = Color.red(plateColor)
                val plateG = Color.green(plateColor)
                val plateB = Color.blue(plateColor)
                val rowOffset = y * renderSize
                for (x in 0 until renderSize) {
                    val idx = rowOffset + x
                    val p = pixels[idx]
                    val a = Color.alpha(p)
                    if (a == 0) {
                        pixels[idx] = plateColor
                        continue
                    }
                    ColorUtils.colorToHSL(p, hsl)
                    hsl[1] = min(hsl[1] * 0.55f, 0.45f)
                    hsl[2] = (0.20f + hsl[2] * 0.14f).coerceIn(0.20f, 0.34f)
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
            BitmapDrawable(context.resources, bitmap)
        }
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

            val filter = when {
                stats.darkNeutralRatio >= 0.65f && stats.colorfulRatio < 0.15f -> {
                    val invertMatrix = ColorMatrix(
                        floatArrayOf(
                            -0.85f, 0f, 0f, 0f, 238f,
                            0f, -0.85f, 0f, 0f, 238f,
                            0f, 0f, -0.85f, 0f, 238f,
                            0f, 0f, 0f, 1f, 0f,
                        ),
                    )
                    ColorMatrixColorFilter(invertMatrix)
                }

                stats.meanValue < 0.44f && stats.meanLightness < 0.36f -> {
                    val lifted = boostBrandColorForDarkPlate(stats.meanColor)
                    PorterDuffColorFilter(lifted, PorterDuff.Mode.SRC_IN)
                }

                else -> null
            }

            if (filter != null) {
                layerDrawable.setDrawable(i, ColorFilteredDrawableWrapper(child, filter))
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
        val fgPlateCandidate: Boolean
        try {
            bgStats = bgBitmap?.let { analyzeBackground(it) }
            fgStats = fgBitmap?.let { analyzeForeground(it) }
            fgPlateCandidate = fgBitmap != null && fgStats != null &&
                fgStats.coverage >= PLATE_COVERAGE_MIN &&
                isPlateCandidate(fgBitmap)
        } finally {
            bgBitmap?.recycle()
            fgBitmap?.recycle()
        }

        // Never blank out an icon whose artwork lives only in the background layer.
        if (fg == null || fgStats == null || fgStats.coverage < 0.005f) {
            return adaptive
        }

        // Inverted dark stencil or full-bleed dark foreground (outer border is already dark).
        if (fgStats.borderOpaqueRatio >= 0.85f && fgStats.borderIsDark) {
            return adaptive
        }

        val renderSize = computeRenderSize(iconDpi)

        // Full-bleed opaque foreground (background and logo baked into the foreground layer).
        if (fgStats.coverage >= 0.90f && fgStats.borderOpaqueRatio >= 0.85f) {
            if (!fgPlateCandidate) return adaptive
            val extracted = extractBakedInPlate(
                context = context,
                drawable = fg,
                renderSize = renderSize,
                inset = renderSize / 6,
                bgDominantColor = bgStats?.dominantColor,
            )
            return if (extracted != null) {
                DarkAdaptiveIconDrawable(DarkIconPlateDrawable(), extracted, mono, adaptive)
            } else {
                adaptive
            }
        }

        val effectiveBgStats = bgStats ?: BgStats(
            category = BgCategory.NEUTRAL_LIGHT,
            meanLightness = 1f,
            dominantColor = Color.WHITE,
            uniformRatio = 1f,
            lightnessRange = 0f,
        )

        return when (effectiveBgStats.category) {
            BgCategory.ALREADY_DARK -> adaptive

            BgCategory.NEUTRAL_LIGHT, BgCategory.NEUTRAL_GRAY -> {
                val darkPlate = DarkIconPlateDrawable()
                if (fgPlateCandidate) {
                    val extracted = extractBakedInPlate(
                        context = context,
                        drawable = fg,
                        renderSize = renderSize,
                        inset = renderSize / 6,
                        bgDominantColor = effectiveBgStats.dominantColor,
                    )
                    if (extracted != null) {
                        return DarkAdaptiveIconDrawable(darkPlate, extracted, mono, adaptive)
                    }
                }
                val adjustedFg = adjustForegroundForDarkPlate(context, fg, fgStats, renderSize)
                DarkAdaptiveIconDrawable(darkPlate, adjustedFg, mono, adaptive)
            }

            BgCategory.BRAND_COLOR -> {
                val isNeutralGlyph = fgStats.neutralRatio >= 0.78f && fgStats.colorfulRatio < 0.15f
                val hasStructuredBgWithOffsetAccent = isNeutralGlyph &&
                    bg != null &&
                    fgStats.coverage < 0.28f &&
                    fgStats.centroidOffset >= 0.14f &&
                    effectiveBgStats.uniformRatio < 0.72f &&
                    effectiveBgStats.lightnessRange >= 0.16f

                when {
                    hasStructuredBgWithOffsetAccent && bg != null -> {
                        val darkenedBg = createDarkenedStructuredBackground(context, bg, renderSize)
                        val adjustedFg = adjustForegroundForDarkPlate(context, fg, fgStats, renderSize)
                        DarkAdaptiveIconDrawable(darkenedBg, adjustedFg, mono, adaptive)
                    }

                    isNeutralGlyph && bg != null -> {
                        val projectedFg = projectBackgroundOntoNeutralGlyph(
                            context = context,
                            bg = bg,
                            fg = fg,
                            fgStats = fgStats,
                            dominantBgColor = effectiveBgStats.dominantColor,
                            renderSize = renderSize,
                        )
                        DarkAdaptiveIconDrawable(DarkIconPlateDrawable(), projectedFg, mono, adaptive)
                    }

                    else -> {
                        if (fgPlateCandidate) {
                            val extracted = extractBakedInPlate(
                                context = context,
                                drawable = fg,
                                renderSize = renderSize,
                                inset = renderSize / 6,
                                bgDominantColor = effectiveBgStats.dominantColor,
                            )
                            if (extracted != null) {
                                return DarkAdaptiveIconDrawable(
                                    DarkIconPlateDrawable(),
                                    extracted,
                                    mono,
                                    adaptive,
                                )
                            }
                        }

                        val plate = if (effectiveBgStats.meanLightness >= 0.72f) {
                            DarkIconPlateDrawable()
                        } else {
                            createTintedDarkPlate(effectiveBgStats.dominantColor)
                        }
                        val adjustedFg = adjustForegroundForDarkPlate(context, fg, fgStats, renderSize)
                        DarkAdaptiveIconDrawable(plate, adjustedFg, mono, adaptive)
                    }
                }
            }
        }
    }

    private fun transformLegacyIcon(
        context: Context,
        drawable: Drawable,
        iconDpi: Int,
    ): Drawable {
        val analysis = renderDrawableFittedInSquare(drawable, ANALYSIS_SIZE)
        val stats: FgStats
        val plateCandidate: Boolean
        try {
            stats = analyzeForeground(analysis)
            plateCandidate = stats.coverage >= PLATE_COVERAGE_MIN && isPlateCandidate(analysis)
        } finally {
            analysis.recycle()
        }

        if (stats.coverage < 0.01f) return drawable

        val renderSize = computeRenderSize(iconDpi)
        val innerSize = (renderSize * LEGACY_VISIBLE_RATIO).roundToInt().coerceAtLeast(64)

        if (stats.coverage >= 0.80f && stats.borderIsDark) {
            return DarkAdaptiveIconDrawable(
                DarkIconPlateDrawable(),
                createCenteredInsetDrawable(drawable, LEGACY_VISIBLE_RATIO),
                null,
                drawable,
            )
        }

        if (plateCandidate) {
            val extracted = extractBakedInPlate(
                context = context,
                drawable = drawable,
                renderSize = innerSize,
                inset = 0,
                bgDominantColor = null,
                preserveAspect = true,
            )
            if (extracted != null) {
                val fgDrawable = createCenteredInsetDrawable(extracted, LEGACY_VISIBLE_RATIO)
                return DarkAdaptiveIconDrawable(DarkIconPlateDrawable(), fgDrawable, null, drawable)
            }
        }

        val needsAdjustment = stats.darkNeutralRatio >= 0.02f || stats.darkChromaticRatio >= 0.03f
        val fgDrawable = if (needsAdjustment) {
            val adjusted = withOwnedBitmap(renderDrawableFittedInSquare(drawable, innerSize)) { bitmap ->
                val pixels = IntArray(innerSize * innerSize)
                bitmap.getPixels(pixels, 0, innerSize, 0, 0, innerSize, innerSize)
                val modified = lightenExposedDarkPixels(
                    pixels = pixels,
                    size = innerSize,
                    forceAllDarkNeutral = stats.darkNeutralRatio >= 0.70f && stats.colorfulRatio < 0.12f,
                )
                if (!modified) return@withOwnedBitmap null
                bitmap.setPixels(pixels, 0, innerSize, 0, 0, innerSize, innerSize)
                BitmapDrawable(context.resources, bitmap)
            }
            createCenteredInsetDrawable(adjusted ?: drawable, LEGACY_VISIBLE_RATIO)
        } else {
            createCenteredInsetDrawable(drawable, LEGACY_VISIBLE_RATIO)
        }

        return DarkAdaptiveIconDrawable(DarkIconPlateDrawable(), fgDrawable, null, drawable)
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
            return fg
        }

        return withOwnedBitmap(renderDrawableToSquare(fg, renderSize)) { bitmap ->
            val pixels = IntArray(renderSize * renderSize)
            bitmap.getPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)
            val changed = lightenExposedDarkPixels(
                pixels = pixels,
                size = renderSize,
                forceAllDarkNeutral = forceAllDark,
            )
            if (!changed) return@withOwnedBitmap null
            bitmap.setPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)
            BitmapDrawable(context.resources, bitmap)
        } ?: fg
    }

    /**
     * Strips a baked-in uniform or single-hue-gradient square plate from a foreground or legacy
     * icon and returns a clean foreground ready for [DarkIconPlateDrawable], or `null` if the
     * drawable does not match a baked-in plate.
     */
    private fun extractBakedInPlate(
        context: Context,
        drawable: Drawable,
        renderSize: Int,
        inset: Int,
        bgDominantColor: Int?,
        preserveAspect: Boolean = false,
    ): Drawable? {
        val sourceBitmap = if (preserveAspect) {
            renderDrawableFittedInSquare(drawable, renderSize)
        } else {
            renderDrawableToSquare(drawable, renderSize)
        }
        return withOwnedBitmap(sourceBitmap) { bitmap ->
            val total = renderSize * renderSize
            val pixels = IntArray(total)
            bitmap.getPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)

            val minBound = inset.coerceIn(0, renderSize - 1)
            val maxBound = (renderSize - 1 - inset).coerceIn(minBound, renderSize - 1)
            val vpSize = (maxBound - minBound + 1).coerceAtLeast(1)
            val visibleTotal = vpSize * vpSize

            val scratch = DarkIconScratch.current()
            val flags = scratch.acquireFlags(total)
            val hsl = FloatArray(3)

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

                    flags[idx] = FLAG_PERIM.toByte()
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
            val fillRatio = opaqueCount.toFloat() / (bboxW * bboxH).coerceAtLeast(1).toFloat()
            val isPlateGeometry = coverage >= PLATE_COVERAGE_MIN &&
                bboxW >= vpSize * PLATE_BBOX_MIN &&
                bboxH >= vpSize * PLATE_BBOX_MIN &&
                (coverage >= 0.75f || fillRatio >= PLATE_FILL_RATIO_MIN) &&
                perimCount >= 24

            if (!isPlateGeometry) return@withOwnedBitmap null

            // Case A: Majority light neutral perimeter (baked-in white/light box).
            if (perimLightCount.toFloat() / perimCount.toFloat() >= 0.65f && perimLightCount > 0) {
                val lightColor = Color.rgb(
                    (perimLightR / perimLightCount).toInt(),
                    (perimLightG / perimLightCount).toInt(),
                    (perimLightB / perimLightCount).toInt(),
                )
                if (!stripUniformLightBorder(pixels, renderSize, lightColor, inset)) {
                    return@withOwnedBitmap null
                }
                clearTinyTrappedCounters(pixels, renderSize, lightColor, minBound, maxBound, matchDarkNeighbors = true)
                lightenExposedDarkPixels(pixels, renderSize, forceAllDarkNeutral = false)
                bitmap.setPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)
                return@withOwnedBitmap BitmapDrawable(context.resources, bitmap)
            }

            // Case B: Single-hue solid or smooth-gradient chromatic brand plate perimeter.
            if (perimChromCount.toFloat() / perimCount.toFloat() < 0.70f || perimChromCount == 0) {
                return@withOwnedBitmap null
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
                if ((flags[i].toInt() and FLAG_PERIM) == 0) continue
                val p = pixels[i]
                if (pixelChroma(p) >= 0.14f) {
                    ColorUtils.colorToHSL(p, hsl)
                    if (hueAngleDistance(hsl[0], meanHueDeg) <= 28f) coherentPerim++
                }
                if (manhattanRgb(p, pr, pg, pb) <= 45) uniformPerim++
            }
            if (coherentPerim.toFloat() / perimCount.toFloat() < 0.70f) {
                return@withOwnedBitmap null
            }
            val uniformPerimRatio = uniformPerim.toFloat() / perimCount.toFloat()

            val queue = scratch.acquireQueue(total)
            var head = 0
            var tail = 0

            fun matchesPlate(p: Int): Boolean {
                if (Color.alpha(p) < 32) return true
                if (manhattanRgb(p, pr, pg, pb) <= 45) return true
                val chroma = pixelChroma(p)
                if (chroma < 0.14f) return false
                ColorUtils.colorToHSL(p, hsl)
                return hueAngleDistance(hsl[0], meanHueDeg) <= 26f && abs(pixelLightness(p) - plateMeanL) <= 0.24f
            }

            fun tryEnqueue(idx: Int) {
                if ((flags[idx].toInt() and FLAG_REMOVED) != 0) return
                if (matchesPlate(pixels[idx])) {
                    flags[idx] = (flags[idx].toInt() or FLAG_REMOVED).toByte()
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
                if ((flags[i].toInt() and FLAG_PERIM) != 0) tryEnqueue(i)
            }

            while (head < tail) {
                val idx = queue[head++]
                val x = idx % renderSize
                val y = idx / renderSize
                if (x > 0) tryEnqueue(idx - 1)
                if (x + 1 < renderSize) tryEnqueue(idx + 1)
                if (y > 0) tryEnqueue(idx - renderSize)
                if (y + 1 < renderSize) tryEnqueue(idx + renderSize)
            }

            var remainingCount = 0
            var remainingNeutralCount = 0
            var remainingWhiteCount = 0
            var remainingDarkCount = 0

            for (y in minBound..maxBound) {
                val row = y * renderSize
                for (x in minBound..maxBound) {
                    val idx = row + x
                    if ((flags[idx].toInt() and FLAG_REMOVED) != 0) continue
                    val p = pixels[idx]
                    if (Color.alpha(p) < 48 || matchesPlate(p)) continue
                    remainingCount++
                    if (pixelChroma(p) <= 0.22f) {
                        remainingNeutralCount++
                        val l = pixelLightness(p)
                        if (l >= 0.72f) remainingWhiteCount++
                        if (l <= 0.30f) remainingDarkCount++
                    }
                }
            }

            val remainingViewportRatio = remainingCount.toFloat() / visibleTotal.toFloat()
            if (remainingCount == 0 || remainingViewportRatio < 0.025f || remainingViewportRatio > 0.68f) {
                return@withOwnedBitmap null
            }

            // Subcase B1: Neutral interior glyph on brand plate.
            if (remainingNeutralCount.toFloat() / remainingCount.toFloat() >= 0.65f) {
                val boosted = boostBrandColorForDarkPlate(plateAvgColor, hsl)
                val isDarkGlyphOnly =
                    remainingDarkCount > remainingWhiteCount && remainingWhiteCount < remainingCount / 5
                val isMixedLightAndDark =
                    remainingWhiteCount >= remainingCount / 6 && remainingDarkCount >= remainingCount / 14
                val ref = if (isDarkGlyphOnly) 0 else 255
                val fullDist = (abs(ref - pr) + abs(ref - pg) + abs(ref - pb)).coerceAtLeast(80)

                for (i in 0 until total) {
                    if ((flags[i].toInt() and FLAG_REMOVED) != 0) {
                        pixels[i] = Color.TRANSPARENT
                        continue
                    }
                    val p = pixels[i]
                    val a = Color.alpha(p)
                    if (a == 0) continue
                    if (matchesPlate(p)) {
                        pixels[i] = Color.TRANSPARENT
                        continue
                    }

                    val dist = manhattanRgb(p, pr, pg, pb)
                    if (pixelChroma(p) > 0.16f && dist < fullDist) {
                        val coverageFactor = ((dist - 45f) / (fullDist - 45f).coerceAtLeast(40f)).coerceIn(0f, 1f)
                        val outAlpha = (a * coverageFactor).roundToInt().coerceIn(0, 255)
                        pixels[i] = (outAlpha shl 24) or (boosted and 0x00FFFFFF)
                    } else {
                        val outRgb = shadeNeutralGlyphPixel(
                            brandColor = boosted,
                            fgLightness = pixelLightness(p),
                            isDarkGlyphOnly = isDarkGlyphOnly,
                            isMixedLightAndDark = isMixedLightAndDark,
                        )
                        pixels[i] = (a shl 24) or (outRgb and 0x00FFFFFF)
                    }
                }

                bitmap.setPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)
                return@withOwnedBitmap BitmapDrawable(context.resources, bitmap)
            }

            // Subcase B2: Colorful artwork on a flat uniform pastel plate or bg-matching solid box.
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
                    if ((flags[i].toInt() and FLAG_REMOVED) != 0) {
                        pixels[i] = Color.TRANSPARENT
                    }
                }
                featherBoundaryFringe(pixels, flags, FLAG_REMOVED, renderSize, pr, pg, pb)
                clearTinyTrappedCounters(pixels, renderSize, plateAvgColor, minBound, maxBound, matchDarkNeighbors = false)
                lightenExposedDarkPixels(pixels, renderSize, forceAllDarkNeutral = false)
                bitmap.setPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)
                return@withOwnedBitmap BitmapDrawable(context.resources, bitmap)
            }

            null
        }
    }

    private fun clearTinyTrappedCounters(
        pixels: IntArray,
        size: Int,
        plateColor: Int,
        minBound: Int,
        maxBound: Int,
        matchDarkNeighbors: Boolean,
    ) {
        val total = size * size
        val vpArea = (maxBound - minBound + 1).coerceAtLeast(1).let { it * it }
        val maxDarkCounterPixels = (vpArea * 0.025f).roundToInt().coerceAtLeast(16)
        val maxTinyHolePixels = (vpArea * 0.006f).roundToInt().coerceAtLeast(8)
        val pr = Color.red(plateColor)
        val pg = Color.green(plateColor)
        val pb = Color.blue(plateColor)

        val scratch = DarkIconScratch.current()
        val visited = scratch.acquireFlags(total)
        val queue = scratch.acquireQueue(total)

        for (y in minBound..maxBound) {
            val row = y * size
            for (x in minBound..maxBound) {
                val startIdx = row + x
                if (visited[startIdx] != 0.toByte()) continue
                val sp = pixels[startIdx]
                if (Color.alpha(sp) < 128 || manhattanRgb(sp, pr, pg, pb) > 34) continue

                var head = 0
                var tail = 0
                visited[startIdx] = 1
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
                        if (Color.alpha(np) < 32) {
                            touchesTransparent = true
                            return
                        }
                        if (manhattanRgb(np, pr, pg, pb) <= 34) {
                            if (visited[nIdx] == 0.toByte()) {
                                visited[nIdx] = 1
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

                val isDarkLetterCounter = matchDarkNeighbors &&
                    tail <= maxDarkCounterPixels &&
                    borderSamples >= 6 &&
                    darkBorderSamples.toFloat() / borderSamples.toFloat() >= 0.72f
                val isTinyTrappedHole = tail <= maxTinyHolePixels && borderSamples >= 6
                if (!touchesTransparent && (isDarkLetterCounter || isTinyTrappedHole)) {
                    for (k in 0 until tail) {
                        pixels[queue[k]] = Color.TRANSPARENT
                    }
                }
            }
        }
    }

    private fun stripUniformLightBorder(
        pixels: IntArray,
        size: Int,
        borderColor: Int,
        inset: Int,
    ): Boolean {
        val total = size * size
        val scratch = DarkIconScratch.current()
        val flags = scratch.acquireFlags(total)
        val queue = scratch.acquireQueue(total)
        var head = 0
        var tail = 0

        val br = Color.red(borderColor)
        val bg = Color.green(borderColor)
        val bb = Color.blue(borderColor)

        fun tryEnqueue(x: Int, y: Int) {
            val idx = y * size + x
            if ((flags[idx].toInt() and FLAG_REMOVED) != 0) return
            val p = pixels[idx]
            if (Color.alpha(p) < 32 || manhattanRgb(p, br, bg, bb) <= 34) {
                flags[idx] = FLAG_REMOVED.toByte()
                queue[tail++] = idx
            }
        }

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
            val x = idx % size
            val y = idx / size
            if (x > 0) tryEnqueue(x - 1, y)
            if (x + 1 < size) tryEnqueue(x + 1, y)
            if (y > 0) tryEnqueue(x, y - 1)
            if (y + 1 < size) tryEnqueue(x, y + 1)
        }

        var visibleTotal = 0
        var visibleRemaining = 0
        for (y in minBound..maxBound) {
            val rowOffset = y * size
            for (x in minBound..maxBound) {
                visibleTotal++
                val idx = rowOffset + x
                if ((flags[idx].toInt() and FLAG_REMOVED) == 0 && Color.alpha(pixels[idx]) >= 32) {
                    visibleRemaining++
                }
            }
        }
        if (visibleTotal == 0) return false
        val remainingRatio = visibleRemaining.toFloat() / visibleTotal.toFloat()
        if (remainingRatio < 0.03f || remainingRatio > 0.88f) {
            return false
        }

        for (idx in 0 until total) {
            if ((flags[idx].toInt() and FLAG_REMOVED) != 0) {
                pixels[idx] = Color.TRANSPARENT
            }
        }
        featherBoundaryFringe(pixels, flags, FLAG_REMOVED, size, br, bg, bb)
        return true
    }

    private fun projectBackgroundOntoNeutralGlyph(
        context: Context,
        bg: Drawable,
        fg: Drawable,
        fgStats: FgStats,
        dominantBgColor: Int,
        renderSize: Int,
    ): Drawable {
        val total = renderSize * renderSize
        val bgPixels = IntArray(total)
        val bgBitmap = renderDrawableToSquare(bg, renderSize)
        try {
            bgBitmap.getPixels(bgPixels, 0, renderSize, 0, 0, renderSize, renderSize)
        } finally {
            bgBitmap.recycle()
        }

        return withOwnedBitmap(renderDrawableToSquare(fg, renderSize)) { fgBitmap ->
            val fgPixels = IntArray(total)
            fgBitmap.getPixels(fgPixels, 0, renderSize, 0, 0, renderSize, renderSize)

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

                val outRgb = if (pixelChroma(fp) >= 0.26f) {
                    if (colorHueDistance(fp, brandColor, hsl) > 35f) fp else 0xFF1A1A1D.toInt()
                } else {
                    shadeNeutralGlyphPixel(
                        brandColor = brandColor,
                        fgLightness = pixelLightness(fp),
                        isDarkGlyphOnly = isDarkGlyphOnly,
                        isMixedLightAndDark = isMixedLightAndDark,
                    )
                }

                fgPixels[i] = (fa shl 24) or (outRgb and 0x00FFFFFF)
            }

            fgBitmap.setPixels(fgPixels, 0, renderSize, 0, 0, renderSize, renderSize)
            BitmapDrawable(context.resources, fgBitmap)
        } ?: fg
    }

    /**
     * Lightens solid opaque dark-neutral and ultra-dark chromatic shapes exposed to the
     * transparent foreground surround (plus their 1px anti-aliasing fringe) while leaving
     * interior dark artwork details and soft semi-transparent drop shadows untouched.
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
                val l = pixelLightness(p)
                if (pixelChroma(p) <= 0.18f && l <= 0.42f) {
                    pixels[i] = liftDarkNeutralPixel(a, l)
                    modified = true
                }
            }
            return modified
        }

        val scratch = DarkIconScratch.current()
        val flags = scratch.acquireFlags(total)
        val queue = scratch.acquireQueue(total)
        var head = 0
        var tail = 0

        for (i in 0 until total) {
            val p = pixels[i]
            if (Color.alpha(p) < 200) continue
            val chroma = pixelChroma(p)
            val l = pixelLightness(p)
            if (chroma <= 0.17f && l <= 0.34f) {
                flags[i] = FLAG_DARK_NEUTRAL.toByte()
            } else if (chroma > 0.17f && pixelValue(p) < 0.34f && l < 0.24f) {
                flags[i] = FLAG_DARK_CHROMATIC.toByte()
            }
        }

        val darkMask = FLAG_DARK_NEUTRAL or FLAG_DARK_CHROMATIC
        for (y in 0 until size) {
            val row = y * size
            for (x in 0 until size) {
                val idx = row + x
                if ((flags[idx].toInt() and darkMask) == 0) continue
                val touchesTransparent = x == 0 || x == size - 1 || y == 0 || y == size - 1 ||
                    Color.alpha(pixels[idx - 1]) < 160 ||
                    Color.alpha(pixels[idx + 1]) < 160 ||
                    Color.alpha(pixels[idx - size]) < 160 ||
                    Color.alpha(pixels[idx + size]) < 160
                if (touchesTransparent) {
                    flags[idx] = (flags[idx].toInt() or FLAG_EXPOSED).toByte()
                    queue[tail++] = idx
                }
            }
        }

        while (head < tail) {
            val idx = queue[head++]
            val x = idx % size
            val y = idx / size

            fun visitNeighbor(nIdx: Int) {
                val f = flags[nIdx].toInt()
                if ((f and darkMask) != 0 && (f and FLAG_EXPOSED) == 0) {
                    flags[nIdx] = (f or FLAG_EXPOSED).toByte()
                    queue[tail++] = nIdx
                }
            }

            if (x > 0) visitNeighbor(idx - 1)
            if (x + 1 < size) visitNeighbor(idx + 1)
            if (y > 0) visitNeighbor(idx - size)
            if (y + 1 < size) visitNeighbor(idx + size)
        }

        if (tail == 0) return false

        // Mark 1px semi-transparent anti-aliasing fringe directly bordering exposed solid shapes.
        for (y in 0 until size) {
            val row = y * size
            for (x in 0 until size) {
                val idx = row + x
                if ((flags[idx].toInt() and FLAG_EXPOSED) != 0) continue
                val p = pixels[idx]
                val a = Color.alpha(p)
                if (a !in 20..199) continue
                val chroma = pixelChroma(p)
                val l = pixelLightness(p)
                val isDarkFringe = (chroma <= 0.17f && l <= 0.34f) ||
                    (chroma > 0.17f && pixelValue(p) < 0.34f && l < 0.24f)
                if (!isDarkFringe) continue
                val touchesExposed = (x > 0 && (flags[idx - 1].toInt() and FLAG_EXPOSED) != 0) ||
                    (x + 1 < size && (flags[idx + 1].toInt() and FLAG_EXPOSED) != 0) ||
                    (y > 0 && (flags[idx - size].toInt() and FLAG_EXPOSED) != 0) ||
                    (y + 1 < size && (flags[idx + size].toInt() and FLAG_EXPOSED) != 0)
                if (touchesExposed) {
                    val kind = if (chroma <= 0.17f) FLAG_DARK_NEUTRAL else FLAG_DARK_CHROMATIC
                    flags[idx] = (kind or FLAG_AA_FRINGE).toByte()
                }
            }
        }

        for (i in 0 until total) {
            val f = flags[i].toInt()
            if ((f and (FLAG_EXPOSED or FLAG_AA_FRINGE)) == 0) continue
            val p = pixels[i]
            val a = Color.alpha(p)
            pixels[i] = if ((f and FLAG_DARK_CHROMATIC) != 0) {
                val lifted = boostBrandColorForDarkPlate(p, hsl)
                (a shl 24) or (lifted and 0x00FFFFFF)
            } else {
                liftDarkNeutralPixel(a, pixelLightness(p))
            }
            modified = true
        }

        return modified
    }

    private fun createDarkenedStructuredBackground(
        context: Context,
        bg: Drawable,
        renderSize: Int,
    ): Drawable {
        return withOwnedBitmap(renderDrawableToSquare(bg, renderSize)) { bitmap ->
            val total = renderSize * renderSize
            val pixels = IntArray(total)
            bitmap.getPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)

            val hsl = FloatArray(3)
            for (i in 0 until total) {
                val p = pixels[i]
                val a = Color.alpha(p)
                if (a == 0) continue
                ColorUtils.colorToHSL(p, hsl)
                hsl[1] = min(hsl[1] * 0.65f, 0.55f)
                hsl[2] = (0.10f + hsl[2] * 0.26f).coerceIn(0.10f, 0.32f)
                val darkened = ColorUtils.HSLToColor(hsl)
                pixels[i] = (a shl 24) or (darkened and 0x00FFFFFF)
            }

            bitmap.setPixels(pixels, 0, renderSize, 0, 0, renderSize, renderSize)
            BitmapDrawable(context.resources, bitmap)
        } ?: DarkIconPlateDrawable()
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
}
