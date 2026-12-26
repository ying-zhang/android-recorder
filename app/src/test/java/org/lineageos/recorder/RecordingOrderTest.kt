/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import android.app.Application
import android.net.Uri
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.lineageos.recorder.models.Recording
import org.lineageos.recorder.repository.RecordingOrder
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RecordingOrderTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun recording(id: Int, name: String, date: Long = 1000L) =
        Recording(Uri.parse("content://recordings/$id"), name, Date(date), 100L)

    @Before fun clear() { app.getSharedPreferences("recording_times", 0).edit().clear().commit() }

    @Test fun defaultNamesRecoverRecordingTimeDespiteIncorrectProviderDates() {
        val old = recording(1, "20261220_120000_old.m4a", 9000L)
        val new = recording(2, "261227_090000_周日.m4a", 1000L)
        assertEquals(listOf(new.uri, old.uri), RecordingOrder.sorted(app, listOf(old, new)).map { it.uri })
    }

    @Test fun restoreRescanAndRenameKeepOriginalTimeAndOrder() {
        val old = recording(1, "会议.m4a", 1000L)
        val new = recording(2, "访谈.m4a", 2000L)
        val initial = RecordingOrder.sorted(app, listOf(old, new))
        RecordingOrder.sorted(app, listOf(new)) // Old recording is in trash.
        val restored = old.copy(title = "20990101_000000_renamed.m4a", dateAdded = Date(9000L))
        val result = RecordingOrder.sorted(app, listOf(restored, new))
        assertEquals(initial.map { it.uri }, result.map { it.uri })
        assertEquals(initial.map { it.dateAdded }, result.map { it.dateAdded })
    }

    @Test fun tiesDoNotDependOnProviderEnumerationOrder() {
        val rows = listOf(recording(1, "同名.m4a"), recording(2, "同名.m4a"), recording(3, "abc.m4a"))
        assertEquals(RecordingOrder.sorted(app, rows), RecordingOrder.sorted(app, rows.reversed()))
    }

    @Test fun documentRenameThatChangesUriRetainsTime() {
        val old = recording(1, "旧名.m4a", 1000L)
        RecordingOrder.sorted(app, listOf(old))
        val next = recording(2, "新名.m4a", 9000L)
        RecordingOrder.renamed(app, old.uri, next.uri)
        assertEquals(old.dateAdded, RecordingOrder.sorted(app, listOf(next)).single().dateAdded)
    }

    @Test fun invalidDateInCustomNameFallsBackToProviderTime() {
        val recording = recording(1, "20261340_250000.m4a", 1234L)
        assertEquals(recording.dateAdded, RecordingOrder.sorted(app, listOf(recording)).single().dateAdded)
    }
}
