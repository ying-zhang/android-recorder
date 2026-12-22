/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder.repository

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Publishes a complete file; never takes ownership of the source. */
internal object MediaStoreRecordings {
    fun save(context: Context, file: File, mime: String): Uri {
        val resolver = context.contentResolver
        val uri = resolver.insert(
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Audio.Media.TITLE, file.name)
                put(MediaStore.Audio.Media.MIME_TYPE, mime)
                put(MediaStore.Audio.Media.ARTIST, "Recorder")
                put(MediaStore.Audio.Media.ALBUM, "Sound records")
                put(MediaStore.Audio.Media.DATE_ADDED, System.currentTimeMillis() / 1000L)
                put(MediaStore.Audio.Media.RELATIVE_PATH, "Recordings/")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
        ) ?: throw IOException("Cannot create MediaStore recording")
        try {
            val descriptor = resolver.openFileDescriptor(uri, "w")
                ?: throw IOException("Cannot open MediaStore recording")
            descriptor.use { pfd ->
                FileOutputStream(pfd.fileDescriptor).use { output ->
                    file.inputStream().use { it.copyTo(output) }
                    output.fd.sync()
                }
            }
            if (resolver.update(uri, ContentValues().apply {
                    put(MediaStore.Audio.Media.IS_PENDING, 0)
                }, null, null) <= 0) throw IOException("Cannot publish MediaStore recording")
            return uri
        } catch (failure: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw failure
        }
    }
}
