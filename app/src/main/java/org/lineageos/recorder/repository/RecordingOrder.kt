/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder.repository

import android.content.Context
import android.net.Uri
import org.lineageos.recorder.models.Recording
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Date

/** Keep the recording time independent of provider rescans, trash and display-name changes. */
object RecordingOrder {
    private val timestampPrefix = Regex("^(\\d{8}|\\d{6})_(\\d{6})(?:[_. -]|$)")
    private fun prefs(context: Context) =
        context.getSharedPreferences("recording_times", Context.MODE_PRIVATE)

    private val comparator: Comparator<Recording> = compareByDescending<Recording> { it.dateAdded }
        .thenByDescending { it.title }
        .thenBy { it.uri.toString() }

    @Synchronized fun sorted(context: Context, recordings: List<Recording>): List<Recording> {
        val preferences = prefs(context)
        val editor = preferences.edit()
        val result = recordings.map { recording ->
            val key = recording.uri.toString()
            val time = if (preferences.contains(key)) preferences.getLong(key, recording.dateAdded.time)
                else (timeFromName(recording.title) ?: recording.dateAdded.time).also {
                    editor.putLong(key, it)
                }
            recording.copy(dateAdded = Date(time))
        }.sortedWith(comparator)
        editor.apply()
        return result
    }

    @Synchronized fun renamed(context: Context, old: Uri, next: Uri) {
        val preferences = prefs(context)
        if (old != next && preferences.contains(old.toString())) {
            preferences.edit().putLong(next.toString(), preferences.getLong(old.toString(), 0L))
                .remove(old.toString()).apply()
        }
    }

    // Both shipped defaults begin with yyMMdd_HHmmss or yyyyMMdd_HHmmss.
    internal fun timeFromName(name: String): Long? {
        val match = timestampPrefix.find(name) ?: return null
        val date = match.groupValues[1].let { if (it.length == 6) "20$it" else it }
        val time = match.groupValues[2]
        return runCatching {
            LocalDateTime.of(date.substring(0, 4).toInt(), date.substring(4, 6).toInt(),
                date.substring(6, 8).toInt(), time.substring(0, 2).toInt(),
                time.substring(2, 4).toInt(), time.substring(4, 6).toInt())
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrNull()
    }
}
