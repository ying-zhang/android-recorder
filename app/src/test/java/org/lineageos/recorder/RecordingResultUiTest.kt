/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.appcompat.app.AlertDialog
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.lineageos.recorder.models.UiStatus
import org.lineageos.recorder.repository.RecordingResults
import org.lineageos.recorder.utils.PreferencesManager
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = RecorderApplication::class)
class RecordingResultUiTest {
    @Test fun externalRecordingResultSurvivesRotationAndReturnsItsOwnUri() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).setComponentNameAndServiceForBindService(
            android.content.ComponentName(app, org.lineageos.recorder.service.SoundRecorderService::class.java),
            android.os.Messenger(android.os.Handler(android.os.Looper.getMainLooper())).binder)
        RecordingResults.begin(app, "external-session")
        val controller = Robolectric.buildActivity(RecorderActivity::class.java,
            Intent(MediaStore.Audio.Media.RECORD_SOUND_ACTION)).setup()
        RecordingResults.complete(app, "external-session", "content://media/external_primary/audio/media/42")
        PreferencesManager(app).lastItemUri = Uri.parse("content://wrong/99")
        controller.recreate()
        val activity = controller.get()
        val method = RecorderActivity::class.java.getDeclaredMethod("setStatus", UiStatus::class.java)
            .apply { isAccessible = true }
        method.invoke(activity, UiStatus.READY)
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.isShowing)
        method.invoke(activity, UiStatus.READY)
        assertSame(dialog, org.robolectric.shadows.ShadowDialog.getLatestDialog())
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
        assertEquals("content://media/external_primary/audio/media/42", shadowOf(activity).resultIntent.dataString)
        assertNull(RecordingResults.read(app, "external-session"))
        controller.pause().stop().destroy()
    }
}
