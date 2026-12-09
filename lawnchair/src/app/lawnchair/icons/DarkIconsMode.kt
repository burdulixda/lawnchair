package app.lawnchair.icons

object DarkIconsMode {
    const val OFF = "off"
    const val FOLLOW_THEME = "auto"
    const val ALWAYS = "always"

    fun isActive(mode: String, isDarkTheme: Boolean): Boolean = when (mode) {
        ALWAYS -> true
        FOLLOW_THEME -> isDarkTheme
        else -> false
    }
}
