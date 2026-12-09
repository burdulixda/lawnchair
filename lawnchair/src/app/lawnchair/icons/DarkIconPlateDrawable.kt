package app.lawnchair.icons

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import kotlin.math.roundToInt

/**
 * Vertical charcoal gradient plate modeled after dark-mode app icon backgrounds.
 *
 * The gradient spans the inner 72/108 visible adaptive icon viewport (1/6 inset top & bottom)
 * and clamps smoothly across the outer 18dp bleed area so the full contrast range is visible
 * within any launcher icon mask shape.
 */
class DarkIconPlateDrawable(
    private val topColor: Int = DEFAULT_TOP_COLOR,
    private val bottomColor: Int = DEFAULT_BOTTOM_COLOR,
) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val state = PlateState(topColor, bottomColor)

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val height = bounds.height().toFloat()
        if (height <= 0f) {
            paint.shader = null
            paint.color = topColor
            return
        }
        val inset = height / 6f
        paint.shader = LinearGradient(
            bounds.left.toFloat(),
            bounds.top + inset,
            bounds.left.toFloat(),
            bounds.bottom - inset,
            topColor,
            bottomColor,
            Shader.TileMode.CLAMP,
        )
    }

    override fun draw(canvas: Canvas) {
        canvas.drawRect(bounds, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = if (paint.alpha < 255) {
        PixelFormat.TRANSLUCENT
    } else {
        PixelFormat.OPAQUE
    }

    override fun getConstantState(): ConstantState = state

    private class PlateState(
        private val topColor: Int,
        private val bottomColor: Int,
    ) : ConstantState() {
        override fun newDrawable(): Drawable = DarkIconPlateDrawable(topColor, bottomColor)
        override fun getChangingConfigurations(): Int = 0
    }

    companion object {
        const val DEFAULT_TOP_COLOR = 0xFF313134.toInt()
        const val DEFAULT_BOTTOM_COLOR = 0xFF161618.toInt()

        /** Evaluates the default vertical plate gradient at normalized position [t] in `0f..1f`. */
        internal fun interpolateDefaultPlateColor(t: Float): Int {
            val clamped = t.coerceIn(0f, 1f)
            val r = (Color.red(DEFAULT_TOP_COLOR) + (Color.red(DEFAULT_BOTTOM_COLOR) - Color.red(DEFAULT_TOP_COLOR)) * clamped).roundToInt()
            val g = (Color.green(DEFAULT_TOP_COLOR) + (Color.green(DEFAULT_BOTTOM_COLOR) - Color.green(DEFAULT_TOP_COLOR)) * clamped).roundToInt()
            val b = (Color.blue(DEFAULT_TOP_COLOR) + (Color.blue(DEFAULT_BOTTOM_COLOR) - Color.blue(DEFAULT_TOP_COLOR)) * clamped).roundToInt()
            return Color.rgb(r, g, b)
        }
    }
}
