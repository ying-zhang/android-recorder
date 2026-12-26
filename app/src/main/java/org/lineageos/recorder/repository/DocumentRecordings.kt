/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder.repository

import android.util.AtomicFile
import android.content.Context
import android.content.ContentUris
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.MediaStore
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.lineageos.recorder.models.Recording
import org.lineageos.recorder.utils.PreferencesManager
import java.io.File
import java.io.IOException

/** Index only documents created by Recorder, never arbitrary files in a chosen directory.
 * Custom providers have no portable trash API: hide entries until restored or permanently deleted.
 * Keep old directory grants so changing the destination never strands existing recordings.
 * All file/provider operations are called from Dispatchers.IO.
 */
object DocumentRecordings {
    val changes = MutableStateFlow(0L)
    private fun prefs(context: Context) = context.getSharedPreferences("document_recordings", Context.MODE_PRIVATE)

    private var recovering = false
    @Synchronized private fun rows(context: Context): MutableList<JSONObject> {
        if (!recovering) runCatching { recoverPendingOperation(context) }
            .onFailure { android.util.Log.w("DocumentRecordings", "Operation recovery deferred", it) }
        val array = JSONArray(prefs(context).getString("entries", "[]"))
        return MutableList(array.length()) { array.getJSONObject(it) }
    }

    private fun write(context: Context, entries: List<JSONObject>) {
        val array = JSONArray()
        entries.forEach(array::put)
        if (!prefs(context).edit().putString("entries", array.toString()).commit()) {
            throw IOException("Cannot save document index")
        }
        changes.value += 1
    }

    @Synchronized fun contains(context: Context, uri: Uri) =
        rows(context).any { it.getString("uri") == uri.toString() }

    /** A document in Recordings may also be scanned into MediaStore. Never show it twice,
     * including after it has been moved to our logical trash.
     */
    @Synchronized fun mediaIds(context: Context): Set<Long> = rows(context).mapNotNull {
        // MediaStore may return an external/file URI, while our query uses
        // external_primary/audio/media. Both identify the same external database row.
        runCatching {
            MediaStore.getMediaUri(context, Uri.parse(it.getString("uri")))?.let(ContentUris::parseId)
        }.getOrNull()
    }.toSet()

    @Synchronized fun list(context: Context, trashed: Boolean = false): List<Recording> =
        rows(context).filter { it.optBoolean("trashed") == trashed }.map { row ->
            Recording.fromMediaStore(Uri.parse(row.getString("uri")), row.getString("name"),
                row.getLong("added"), row.getLong("duration"))
        }

    /** Does not delete the source: the caller removes it only after a successful publication. */
    @Synchronized fun save(context: Context, tree: Uri, file: File, mime: String): String {
        recoverPendingOperation(context)
        val entries = rows(context)
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val resolver = context.contentResolver
        val uri = DocumentsContract.createDocument(resolver, parent, mime, file.name)
            ?: throw IOException("Cannot create recording document")
        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                file.inputStream().use { it.copyTo(output) }
            } ?: throw IOException("Cannot write recording document")
            val retriever = MediaMetadataRetriever()
            val duration = try {
                retriever.setDataSource(file.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            } finally { retriever.release() }
            val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), android.os.Bundle.EMPTY, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: file.name
            entries.add(JSONObject().put("uri", uri.toString()).put("name", name)
                .put("added", System.currentTimeMillis() / 1000L).put("duration", duration)
                .put("trashed", false))
            write(context, entries)
            return uri.toString()
        } catch (failure: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            throw failure
        }
    }

    @Synchronized fun setTrashed(context: Context, uri: Uri, value: Boolean): Boolean {
        recoverPendingOperation(context)
        val entries = rows(context)
        val row = entries.firstOrNull { it.getString("uri") == uri.toString() } ?: return false
        row.put("trashed", value)
        write(context, entries)
        return true
    }

    private fun journal(context: Context) = AtomicFile(File(context.filesDir, "document-operation.json"))

    private fun journal(context: Context, data: JSONObject) {
        val atomic = journal(context)
        val output = atomic.startWrite()
        try {
            output.write(data.toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (failure: Exception) {
            atomic.failWrite(output)
            throw failure
        }
    }

    private fun displayName(context: Context, uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), android.os.Bundle.EMPTY, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    /** With no subdirectories, every indexed document belongs directly to its selected tree.
     * Recovery never guesses between duplicate names.
     */
    private fun findRenamed(context: Context, old: Uri, name: String): Uri? {
        val parent = DocumentsContract.getTreeDocumentId(old)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(old, parent)
        val matches = mutableListOf<Uri>()
        context.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            OpenableColumns.DISPLAY_NAME), android.os.Bundle.EMPTY, null)?.use { cursor ->
            while (cursor.moveToNext()) if (cursor.getString(1) == name) {
                matches += DocumentsContract.buildDocumentUriUsingTree(old, cursor.getString(0))
            }
        }
        return matches.singleOrNull()
    }

    private fun migrateUri(context: Context, old: Uri, renamed: Uri) {
        if (old == renamed) return
        RecordingOrder.renamed(context, old, renamed)
        RecentRecordingCopies.renamedOriginal(context, old, renamed)
        val preferences = PreferencesManager(context)
        val oldMarkers = preferences.getMarkers(old.toString())
        if (oldMarkers.isNotEmpty() || preferences.getMarkers(renamed.toString()).isEmpty()) {
            preferences.saveMarkers(renamed.toString(), oldMarkers)
        }
        preferences.removeMarkers(old.toString())
        if (preferences.lastItemUri == old) preferences.lastItemUri = renamed
        if (preferences.pendingRenameUri == old.toString()) preferences.pendingRenameUri = renamed.toString()
    }

    /** Finish interrupted provider/index operations before accepting another mutation. */
    @Synchronized fun recoverPendingOperation(context: Context) {
        val atomic = journal(context)
        if (!atomic.baseFile.exists() && !File(atomic.baseFile.path + ".bak").exists()) return
        recovering = true
        try {
            val operation = JSONObject(atomic.openRead().bufferedReader().use { it.readText() })
            val old = Uri.parse(operation.getString("old"))
            val entries = rows(context)
            if (operation.getString("type") == "delete") {
                if (!RecentRecordingCopies.deleteForOriginal(context, old)) throw IOException("Cannot delete safety copy")
                val exists = try { displayName(context, old) != null }
                    catch (_: java.io.FileNotFoundException) { false }
                if (exists && !DocumentsContract.deleteDocument(context.contentResolver, old)) {
                    throw IOException("Cannot delete recording document")
                }
                entries.removeAll { it.getString("uri") == old.toString() }
                write(context, entries)
                PreferencesManager(context).removeMarkers(old.toString())
            } else {
                val next = operation.optString("next").takeIf { it.isNotEmpty() }?.let(Uri::parse)
                    ?: run {
                        val oldName = try { displayName(context, old) }
                            catch (_: java.io.FileNotFoundException) { null }
                        if (oldName == operation.getString("name")) old
                        else findRenamed(context, old, operation.getString("name"))
                            ?: if (oldName != null) { atomic.delete(); return } else null
                    } ?: throw IOException("Cannot locate renamed recording; recovery deferred")
                val name = displayName(context, next) ?: throw IOException("Renamed document unavailable")
                // Persist the returned URI before the index, so retries do not depend on names.
                journal(context, operation.put("next", next.toString()))
                val row = entries.firstOrNull { it.getString("uri") == old.toString() }
                    ?: entries.firstOrNull { it.getString("uri") == next.toString() }
                    ?: throw IOException("Recording index entry missing")
                row.put("uri", next.toString()).put("name", name)
                write(context, entries)
                migrateUri(context, old, next)
                org.lineageos.recorder.AudioLibrary(context).recordingRenamed(old, next, name)
            }
            atomic.delete()
        } finally { recovering = false }
    }

    @Synchronized fun rename(context: Context, uri: Uri, name: String): Boolean {
        recoverPendingOperation(context)
        val entries = rows(context)
        if (entries.none { it.getString("uri") == uri.toString() }) return false
        // Reject an existing target: interrupted recovery must be able to locate exactly one file.
        if (displayName(context, uri) == name) return true
        if (findRenamed(context, uri, name) != null) return false
        val operation = JSONObject().put("type", "rename").put("old", uri.toString()).put("name", name)
        journal(context, operation)
        val renamed = DocumentsContract.renameDocument(context.contentResolver, uri, name) ?: return false
        journal(context, operation.put("next", renamed.toString()))
        recoverPendingOperation(context)
        return true
    }

    @Synchronized fun deleteForever(context: Context, uri: Uri): Boolean {
        recoverPendingOperation(context)
        val entries = rows(context)
        if (entries.none { it.getString("uri") == uri.toString() }) return false
        journal(context, JSONObject().put("type", "delete").put("old", uri.toString()))
        recoverPendingOperation(context)
        return true
    }
}
