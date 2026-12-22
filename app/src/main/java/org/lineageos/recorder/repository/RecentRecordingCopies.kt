/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder.repository

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.lineageos.recorder.utils.PreferencesManager
import java.io.File
import java.io.IOException

/** A bounded cache, exclusively for copies whose originals were saved to a SAF directory.
 * Unindexed MediaStore files are always treated as originals and are never evicted.
 * Call from IO. A failed or revoked original is promoted to an ordinary recording.
 */
object RecentRecordingCopies {
    const val MAX_BYTES = 200_000_000L
    private const val FREE_SPACE_RESERVE = 100_000_000L
    val changes = MutableStateFlow(0L)
    private fun prefs(context: Context) = context.getSharedPreferences("recent_recording_copies", 0)

    private fun rows(context: Context): MutableList<JSONObject> {
        // A corrupt index must never lead to deleting files based on guessed ownership.
        val data = JSONArray(prefs(context).getString("entries", "[]"))
        return MutableList(data.length()) { data.getJSONObject(it) }
    }

    private fun write(context: Context, rows: List<JSONObject>) {
        val data = JSONArray()
        rows.forEach(data::put)
        if (!prefs(context).edit().putString("entries", data.toString()).commit()) {
            throw IOException("Cannot save recent recording copy index")
        }
        changes.value += 1
    }

    /** A null/unknown size is deliberately unsafe to evict. */
    private fun size(context: Context, uri: Uri): Long? = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
            descriptor.statSize.takeIf { it >= 0 } ?: context.contentResolver.query(
                uri, arrayOf(OpenableColumns.SIZE), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0).takeIf { it >= 0 }
                else null
            }
        }
    }.getOrNull()

    private fun originalIntact(context: Context, row: JSONObject) =
        size(context, Uri.parse(row.getString("original"))) == row.getLong("bytes")

    /** Hides duplicates, but immediately exposes a copy if its original is inaccessible. */
    @Synchronized fun hiddenMediaIds(context: Context): Set<Long> = runCatching {
        rows(context).filter { originalIntact(context, it) }.map {
            ContentUris.parseId(Uri.parse(it.getString("uri")))
        }.toSet()
    }.getOrDefault(emptySet())

    /** Oldest first. Delete only verified redundant copies; promote anything uncertain.
     * Returns the bytes still occupied by tracked copies, including failed deletions.
     */
    private fun trim(context: Context, entries: MutableList<JSONObject>, target: Long): Long {
        for (row in entries.toList()) {
            if (!originalIntact(context, row)) {
                entries.remove(row) // Its MediaStore file becomes a protected ordinary recording.
                write(context, entries)
            }
        }
        var used = entries.sumOf {
            size(context, Uri.parse(it.getString("uri"))) ?: it.getLong("bytes")
        }
        for (row in entries.toList()) {
            if (used <= target) break
            val uri = Uri.parse(row.getString("uri"))
            val bytes = size(context, uri) ?: continue
            // Recheck immediately before deletion, including providers that disconnect mid-trim.
            if (!originalIntact(context, row)) continue
            val deleted = runCatching { context.contentResolver.delete(uri, null, null) > 0 }
                .getOrDefault(false)
            if (deleted) {
                entries.remove(row)
                write(context, entries)
                PreferencesManager(context).removeMarkers(uri.toString())
                used -= bytes
            }
        }
        return used
    }

    @Synchronized fun maintain(context: Context) {
        val entries = rows(context)
        trim(context, entries, MAX_BYTES)
    }

    /** Returns null if a second copy could not be made, without endangering the original.
     * A single oversized recording is not cached; it never evicts the entire cache in vain.
     */
    @Synchronized internal fun retain(
        context: Context, original: Uri, file: File, mime: String, limit: Long = MAX_BYTES
    ): Uri? {
        val length = file.length()
        if (length <= 0 || length > limit || size(context, original) != length) return null
        val free = file.parentFile?.usableSpace ?: 0L
        if (free < length + FREE_SPACE_RESERVE) return null
        val entries = rows(context)
        if (trim(context, entries, limit - length) > limit - length) return null
        val copy = MediaStoreRecordings.save(context, file, mime)
        entries.add(JSONObject().put("uri", copy.toString()).put("original", original.toString())
            .put("bytes", length))
        // If indexing fails, keep the already-published audio as an ordinary recording.
        // It must never be deleted without a durable cache index.
        write(context, entries)
        return copy
    }

    @Synchronized fun renamedOriginal(context: Context, old: Uri, renamed: Uri) {
        val entries = rows(context)
        entries.filter { it.getString("original") == old.toString() }
            .forEach { it.put("original", renamed.toString()) }
        write(context, entries)
    }

    /** Explicit permanent deletion also removes the redundant copy, respecting user intent. */
    @Synchronized fun deleteForOriginal(context: Context, original: Uri): Boolean {
        val entries = rows(context)
        var success = true
        for (row in entries.filter { it.getString("original") == original.toString() }) {
            val uri = Uri.parse(row.getString("uri"))
            val deleted = runCatching {
                val count = context.contentResolver.delete(uri, null, null)
                count > 0 || context.contentResolver.query(uri, arrayOf("_id"), null, null, null)
                    ?.use { !it.moveToFirst() } == true
            }.getOrDefault(false)
            if (deleted) {
                entries.remove(row)
                PreferencesManager(context).removeMarkers(uri.toString())
            } else success = false
        }
        write(context, entries)
        return success
    }
}
