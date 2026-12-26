/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.recorder.repository

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.lineageos.recorder.R
import org.lineageos.recorder.flow.RecordingsFlow
import org.lineageos.recorder.models.Marker
import org.lineageos.recorder.utils.PreferencesManager
import java.io.File

object RecordingsRepository {
    private const val TAG = "RecordingsRepository"
    private val saving = Mutex()

    fun recordings(context: Context) = combine(
        RecordingsFlow(context).flowData(), DocumentRecordings.changes, RecentRecordingCopies.changes
    ) { media, _, _ ->
        val hidden = DocumentRecordings.mediaIds(context) + RecentRecordingCopies.hiddenMediaIds(context)
        RecordingOrder.sorted(context,
            media.filterNot { android.content.ContentUris.parseId(it.uri) in hidden }
                + DocumentRecordings.list(context))
    }.flowOn(Dispatchers.IO)

    /** Journals the finalized source before copying. Never deletes it on failure.
     * Custom directories hold the original; MediaStore keeps a bounded redundant copy.
     * A fallback MediaStore original is never included in the evictable cache.
     */
    suspend fun addRecordingToContentProvider(
        context: Context, file: File, mimeType: String, markers: List<Marker> = emptyList(), session: String? = null
    ): String? = withContext(Dispatchers.IO) {
        saving.withLock {
            try {
                PendingRecordings.remember(file, mimeType, markers, session)
                publish(context, file, mimeType, markers, PreferencesManager(context).storageTree, session)
            } catch (failure: Exception) {
                Log.e(TAG, "Recording retained for recovery: ${file.name}", failure)
                null
            }
        }
    }

    private fun publish(context: Context, file: File, mime: String, markers: List<Marker>, tree: Uri?, session: String? = null): String {
        val preferences = PreferencesManager(context)
        val document = tree?.let {
            runCatching { Uri.parse(DocumentRecordings.save(context, it, file, mime)) }
                .onFailure { Log.e(TAG, "Selected directory unavailable; falling back to Recordings", it) }
                .getOrNull()
        }
        val uri = document ?: MediaStoreRecordings.save(context, file, mime)
        preferences.saveMarkers(uri.toString(), markers)
        if (document != null) {
            val copy = runCatching { RecentRecordingCopies.retain(context, document, file, mime) }
                .onFailure { Log.w(TAG, "Original saved; could not retain a safety copy", it) }
                .getOrNull()
            if (copy != null) preferences.saveMarkers(copy.toString(), markers)
            else message(context, R.string.recording_copy_unavailable)
        } else if (tree != null) message(context, R.string.recording_saved_fallback)
        if (session != null) RecordingResults.complete(context, session, uri.toString())
        PendingRecordings.complete(file)
        return uri.toString()
    }

    /** Startup retries only finalized, journaled files, to a safe ordinary MediaStore original. */
    suspend fun recoverPending(context: Context) = withContext(Dispatchers.IO) {
        saving.withLock {
            runCatching { RecentRecordingCopies.maintain(context) }
                .onFailure { Log.w(TAG, "Could not maintain recent copies", it) }
            var recovered = 0
            for (entry in PendingRecordings.entries(context)) {
                runCatching { publish(context, entry.file, entry.mime, entry.markers, null, entry.session) }
                    .onSuccess { recovered++ }
                    .onFailure { Log.w(TAG, "Recovery deferred for ${entry.file.name}", it) }
            }
            if (recovered > 0) message(context, R.string.recordings_recovered)
            if (PendingRecordings.entries(context).isNotEmpty()) message(context, R.string.recordings_pending)
        }
    }

    private fun message(context: Context, text: Int) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context.applicationContext, text, Toast.LENGTH_LONG).show()
        }
    }
}
