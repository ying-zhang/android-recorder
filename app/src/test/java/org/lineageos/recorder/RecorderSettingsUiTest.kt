/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import android.content.res.Configuration
import android.net.Uri
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.MaterialColors
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.lineageos.recorder.models.Recording
import org.lineageos.recorder.utils.PreferencesManager
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = RecorderApplication::class)
class RecorderSettingsUiTest {
    @After fun resetTheme() {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    @Test fun settingsUseARegularWindowWithAllSections() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        activity.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsFloating)).use {
            assertFalse(it.getBoolean(0, false))
        }
        assertNotNull(activity.findViewById<android.view.View>(R.id.settingsRoot))
        assertEquals(8, activity.findViewById<android.widget.LinearLayout>(R.id.settingsSections).childCount)
        fun allText(view: android.view.View): List<String> = when (view) {
            is android.widget.TextView -> listOf(view.text.toString())
            is android.view.ViewGroup -> (0 until view.childCount).flatMap { allText(view.getChildAt(it)) }
            else -> emptyList()
        }
        val text = allText(activity.findViewById(R.id.settingsRoot)).joinToString(" | ")
        assertFalse(text.contains("Recent safety copies"))
        assertFalse(text.contains("Tag recording location"))
        val requested = activity.packageManager.getPackageInfo(activity.packageName,
            android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertFalse(requested.any { it.endsWith("_LOCATION") })
        controller.pause().stop().destroy()
    }

    @Test fun explicitDarkThemeKeepsReadableSettings() {
        val preferences = PreferencesManager(RuntimeEnvironment.getApplication())
        preferences.themeMode = AppCompatDelegate.MODE_NIGHT_YES
        AppCompatDelegate.setDefaultNightMode(preferences.themeMode)
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        assertEquals(Configuration.UI_MODE_NIGHT_YES,
            activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        assertReadableText(activity)
        controller.pause().stop().destroy()
    }

    @Test fun explicitLightThemeKeepsReadableSettings() {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        assertEquals(Configuration.UI_MODE_NIGHT_NO,
            activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        assertReadableText(activity)
        controller.pause().stop().destroy()
    }

    private fun assertReadableText(activity: SettingsActivity) {
        val background = MaterialColors.getColor(activity, com.google.android.material.R.attr.colorSurface, 0)
        for (attribute in intArrayOf(com.google.android.material.R.attr.colorOnSurface,
                com.google.android.material.R.attr.colorOnSurfaceVariant)) {
            assertTrue(ColorUtils.calculateContrast(MaterialColors.getColor(activity, attribute, 0), background) >= 4.5)
        }
        assertEquals(2, activity.resources.getStringArray(R.array.recorder_theme_modes).size)
    }

    @Test fun legacyDefaultFilenameMigratesWithoutChangingCustomTemplates() {
        val context = RuntimeEnvironment.getApplication()
        val stored = context.getSharedPreferences("preferences", android.content.Context.MODE_PRIVATE)
        stored.edit().putString("filename_template", "{loc}_{yyyy}{MM}{dd}_{HH}{mm}{ss}").commit()
        val preferences = PreferencesManager(context)
        assertEquals("{yy}{MM}{dd}_{HH}{mm}{ss}_{EEE}", preferences.fileNameTemplate)
        assertEquals(preferences.fileNameTemplate, stored.getString("filename_template", null))
        preferences.fileNameTemplate = "Meeting_{yyyy}{MM}{dd}"
        assertEquals("Meeting_{yyyy}{MM}{dd}", preferences.fileNameTemplate)
    }

    @Test fun oldSystemThemeIsConvertedToAnExplicitMode() {
        val context = RuntimeEnvironment.getApplication()
        val stored = context.getSharedPreferences("preferences", android.content.Context.MODE_PRIVATE)
        stored.edit().putInt("theme_mode", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM).commit()
        val mode = PreferencesManager(context).themeMode
        assertTrue(mode == AppCompatDelegate.MODE_NIGHT_NO || mode == AppCompatDelegate.MODE_NIGHT_YES)
        assertEquals(mode, stored.getInt("theme_mode", 0))
    }

    @Test fun listHasNoSearchAndOpeningARecordingDoesNotRequestAutoplay() {
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        val activity = controller.get()
        val menu = android.widget.PopupMenu(activity, activity.findViewById(R.id.toolbar)).menu
        activity.onCreateOptionsMenu(menu)
        assertEquals(3, menu.size())
        activity.onPlay(Recording(Uri.parse("content://media/external/audio/media/1"),
            "meeting.m4a", Date(), 4200))
        val intent = shadowOf(activity).nextStartedActivity
        assertEquals(PlaybackActivity::class.java.name, intent.component?.className)
        assertFalse(intent.getBooleanExtra(PlaybackActivity.EXTRA_AUTOPLAY, true))
        controller.pause().stop().destroy()
    }
    @Test fun libraryCardsAreReadableInBothThemesAndLongPressSelectsWithoutPlaying() {
        for (mode in listOf(AppCompatDelegate.MODE_NIGHT_YES, AppCompatDelegate.MODE_NIGHT_NO)) {
            AppCompatDelegate.setDefaultNightMode(mode)
            val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
            val activity = controller.get()
            AudioLibrary(activity).save(AudioLibrary.FAVORITES, listOf(Track("content://test/a", "a.mp3")))
            val tabs = activity.findViewById<com.google.android.material.tabs.TabLayout>(R.id.libraryTabs)
            tabs.selectTab(tabs.getTabAt(2))
            val list = activity.findViewById<android.widget.ListView>(R.id.libraryItems)
            fun card() = list.adapter.getView(0, null, list).findViewById<android.view.View>(R.id.recordingCard)
            card().performClick()
            val track = card()
            val title = track.findViewById<android.widget.TextView>(R.id.titleTextView)
            assertEquals("a.mp3", title.text.toString())
            val background = MaterialColors.getColor(track, com.google.android.material.R.attr.colorTertiaryContainer)
            assertTrue(ColorUtils.calculateContrast(title.currentTextColor, background) >= 4.5)
            assertTrue(track.performLongClick())
            assertTrue(card().isSelected)
            assertNull(shadowOf(activity).nextStartedActivity)
            controller.pause().stop().destroy()
        }
    }
}
