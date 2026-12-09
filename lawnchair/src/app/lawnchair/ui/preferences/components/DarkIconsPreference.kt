package app.lawnchair.ui.preferences.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.lawnchair.icons.DarkIconsMode
import app.lawnchair.preferences.getAdapter
import app.lawnchair.preferences.preferenceManager
import app.lawnchair.ui.preferences.components.controls.ListPreference
import app.lawnchair.ui.preferences.components.controls.ListPreferenceEntry
import com.android.launcher3.R

val darkIconsEntries = listOf(
    ListPreferenceEntry(DarkIconsMode.OFF) { stringResource(id = R.string.dark_icons_off_label) },
    ListPreferenceEntry(DarkIconsMode.FOLLOW_THEME) { stringResource(id = R.string.dark_icons_auto_label) },
    ListPreferenceEntry(DarkIconsMode.ALWAYS) { stringResource(id = R.string.dark_icons_always_label) },
)

@Composable
fun DarkIconsPreference(
    modifier: Modifier = Modifier,
) {
    ListPreference(
        adapter = preferenceManager().darkIconsMode.getAdapter(),
        entries = darkIconsEntries,
        label = stringResource(id = R.string.dark_icons_title),
        modifier = modifier,
    )
}
