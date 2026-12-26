/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lineageos.recorder.utils.PreferencesManager
import org.lineageos.recorder.repository.DocumentRecordings
import org.lineageos.recorder.repository.RecordingOrder
import org.lineageos.recorder.models.Recording
import java.text.DateFormat
import java.util.Date

class RecentlyDeletedActivity : AppCompatActivity() {
    private val collection get() = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyView: TextView
    private lateinit var progress: ProgressBar
    private val adapter = DeletedRecordingsAdapter(::restoreRecording, ::confirmDeleteForever)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_list)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val toolbar = findViewById<Toolbar>(R.id.toolbar)
        recyclerView = findViewById(R.id.listRecyclerView)
        emptyView = findViewById(R.id.listEmptyTextView)
        progress = findViewById(R.id.listLoadingProgressBar)
        findViewById<View>(R.id.startRecordingButton).isVisible = false
        emptyView.text = getString(R.string.recently_deleted_empty)

        setSupportActionBar(toolbar)
        title = getString(R.string.recently_deleted)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        toolbar.setNavigationOnClickListener { finish() }
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter
        applyInsets()
    }

    override fun onResume() {
        super.onResume()
        loadItems()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun applyInsets() {
        val root = findViewById<View>(R.id.listRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            recyclerView.updatePadding(bottom = (24 * resources.displayMetrics.density).toInt())
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun loadItems() {
        lifecycleScope.launch {
            progress.isVisible = true
            val result = runCatching { withContext(Dispatchers.IO) { queryDeletedRecordings() } }
            progress.isVisible = false
            result.onSuccess { items ->
                adapter.submitList(items)
                emptyView.isVisible = items.isEmpty()
                recyclerView.isVisible = items.isNotEmpty()
            }.onFailure {
                adapter.submitList(emptyList())
                emptyView.isVisible = true
                recyclerView.isVisible = false
                Toast.makeText(this@RecentlyDeletedActivity, R.string.recycle_bin_load_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun queryDeletedRecordings(): List<DeletedRecording> {
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATE_EXPIRES,
        )
        val args = Bundle().apply {
            putString(
                android.content.ContentResolver.QUERY_ARG_SQL_SELECTION,
                "${MediaStore.Audio.Media.IS_TRASHED}=1 AND ${MediaStore.Audio.Media.OWNER_PACKAGE_NAME}=?",
            )
            putStringArray(
                android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                arrayOf(packageName),
            )
            putString(
                android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER,
                "${MediaStore.Audio.Media.DATE_ADDED} DESC",
            )
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        val dateFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        val result = mutableListOf<DeletedRecording>()
        val nowMs = System.currentTimeMillis()
        contentResolver.query(collection, projection, args, null)?.use { cursor ->
            val id = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val name = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val date = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
            val duration = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val expires = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_EXPIRES)
            while (cursor.moveToNext()) {
                val uri = ContentUris.withAppendedId(collection, cursor.getLong(id))
                val title = cursor.getString(name) ?: getString(R.string.sound_record_default_name)
                val recordedAt = RecordingOrder.sorted(this, listOf(Recording.fromMediaStore(
                    uri, title, cursor.getLong(date), cursor.getLong(duration)))).single().dateAdded
                var details = "${dateFormat.format(recordedAt)}  ·  ${DateUtils.formatElapsedTime(cursor.getLong(duration).coerceAtLeast(0L) / 1000L)}"
                if (expires >= 0 && !cursor.isNull(expires)) {
                    val remainingMs = cursor.getLong(expires) * 1000L - nowMs
                    val days = ((remainingMs + 86_400_000L - 1L) / 86_400_000L).coerceAtLeast(0L).toInt()
                    details += "  ·  " + getString(R.string.recycle_bin_remaining_days, days)
                }
                result += DeletedRecording(uri, title, details, recordedAt)
            }
        }
        result += RecordingOrder.sorted(this, DocumentRecordings.list(this, trashed = true)).map {
            DeletedRecording(it.uri, it.title,
                "${dateFormat.format(it.dateAdded)}  ·  ${DateUtils.formatElapsedTime(it.duration / 1000L)}", it.dateAdded)
        }
        return result.sortedWith(compareByDescending<DeletedRecording> { it.recordedAt }
            .thenByDescending { it.title }.thenBy { it.uri.toString() })
    }

    private fun restoreRecording(item: DeletedRecording) {
        lifecycleScope.launch {
            val ok = runCatching {
                withContext(Dispatchers.IO) {
                    if (DocumentRecordings.contains(this@RecentlyDeletedActivity, item.uri)) {
                        return@withContext DocumentRecordings.setTrashed(this@RecentlyDeletedActivity, item.uri, false)
                    }
                    contentResolver.update(item.uri, ContentValues().apply {
                        put(MediaStore.Audio.Media.IS_TRASHED, 0)
                        putNull(MediaStore.Audio.Media.DATE_EXPIRES)
                    }, null, null) > 0
                }
            }.getOrDefault(false)
            Toast.makeText(
                this@RecentlyDeletedActivity,
                if (ok) R.string.recording_restored else R.string.restore_failed,
                Toast.LENGTH_SHORT,
            ).show()
            loadItems()
        }
    }

    private fun confirmDeleteForever(item: DeletedRecording) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_forever)
            .setMessage(R.string.delete_forever_confirm)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete_forever) { _, _ -> deleteForever(item) }
            .show()
    }

    private fun deleteForever(item: DeletedRecording) {
        lifecycleScope.launch {
            if (PlaybackSession.uri == item.uri) {
                PlaybackSession.stop()
                stopService(android.content.Intent(this@RecentlyDeletedActivity, PlaybackService::class.java))
            }
            val ok = runCatching {
                withContext(Dispatchers.IO) {
                    if (DocumentRecordings.contains(this@RecentlyDeletedActivity, item.uri)) {
                        DocumentRecordings.deleteForever(this@RecentlyDeletedActivity, item.uri)
                    } else contentResolver.delete(item.uri, null, null) > 0
                }
            }.getOrDefault(false)
            if (ok) {
                PreferencesManager(this@RecentlyDeletedActivity).removeMarkers(item.uri.toString())
            }
            Toast.makeText(
                this@RecentlyDeletedActivity,
                if (ok) R.string.recording_deleted else R.string.delete_forever_failed,
                Toast.LENGTH_SHORT,
            ).show()
            loadItems()
        }
    }

    private data class DeletedRecording(val uri: Uri, val title: String, val details: String, val recordedAt: Date)

    private class DeletedRecordingsAdapter(
        private val restore: (DeletedRecording) -> Unit,
        private val deleteForever: (DeletedRecording) -> Unit,
    ) : RecyclerView.Adapter<DeletedRecordingViewHolder>() {
        private val items = mutableListOf<DeletedRecording>()

        fun submitList(values: List<DeletedRecording>) {
            items.clear()
            items.addAll(values)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DeletedRecordingViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_recently_deleted, parent, false)
            return DeletedRecordingViewHolder(view)
        }

        override fun onBindViewHolder(holder: DeletedRecordingViewHolder, position: Int) {
            val item = items[position]
            holder.title.text = item.title
            holder.details.text = item.details
            holder.restore.setOnClickListener { restore(item) }
            holder.deleteForever.setOnClickListener { deleteForever(item) }
        }

        override fun getItemCount() = items.size
    }

    private class DeletedRecordingViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.deletedTitle)
        val details: TextView = view.findViewById(R.id.deletedDate)
        val restore: MaterialButton = view.findViewById(R.id.restoreButton)
        val deleteForever: MaterialButton = view.findViewById(R.id.deleteForeverButton)
    }
}
