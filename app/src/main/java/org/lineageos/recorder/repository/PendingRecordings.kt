/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder.repository

import android.content.Context
import android.os.Environment
import android.util.AtomicFile
import org.json.JSONObject
import org.lineageos.recorder.models.Marker
import java.io.File

/** A durable recovery journal for finalized recordings that have not yet been published. */
internal object PendingRecordings {
    data class Entry(val file: File, val mime: String, val markers: List<Marker>, val session: String?)
    private fun journal(file: File) = AtomicFile(File(file.path + ".pending.json"))

    fun remember(file: File, mime: String, markers: List<Marker>, session: String? = null) {
        val atomic = journal(file)
        val output = atomic.startWrite()
        try {
            output.write(JSONObject().put("mime", mime)
                .put("session", session ?: "").put("markers", Marker.listToJson(markers)).toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (failure: Exception) {
            atomic.failWrite(output)
            throw failure
        }
    }

    fun complete(file: File) {
        // Delete the journal first. A crash can leave an orphan source, never trigger a reimport.
        journal(file).delete()
        file.delete()
    }

    fun entries(context: Context): List<Entry> =
        context.getExternalFilesDir(Environment.DIRECTORY_RECORDINGS)?.listFiles().orEmpty()
            .filter { it.name.endsWith(".pending.json") || it.name.endsWith(".pending.json.bak") }
            .map { it.path.removeSuffix(".bak").removeSuffix(".pending.json") }.distinct()
            .mapNotNull { path ->
                runCatching {
                    val file = File(path)
                    if (!file.isFile) { journal(file).delete(); return@runCatching null }
                    val data = JSONObject(journal(file).openRead().bufferedReader().use { it.readText() })
                    Entry(file, data.getString("mime"), Marker.listFromJson(data.getString("markers")),
                        data.optString("session").takeIf { it.isNotEmpty() })
                }.getOrNull()
            }
}
