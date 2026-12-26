/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.color.MaterialColors
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = RecorderApplication::class)
class PlaybackSpeedUiTest {
    @After fun resetSession() {
        PlaybackSession.stop()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    @Test fun lightThemeHighlightsOnlyTheCurrentSpeed() = checkSpeedSelection(AppCompatDelegate.MODE_NIGHT_NO)

    @Test fun darkThemeHighlightsOnlyTheCurrentSpeed() = checkSpeedSelection(AppCompatDelegate.MODE_NIGHT_YES)

    private fun checkSpeedSelection(theme: Int) {
        AppCompatDelegate.setDefaultNightMode(theme)
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://media/external/audio/media/123")
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, uri),
            ShadowMediaPlayer.MediaInfo(60_000, -1))
        val intent = Intent(context, PlaybackActivity::class.java)
            .putExtra(PlaybackActivity.EXTRA_URI, uri.toString())
            .putExtra(PlaybackActivity.EXTRA_TITLE, "Recording.m4a")
        val controller = Robolectric.buildActivity(PlaybackActivity::class.java, intent).setup()
        PlaybackSession.setWaveform(floatArrayOf(0f))
        shadowOf(PlaybackSession.player!!).apply {
            setState(ShadowMediaPlayer.State.PREPARED)
            invokePreparedListener()
        }
        var group = controller.get().findViewById<MaterialButtonToggleGroup>(R.id.speedOptions)
        assertEquals(listOf("0.5×", "0.75×", "1.0×", "1.5×", "2.0×"),
            (0 until group.childCount).map { (group.getChildAt(it) as MaterialButton).text.toString() })
        assertSelection(group, 2)
        for ((index, speed) in listOf(0.5f, 0.75f, 1f, 1.5f, 2f).withIndex()) {
            val button = group.getChildAt(index) as MaterialButton
            button.performClick()
            assertEquals(speed, PlaybackSession.speed)
            assertSelection(group, index)
            button.performClick()
            assertSelection(group, index)
            assertFalse(PlaybackSession.isPlaying())
        }
        // Configuration changes keep the session's selection instead of restoring stale button IDs.
        controller.recreate()
        group = controller.get().findViewById(R.id.speedOptions)
        assertSelection(group, 4)
        assertEquals(2f, PlaybackSession.speed)
        assertFalse(PlaybackSession.isPlaying())
        controller.pause().stop().destroy()
    }

    private fun assertSelection(group: MaterialButtonToggleGroup, selected: Int) {
        assertEquals(1, group.checkedButtonIds.size)
        for (index in 0 until group.childCount) {
            val button = group.getChildAt(index) as MaterialButton
            val checked = index == selected
            assertEquals(checked, button.isChecked)
            val background = button.backgroundTintList!!.getColorForState(button.drawableState, Color.MAGENTA)
            assertEquals(if (checked) MaterialColors.getColor(button,
                com.google.android.material.R.attr.colorPrimary) else Color.TRANSPARENT, background)
            assertEquals(MaterialColors.getColor(button, if (checked)
                com.google.android.material.R.attr.colorOnPrimary else
                com.google.android.material.R.attr.colorOnSurface), button.currentTextColor)
        }
    }
}
