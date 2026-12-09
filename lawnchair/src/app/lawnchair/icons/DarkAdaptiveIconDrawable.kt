package app.lawnchair.icons

import android.content.res.Resources
import android.graphics.ColorFilter
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper

/**
 * [CustomAdaptiveIconDrawable] carrying a reference to the pre-darkened [originalIcon] so that
 * forced-monochrome icon theming can derive its mask from the untouched source artwork rather
 * than sampling the darkened plate/foreground.
 */
internal class DarkAdaptiveIconDrawable(
    backgroundDrawable: Drawable?,
    foregroundDrawable: Drawable?,
    monochromeDrawable: Drawable?,
    val originalIcon: AdaptiveIconDrawable,
) : CustomAdaptiveIconDrawable(
    backgroundDrawable,
    foregroundDrawable,
    monochromeDrawable,
)

/**
 * [DrawableWrapper] that preserves a [ColorFilter] across [ConstantState.newDrawable] clones.
 *
 * Used for live-ticking clock hand layers so [com.android.launcher3.icons.ClockDrawableWrapper]'s
 * `ClockIconDrawable` retains dark-mode hand contrast after cloning the underlying `LayerDrawable`.
 */
internal class ColorFilteredDrawableWrapper(
    drawable: Drawable,
    private val persistentFilter: ColorFilter,
) : DrawableWrapper(drawable.mutate().apply { colorFilter = persistentFilter }) {

    private val state = FilteredState(drawable.constantState, persistentFilter)

    override fun getConstantState(): ConstantState? = state.takeIf { it.innerState != null }

    private class FilteredState(
        val innerState: ConstantState?,
        private val filter: ColorFilter,
    ) : ConstantState() {
        override fun newDrawable(): Drawable = newDrawable(null)

        override fun newDrawable(res: Resources?): Drawable {
            val inner = innerState?.newDrawable(res)
                ?: throw IllegalStateException("Wrapped drawable has no ConstantState")
            return ColorFilteredDrawableWrapper(inner, filter)
        }

        override fun getChangingConfigurations(): Int = innerState?.changingConfigurations ?: 0
    }
}
