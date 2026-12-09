package app.lawnchair.icons

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * Vertical charcoal gradient plate modeled after iOS dark-mode app icon backgrounds.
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
    private var state = PlateState(topColor, bottomColor)

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        updateShader(bounds)
    }

    private fun updateShader(bounds: Rect) {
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
        if (paint.shader == null && bounds.height() > 0) {
            updateShader(bounds)
        }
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
    override fun getOpacity(): Int = PixelFormat.OPAQUE

    override fun getConstantState(): ConstantState = state

    override fun mutate(): Drawable {
        state = PlateState(topColor, bottomColor)
        return this
    }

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
    }
}
