/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONArray
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Only URI references are stored. No library operation writes to an audio file. */
class AudioLibrary(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("audio_library", Context.MODE_PRIVATE)
    private val resolver = app.contentResolver

    val playlists get() = prefs.all.keys.filter { it.startsWith(PREFIX) }
        .map { it.removePrefix(PREFIX) }.sortedWith(String.CASE_INSENSITIVE_ORDER)

    private fun read(key: String): List<Track> {
        val array = JSONArray(prefs.getString(key, "[]"))
        return List(array.length()) {
            val row = array.getJSONArray(it)
            Track(row.getString(0), row.getString(1), row.optBoolean(2), row.optLong(3))
        }
    }

    private fun encode(tracks: List<Track>): String {
        val array = JSONArray()
        tracks.distinctBy { it.uri }.forEach {
            array.put(JSONArray().put(it.uri).put(it.title).put(it.recording).put(it.duration))
        }
        return array.toString()
    }

    fun playlist(name: String) = read(PREFIX + name)

    fun save(name: String, tracks: List<Track>) {
        prefs.edit().putString(PREFIX + name, encode(tracks)).apply()
    }

    fun delete(name: String) {
        if (name != FAVORITES) prefs.edit().remove(PREFIX + name).apply()
    }

    fun rename(old: String, name: String) {
        if (old != FAVORITES && name !in playlists) {
            prefs.edit().putString(PREFIX + name, encode(playlist(old))).remove(PREFIX + old).apply()
        }
    }

    private fun strings(key: String) = prefs.getStringSet(key, emptySet()).orEmpty()
    val folders get() = strings("folders")

    fun recordingRenamed(old: Uri, new: Uri, title: String) {
        val before = old.toString()
        for (name in playlists + FAVORITES) {
            val tracks = playlist(name)
            if (tracks.any { it.uri == before }) save(name, tracks.map {
                if (it.uri == before) it.copy(uri = new.toString(), title = title) else it
            })
        }
        if (old != new) {
            val positions = app.getSharedPreferences("play_positions", Context.MODE_PRIVATE)
            if (positions.contains(before)) positions.edit().remove(before)
                .putLong(new.toString(), positions.getLong(before, 0)).apply()
        }
    }

    fun removeFolder(uri: String) {
        prefs.edit().putStringSet("folders", folders - uri).apply()
    }

    fun hide(tracks: List<Track>) {
        val keys = tracks.map { it.uri }.toSet()
        prefs.edit().putStringSet("hidden", strings("hidden") + keys)
            .putString("files", encode(read("files").filterNot { it.uri in keys })).apply()
    }

    fun restoreHidden() { prefs.edit().remove("hidden").apply() }

    fun importDocuments(uris: List<Uri>, folder: Boolean): Int {
        val files = mutableListOf<Track>()
        val trees = mutableSetOf<String>()
        for (uri in uris) {
            runCatching {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (folder) {
                    trees.add(uri.toString())
                } else {
                    val title = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }
                    files.add(Track(uri.toString(), title ?: uri.lastPathSegment.orEmpty()))
                }
            }
        }
        prefs.edit().putStringSet("folders", folders + trees)
            .putString("files", encode(files + read("files")))
            .putStringSet("hidden", strings("hidden") - files.map { it.uri }.toSet()).apply()
        return files.size + trees.size
    }

    data class Scan(val tracks: List<Track>, val unavailable: Boolean)

    suspend fun scan(includeMusic: Boolean): Scan {
        val result = mutableListOf<Track>()
        // A file chosen through DocumentsUI can already be in the default MediaStore scan.
        val indexed = mutableMapOf<String, String>()
        var failed = false
        if (includeMusic) {
            val audio = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            try {
                resolver.query(audio, arrayOf("_id", "_display_name", "relative_path", "volume_name", "duration"),
                    "relative_path LIKE ? OR relative_path LIKE ?", arrayOf("Music/%", "音乐/%"), null)
                    ?.use { cursor ->
                        while (cursor.moveToNext()) {
                            currentCoroutineContext().ensureActive()
                            val uri = ContentUris.withAppendedId(audio, cursor.getLong(0))
                            val volume = cursor.getString(3).let { if (it == "external_primary") "primary" else it }
                            indexed["$volume:${cursor.getString(2)}${cursor.getString(1)}"] = uri.toString()
                            result.add(Track(uri.toString(), cursor.getString(1), duration = cursor.getLong(4)))
                        }
                    } ?: run { failed = true }
            } catch (_: RuntimeException) {
                currentCoroutineContext().ensureActive()
                failed = true
            }
        }
        result.addAll(read("files"))
        for (folder in folders) {
            try {
                scanFolder(Uri.parse(folder), result)
            } catch (_: RuntimeException) {
                currentCoroutineContext().ensureActive()
                failed = true
            } catch (_: java.io.FileNotFoundException) {
                failed = true
            }
        }
        val hidden = strings("hidden")
        fun identity(value: String): String {
            val uri = Uri.parse(value)
            if (uri.authority == "com.android.externalstorage.documents") {
                val id = uri.lastPathSegment ?: return value
                return indexed[id] ?: id
            }
            if (uri.authority == "com.android.providers.media.documents") {
                val id = uri.lastPathSegment?.removePrefix("audio:")?.toLongOrNull()
                if (id != null) return ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id).toString()
            }
            return value
        }
        val excluded = hidden.map(::identity).toSet()
        return Scan(result.distinctBy { identity(it.uri) }.filterNot { identity(it.uri) in excluded }
            .sortedBy { it.title.lowercase() }, failed)
    }

    private suspend fun scanFolder(tree: Uri, result: MutableList<Track>) {
        val pending = ArrayDeque<String>()
        val visited = mutableSetOf<String>()
        pending.add(DocumentsContract.getTreeDocumentId(tree))
        while (pending.isNotEmpty()) {
            val parent = pending.removeFirst()
            if (!visited.add(parent)) continue
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
            resolver.query(children, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE), null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val id = cursor.getString(0)
                    val mime = cursor.getString(2).orEmpty()
                    if (mime == Document.MIME_TYPE_DIR) pending.add(id)
                    else if (mime.startsWith("audio/")) {
                        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        result.add(Track(uri.toString(), cursor.getString(1) ?: id))
                    }
                }
            } ?: error("Unavailable folder")
        }
    }

    companion object {
        private const val PREFIX = "list:"
        const val FAVORITES = ""
    }
}
