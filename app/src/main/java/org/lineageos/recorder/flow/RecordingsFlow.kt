/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder.flow

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.provider.MediaStore
import androidx.core.os.bundleOf
import kotlinx.coroutines.flow.Flow
import org.lineageos.recorder.ext.mapEachRow
import org.lineageos.recorder.ext.queryFlow
import org.lineageos.recorder.models.Recording

class RecordingsFlow(
    private val context: Context,
) : QueryFlow<Recording>() {
    private val collection
        get() = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    override fun flowCursor(): Flow<Cursor?> {
        // Only our recordings under Recordings/ (including storage subfolders) and the legacy
        // Music/Sound records directory. Exported copies chosen elsewhere, including Downloads,
        // never reappear in the list even if this package still owns the MediaStore row.
        val selection = "${MediaStore.Audio.Media.OWNER_PACKAGE_NAME} = ? AND " +
            "(${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ? OR " +
            "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?)"
        val selectionArgs = arrayOf(
            context.packageName,
            "Recordings/%",
            "Music/Sound records/%",
        )
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

        return context.contentResolver.queryFlow(
            collection,
            projection,
            bundleOf(
                ContentResolver.QUERY_ARG_SQL_SELECTION to selection,
                ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS to selectionArgs,
                ContentResolver.QUERY_ARG_SQL_SORT_ORDER to sortOrder,
            ),
        )
    }

    override fun flowData() = flowCursor().mapEachRow(projection) { it, indexCache ->
        var i = 0

        val id = it.getLong(indexCache[i++])
        val displayName = it.getString(indexCache[i++])
        val dateAdded = it.getLong(indexCache[i++])
        val duration = it.getLong(indexCache[i++])

        val uri = ContentUris.withAppendedId(collection, id)

        Recording.fromMediaStore(
            uri,
            displayName,
            dateAdded,
            duration,
        )
    }

    companion object {
        private val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DURATION
        )
    }
}
