/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder.utils

import android.content.Context
import android.net.Uri
import java.io.IOException
import java.io.InputStream

object ExportHelper {
    fun mimeTypeFor(@Suppress("UNUSED_PARAMETER") title: String): String = "audio/mp4"

    /** Copies an existing recording to the location selected by the system document picker. */
    fun copyToDocument(context: Context, source: Uri, destination: Uri): Boolean {
        var input: InputStream? = null
        return try {
            input = context.contentResolver.openInputStream(source)
                ?: throw IOException("Cannot open recording")
            val output = context.contentResolver.openOutputStream(destination, "w")
                ?: throw IOException("Cannot open destination")
            input.use { sourceStream ->
                output.use { destinationStream -> sourceStream.copyTo(destinationStream) }
            }
            true
        } catch (e: Exception) {
            // Do not leave a truncated export behind when copying fails.
            runCatching { context.contentResolver.delete(destination, null, null) }
            false
        } finally {
            runCatching { input?.close() }
        }
    }
}
