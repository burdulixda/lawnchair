package app.lawnchair.icons

import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.AdaptiveIconDrawable
import android.util.Log
import app.lawnchair.icons.shape.IconShape
import app.lawnchair.icons.shape.PathShapeDelegate
import app.lawnchair.preferences.PreferenceChangeListener
import app.lawnchair.preferences.PreferenceManager
import app.lawnchair.preferences2.PreferenceManager2
import app.lawnchair.preferences2.firstCached
import app.lawnchair.theme.ThemeProvider
import app.lawnchair.ui.preferences.components.ThemeChoice
import com.android.launcher3.LauncherPrefs
import com.android.launcher3.concurrent.annotations.Ui
import com.android.launcher3.dagger.ApplicationContext
import com.android.launcher3.dagger.LauncherAppSingleton
import com.android.launcher3.graphics.ThemeManager
import com.android.launcher3.icons.BaseIconFactory
import com.android.launcher3.icons.BitmapInfo
import com.android.launcher3.icons.IconThemeController
import com.android.launcher3.icons.SourceHint
import com.android.launcher3.icons.ThemedBitmap
import com.android.launcher3.icons.mono.MonoIconThemeController
import com.android.launcher3.icons.mono.ThemedIconDrawable
import com.android.launcher3.util.DaggerSingletonTracker
import com.android.launcher3.util.DisplayController
import com.android.launcher3.util.LooperExecutor
import javax.inject.Inject
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.plus

@LauncherAppSingleton
class LawnchairThemeManager
@Inject
constructor(
    @ApplicationContext private val context: Context,
    @Ui private val uiExecutor: LooperExecutor,
    private val prefs: LauncherPrefs,
    private val iconControllerFactory: IconControllerFactory,
    private val lifecycle: DaggerSingletonTracker,
    private val prefs2: PreferenceManager2,
    private val prefs1: PreferenceManager,
    private val themeProvider: ThemeProvider,
) : ThemeManager(
    context,
    uiExecutor,
    prefs,
    iconControllerFactory,
    lifecycle,
) {
    private val statePrefs1 = listOf(
        prefs1.wrapAdaptiveIcons,
        prefs1.transparentIconBackground,
        prefs1.shadowBGIcons,
        prefs1.coloredBackgroundLightness,
        prefs1.forceIconMonochrome,
        prefs1.launcherTheme,
    )

    // Observed separately from statePrefs1 so switching e.g. Off <-> Follow theme while in Light
    // mode does not invalidate the icon cache unless the resolved isDarkIconsActive bit flips.
    private val observedPrefs1 = statePrefs1 + prefs1.darkIconsMode

    private val prefListener = PreferenceChangeListener {
        uiExecutor.execute { verifyIconState() }
    }

    @Volatile
    private var isSystemNightMode: Boolean = isNightModeActive(context)

    val isDarkIconsActive: Boolean
        get() = DarkIconsMode.isActive(
            mode = prefs1.darkIconsMode.get(),
            isDarkTheme = resolveIsDarkTheme(),
        )

    override var iconState = parseIconStateV2(null)

    init {
        val scope = MainScope() + CoroutineName("LawnchairThemeManager")
        merge(
            prefs2.iconShape.get(),
            prefs2.customIconShape.get(),
            prefs2.folderShape.get(),
            prefs2.customFolderShape.get(),
        ).onEach { verifyIconState() }
            .launchIn(scope)

        val colorSchemeChangeListener = object : ThemeProvider.ColorSchemeChangeListener {
            @Volatile
            private var isDestroyed = false

            override fun onColorSchemeChanged() {
                synchronized(this) {
                    if (isDestroyed) return
                    uiExecutor.execute {
                        synchronized(this) {
                            if (isDestroyed) return@execute
                            verifyIconState()
                        }
                    }
                }
            }

            fun destroy() {
                synchronized(this) {
                    isDestroyed = true
                    themeProvider.removeListener(this)
                }
            }
        }
        themeProvider.addListener(colorSchemeChangeListener)

        val displayController = DisplayController.INSTANCE.get(context)
        val displayInfoChangeListener = DisplayController.DisplayInfoChangeListener { displayContext, _, flags ->
            if (flags and DisplayController.CHANGE_NIGHT_MODE != 0) {
                isSystemNightMode = isNightModeActive(displayContext)
                uiExecutor.execute { verifyIconState() }
            }
        }
        displayController.addChangeListener(displayInfoChangeListener)

        observedPrefs1.forEach { it.addListener(prefListener) }

        lifecycle.addCloseable {
            colorSchemeChangeListener.destroy()
            scope.cancel()
            displayController.removeChangeListener(displayInfoChangeListener)
            observedPrefs1.forEach { it.removeListener(prefListener) }
        }
    }

    override fun verifyIconState() {
        val newState = parseIconStateV2(iconState)
        if (newState == iconState) return
        iconState = newState

        listeners.forEach { it.onThemeChanged() }
    }

    private fun prefs1State(): String = statePrefs1.joinToString(",") { it.get().toString() }

    private fun isNightModeActive(ctx: Context): Boolean = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES

    private fun resolveIsDarkTheme(): Boolean = when (prefs1.launcherTheme.get()) {
        ThemeChoice.LIGHT -> false
        ThemeChoice.DARK -> true
        else -> isSystemNightMode
    }

    private fun parseIconStateV2(oldState: IconState?): IconState {
        val currentAppShape: IconShape = try {
            prefs2.iconShape.firstCached()
        } catch (e: Exception) {
            Log.d(TAG, "Error getting icon shape", e)
            IconShape.Circle
        }

        val currentFolderShape: IconShape = try {
            prefs2.folderShape.firstCached()
        } catch (e: Exception) {
            Log.d(TAG, "Error getting folder shape", e)
            IconShape.Circle
        }

        val currentPrefs1State = prefs1State()
        val appShapeKey = currentAppShape.getHashString() + currentPrefs1State
        val folderShapeKey = currentFolderShape.getHashString() + currentPrefs1State
        val themeController = iconControllerFactory.createThemeController()?.let {
            if (prefs1.forceIconMonochrome.get()) {
                FORCED_MONO_THEME_CONTROLLER
            } else {
                MONO_THEME_CONTROLLER
            }
        }
        val themedColorsKey =
            if (themeController != null) {
                ThemedIconDrawable.getColors(context).joinToString(",")
            } else {
                ""
            }
        val darkIconsActive = isDarkIconsActive
        val combinedKey = "$appShapeKey:$folderShapeKey:$themedColorsKey:di=$darkIconsActive"

        val appShape =
            if (oldState != null && (oldState.iconShape as? PathShapeDelegate)?.iconShape == currentAppShape) {
                oldState.iconShape
            } else {
                PathShapeDelegate(currentAppShape)
            }

        val folderShape =
            if (oldState != null && (oldState.folderShape as? PathShapeDelegate)?.iconShape == currentFolderShape) {
                oldState.folderShape
            } else {
                PathShapeDelegate(currentFolderShape)
            }

        return IconState(
            iconMask = combinedKey,
            folderRadius = 1f,
            shapeRadius = 1f,
            themeController = themeController,
            iconShape = appShape,
            folderShape = folderShape,
        )
    }
}

/**
 * Unwraps [DarkAdaptiveIconDrawable] to its pre-darkened source icon before delegating so forced
 * monochrome masks are generated from the original artwork rather than the darkened variant.
 */
private class UnwrappingIconThemeController(
    private val delegate: IconThemeController,
) : IconThemeController by delegate {
    override fun createThemedBitmap(
        icon: AdaptiveIconDrawable,
        info: BitmapInfo,
        factory: BaseIconFactory,
        sourceHint: SourceHint?,
    ): ThemedBitmap? {
        val sourceIcon = if (icon is DarkAdaptiveIconDrawable) {
            icon.originalIcon as? AdaptiveIconDrawable ?: factory.wrapToAdaptiveIcon(icon.originalIcon)
        } else {
            icon
        }
        return delegate.createThemedBitmap(
            icon = sourceIcon,
            info = info,
            factory = factory,
            sourceHint = sourceHint,
        )
    }

    override fun createThemedAdaptiveIcon(
        context: Context,
        originalIcon: AdaptiveIconDrawable,
        info: BitmapInfo?,
    ): AdaptiveIconDrawable? {
        val sourceIcon = (originalIcon as? DarkAdaptiveIconDrawable)?.originalIcon as? AdaptiveIconDrawable
            ?: originalIcon
        return delegate.createThemedAdaptiveIcon(
            context = context,
            originalIcon = sourceIcon,
            info = info,
        )
    }
}

// Reuse controllers to allow the equality check in verifyIconState.
private val MONO_THEME_CONTROLLER = MonoIconThemeController()
private val FORCED_MONO_THEME_CONTROLLER: IconThemeController =
    UnwrappingIconThemeController(MonoIconThemeController(shouldForceThemeIcon = true))
private const val TAG = "LawnchairThemeManager"
