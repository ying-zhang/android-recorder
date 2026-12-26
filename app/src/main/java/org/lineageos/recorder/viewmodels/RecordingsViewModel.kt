/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder.viewmodels

import android.app.Application
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import org.lineageos.recorder.R
import org.lineageos.recorder.ext.applicationContext
import org.lineageos.recorder.models.Recording
import org.lineageos.recorder.repository.RecordingsRepository
import org.lineageos.recorder.repository.DocumentRecordings
import org.lineageos.recorder.utils.FileNameTemplate
import org.lineageos.recorder.utils.PreferencesManager
import org.lineageos.recorder.utils.Utils

class RecordingsViewModel(application: Application) : AndroidViewModel(application) {
    private val contentResolver = applicationContext.contentResolver

    val recordings = RecordingsRepository.recordings(applicationContext)
        .flowOn(Dispatchers.IO)
        .stateIn(
            viewModelScope,
            started = SharingStarted.WhileSubscribed(),
            initialValue = listOf(),
        )

    val inSelectionMode = MutableLiveData(false)

    /** Moves the given recordings to the MediaStore trash. Returns true only if all succeeded. */
    suspend fun deleteRecordings(vararg uris: Uri): Boolean = withContext(Dispatchers.IO) {
        if (org.lineageos.recorder.PlaybackSession.uri in uris) {
            withContext(Dispatchers.Main) { org.lineageos.recorder.PlaybackSession.stop() }
        }
        var allSucceeded = true
        val preferences = PreferencesManager(applicationContext)
        for (uri in uris) {
            val updated = runCatching {
                if (DocumentRecordings.contains(applicationContext, uri)) {
                    return@runCatching if (DocumentRecordings.setTrashed(applicationContext, uri, true)) 1 else 0
                }
                contentResolver.update(
                    uri,
                    ContentValues().apply {
                        put(MediaStore.Audio.Media.IS_TRASHED, 1)
                        put(
                            MediaStore.Audio.Media.DATE_EXPIRES,
                            System.currentTimeMillis() / 1000L + 30L * 86400L
                        )
                    },
                    null,
                    null
                )
            }.onFailure {
                Log.e(LOG_TAG, "Failed to move recording to trash: $uri", it)
            }.getOrDefault(0)
            if (updated <= 0) {
                allSucceeded = false
            }
        }

        val uriStrings = uris.map { it.toString() }.toSet()
        preferences.lastItemUri?.let { if (it.toString() in uriStrings) preferences.lastItemUri = null }
        preferences.pendingRenameUri?.let { if (it in uriStrings) preferences.pendingRenameUri = null }

        Utils.cancelShareNotification(applicationContext)
        allSucceeded
    }

    suspend fun deleteRecordings(vararg recordings: Recording): Boolean =
        deleteRecordings(*recordings.map { it.uri }.toTypedArray())

    /** Renames the recording. Returns false when the MediaStore update affected no row. */
    suspend fun renameRecording(recording: Recording, newName: String): Boolean =
        withContext(Dispatchers.IO) {
            org.lineageos.recorder.repository.RecordingOrder.sorted(applicationContext, listOf(recording))
            val trimmed = newName.trim()
            val withoutExtension = if (trimmed.endsWith(".m4a", ignoreCase = true)) {
                trimmed.dropLast(4)
            } else {
                trimmed
            }
            val fallback = getApplication<Application>().getString(R.string.sound_record_default_name)
            val name = FileNameTemplate.sanitize(withoutExtension).ifBlank { fallback } + ".m4a"
            val contentValues = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.TITLE, name)
            }

            runCatching {
                if (DocumentRecordings.contains(applicationContext, recording.uri)) {
                    return@runCatching DocumentRecordings.rename(applicationContext, recording.uri, name)
                }
                val updated = contentResolver.update(recording.uri, contentValues, null, null) > 0
                if (updated) org.lineageos.recorder.AudioLibrary(applicationContext)
                    .recordingRenamed(recording.uri, recording.uri, name)
                updated
            }.onFailure {
                Log.e(LOG_TAG, "Failed to rename recording: ${recording.uri}", it)
            }.getOrDefault(false)
        }

    companion object {
        private val LOG_TAG = RecordingsViewModel::class.simpleName!!
    }
}
