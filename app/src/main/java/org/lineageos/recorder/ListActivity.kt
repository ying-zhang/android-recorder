/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder

import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.selection.SelectionPredicates
import androidx.recyclerview.selection.SelectionTracker
import androidx.recyclerview.selection.StorageStrategy
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lineageos.recorder.ext.scheduleShowSoftInput
import org.lineageos.recorder.list.RecordingItemCallbacks
import org.lineageos.recorder.list.RecordingItemDetailsLookup
import org.lineageos.recorder.list.RecordingsAdapter
import org.lineageos.recorder.models.Recording
import org.lineageos.recorder.utils.RecordIntentHelper
import org.lineageos.recorder.utils.ExportHelper
import org.lineageos.recorder.viewmodels.RecordingsViewModel

class ListActivity : AppCompatActivity() {
    private lateinit var library: LibraryPanel
    // View models
    private val model: RecordingsViewModel by viewModels()

    // Views
    private val listEmptyTextView by lazy { findViewById<TextView>(R.id.listEmptyTextView) }
    private val listLoadingProgressBar by lazy { findViewById<ProgressBar>(R.id.listLoadingProgressBar) }
    private val listRecyclerView by lazy { findViewById<RecyclerView>(R.id.listRecyclerView) }
    private val toolbar by lazy { findViewById<Toolbar>(R.id.toolbar) }

    // System services
    private val inputMethodManager by lazy { getSystemService(InputMethodManager::class.java) }

    // Adapters
    private val recordingItemCallbacks = object : RecordingItemCallbacks {
        override fun onPlay(recording: Recording) {
            this@ListActivity.onPlay(recording)
        }

        override fun onShare(recording: Recording) {
            this@ListActivity.onShare(recording)
        }

        override fun onExport(recording: Recording) {
            this@ListActivity.onExport(recording)
        }

        override fun onDelete(recording: Recording) {
            this@ListActivity.onDelete(recording)
        }

        override fun onRename(recording: Recording) {
            this@ListActivity.onRename(recording)
        }
    }
    private val recordingsAdapter by lazy { RecordingsAdapter(model, recordingItemCallbacks) }

    // Selection
    private var selectionTracker: SelectionTracker<Recording>? = null

    private val selectionTrackerObserver =
        object : SelectionTracker.SelectionObserver<Recording>() {
            override fun onSelectionChanged() {
                super.onSelectionChanged()

                updateSelection()
            }

            override fun onSelectionRefresh() {
                super.onSelectionRefresh()

                updateSelection()
            }

            override fun onSelectionRestored() {
                super.onSelectionRestored()

                updateSelection()
            }
        }

    private var actionMode: ActionMode? = null
    private var allRecordings: List<Recording> = emptyList()
    private var hasLoadedRecordings = false
    private val defaultEmptyText by lazy { listEmptyTextView.text }
    private val preferences by lazy { org.lineageos.recorder.utils.PreferencesManager(this) }
    private var pendingRenameUri: android.net.Uri? = null
    private var pendingExportRecording: Recording? = null
    private val createDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument(ExportHelper.mimeTypeFor(""))) { destination ->
            val recording = pendingExportRecording
            pendingExportRecording = null
            if (recording == null || destination == null) return@registerForActivityResult

            lifecycleScope.launch {
                val saved = withContext(Dispatchers.IO) {
                    ExportHelper.copyToDocument(this@ListActivity, recording.uri, destination)
                }
                Toast.makeText(
                    this@ListActivity,
                    if (saved) R.string.export_done else R.string.export_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }

    private fun showFilteredRecordings() {
        val visible = allRecordings
        recordingsAdapter.submitList(visible)
        listEmptyTextView.text = defaultEmptyText
        if (hasLoadedRecordings) {
            changeEmptyView(visible.isEmpty())
            if (visible.isEmpty()) {
                endSelectionMode()
            }
        }
        updateMenuState()
        val pending = pendingRenameUri
        visible.firstOrNull { it.uri == pending }?.let {
            pendingRenameUri = null
            onRename(it)
        }
    }

    override fun onResume() {
        super.onResume()
        library.refresh()
        if (preferences.renameAfterRecording) {
            preferences.lastItemUri?.let {
                if (preferences.pendingRenameUri == it.toString()) {
                    pendingRenameUri = it
                    preferences.pendingRenameUri = null
                }
            }
        }
        showFilteredRecordings()
    }

    private val actionModeCallback = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean {
            menuInflater.inflate(
                R.menu.menu_list_action_mode,
                menu
            )
            menu?.findItem(R.id.playSelected)?.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?) = false

        override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?) =
            selectionTracker?.selection?.toList()?.toTypedArray()?.takeUnless {
                it.isEmpty()
            }?.let { selection ->
                when (item?.itemId) {
                    R.id.playSelected, R.id.listSelected -> {
                        val keys = selection.map { it.uri.toString() }.toSet()
                        val tracks = recordingTracks().filter { it.uri in keys }
                        if (tracks.isNotEmpty()) {
                            if (item.itemId == R.id.playSelected) library.dialogs.chooseMode {
                                library.start(tracks, tracks.first(), it)
                            } else library.dialogs.add(tracks)
                        }
                        selectionTracker?.clearSelection()
                        true
                    }
                    R.id.deleteForever -> {
                        MaterialAlertDialogBuilder(this@ListActivity)
                            .setTitle(R.string.delete_selected_title)
                            .setMessage(getString(R.string.move_selected_to_recently_deleted))
                            .setPositiveButton(R.string.delete) { _: DialogInterface?, _: Int ->
                                lifecycleScope.launch {
                                    val ok = model.deleteRecordings(*selection)
                                    if (ok) {
                                        selectionTracker?.clearSelection()
                                    } else {
                                        Toast.makeText(
                                            this@ListActivity,
                                            R.string.delete_failed,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()

                        true
                    }

                    R.id.share -> {
                        val uris = selection.map { it.uri }

                        startActivity(RecordIntentHelper.getShareIntents(uris, TYPE_AUDIO))

                        true
                    }

                    else -> false
                }
            } ?: false

        override fun onDestroyActionMode(mode: ActionMode?) {
            selectionTracker?.clearSelection()
        }
    }

    private val inSelectionModeObserver = Observer { inSelectionMode: Boolean ->
        if (inSelectionMode) {
            startSelectionMode()
        } else {
            endSelectionMode()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        pendingExportRecording = savedInstanceState?.getParcelable(KEY_PENDING_EXPORT)
        @Suppress("DEPRECATION")
        pendingRenameUri = savedInstanceState?.getParcelable("pending_rename")

        setContentView(R.layout.activity_list)

        // Setup edge-to-edge
        WindowCompat.setDecorFitsSystemWindows(window, false)

        library = LibraryPanel(this, savedInstanceState) {
            selectionTracker?.clearSelection()
            invalidateOptionsMenu()
            showFilteredRecordings()
        }
        setSupportActionBar(toolbar)
        title = getString(R.string.app_name)
        findViewById<View>(R.id.startRecordingButton).setOnClickListener {
            startActivity(Intent(this, RecorderActivity::class.java)
                .putExtra(RecorderActivity.EXTRA_START_RECORDING, true))
        }
        supportActionBar?.let {
            it.setDisplayShowHomeEnabled(false)
            it.setDisplayHomeAsUpEnabled(false)
        }

        listRecyclerView.layoutManager = LinearLayoutManager(this)
        listRecyclerView.adapter = recordingsAdapter

        val root = findViewById<View>(R.id.listRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            library.sessionChanged()
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(root)
        selectionTracker = SelectionTracker.Builder(
            "recordings",
            listRecyclerView,
            recordingsAdapter.itemKeyProvider,
            RecordingItemDetailsLookup(listRecyclerView),
            StorageStrategy.createParcelableStorage(Recording::class.java),
        ).withSelectionPredicate(
            SelectionPredicates.createSelectAnything()
        ).build().also {
            recordingsAdapter.selectionTracker = it
            it.addObserver(selectionTrackerObserver)
        }

        model.inSelectionMode.observe(this, inSelectionModeObserver)

        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.recordings.collectLatest {
                    allRecordings = it
                    hasLoadedRecordings = true
                    showFilteredRecordings()

                    listLoadingProgressBar.isVisible = false
                }
            }
        }
    }

    fun recordingTracks() = allRecordings.map { Track(it.uri.toString(), it.title, true, it.duration) }

    override fun onStart() {
        super.onStart()
        PlaybackSession.addListener(library.sessionChanged)
        library.sessionChanged()
    }

    override fun onStop() {
        PlaybackSession.removeListener(library.sessionChanged)
        super.onStop()
    }

    fun onPlay(recording: Recording) {
        PlaybackSession.stop()
        startActivity(Intent(this, PlaybackActivity::class.java)
            .putExtra(PlaybackActivity.EXTRA_URI, recording.uri.toString())
            .putExtra(PlaybackActivity.EXTRA_TITLE, recording.title)
            .putExtra(PlaybackActivity.EXTRA_AUTOPLAY, false))
    }

    fun onShare(recording: Recording) {
        startActivity(RecordIntentHelper.getShareIntent(recording.uri, TYPE_AUDIO))
    }

    fun onExport(recording: Recording) {
        pendingExportRecording = recording
        val fileName = recording.title
            .substringAfterLast('/')
            .ifBlank { getString(R.string.sound_record_default_name) }
            .let { if (it.endsWith(".m4a", ignoreCase = true)) it else "$it.m4a" }
        createDocumentLauncher.launch(fileName)
    }

    fun onDelete(recording: Recording) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_title)
            .setMessage(R.string.move_to_recently_deleted)
            .setPositiveButton(R.string.delete) { _: DialogInterface?, _: Int ->
                lifecycleScope.launch {
                    val ok = model.deleteRecordings(recording)
                    if (!ok) {
                        Toast.makeText(this@ListActivity, R.string.delete_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    fun onRename(recording: Recording) {
        lateinit var alertDialog: AlertDialog
        lateinit var editText: EditText

        val onConfirm = {
            editText.text?.takeIf { it.isNotEmpty() }?.let { editable ->
                lifecycleScope.launch {
                    val ok = model.renameRecording(recording, editable.toString())
                    if (!ok) {
                        Toast.makeText(this@ListActivity, R.string.rename_failed, Toast.LENGTH_SHORT).show()
                    }
                }

                true
            } ?: false
        }

        val view = layoutInflater.inflate(
            R.layout.dialog_content_rename,
            null,
            false
        )
        editText = view.findViewById<EditText>(R.id.nameEditText).apply {
            setText(recording.title)
            setSelection(0, recording.title.length)
            setOnEditorActionListener { _, actionId, _ ->
                when (actionId) {
                    EditorInfo.IME_ACTION_UNSPECIFIED,
                    EditorInfo.IME_ACTION_DONE -> {
                        onConfirm().also {
                            if (it) {
                                alertDialog.dismiss()
                            }
                        }
                    }

                    else -> false
                }
            }
        }

        alertDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.list_edit_title)
            .setView(view)
            .setPositiveButton(R.string.list_edit_confirm) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .also {
                editText.requestFocus()
                inputMethodManager.scheduleShowSoftInput(editText, 0)
            }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        super.onCreateOptionsMenu(menu)
        val inflater = menuInflater
        inflater.inflate(R.menu.menu_list, menu)
        return true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        library.save(outState)
        outState.putParcelable(KEY_PENDING_EXPORT, pendingExportRecording)
        outState.putParcelable("pending_rename", pendingRenameUri)
    }

    private fun updateMenuState() {
        toolbar.menu.findItem(R.id.action_delete_all)?.isEnabled = recordingsAdapter.itemCount > 0
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val deleteAllItem = menu.findItem(R.id.action_delete_all)
        val hasItems = recordingsAdapter.itemCount > 0
        deleteAllItem.isVisible = library.recordings
        menu.findItem(R.id.action_recently_deleted).isVisible = library.recordings
        deleteAllItem.setEnabled(hasItems)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem) = when (item.itemId) {
        R.id.action_recently_deleted -> {
            startActivity(Intent(this, RecentlyDeletedActivity::class.java))
            true
        }
        R.id.action_settings -> {
            startActivity(Intent(this, SettingsActivity::class.java))
            true
        }
        R.id.action_delete_all -> {
            promptDeleteAllRecordings()
            true
        }

        else -> false
    }

    private fun updateSelection() {
        model.inSelectionMode.value = selectionTracker?.hasSelection() == true

        selectionTracker?.selection?.count()?.takeIf { it > 0 }?.let {
            startSelectionMode().apply {
                title = resources.getQuantityString(
                    R.plurals.recording_selection_count, it, it
                )
            }
        }
    }

    private fun startSelectionMode() = actionMode ?: toolbar.startActionMode(
        actionModeCallback
    ).also {
        actionMode = it
    }

    private fun endSelectionMode() {
        actionMode?.finish()
        actionMode = null
    }

    override fun onActionModeFinished(mode: ActionMode) {
        super.onActionModeFinished(mode)
        endSelectionMode()
    }

    private fun changeEmptyView(isEmpty: Boolean) {
        listEmptyTextView.isVisible = library.recordings && isEmpty
        listRecyclerView.isVisible = library.recordings && !isEmpty
    }

    private fun promptDeleteAllRecordings() {
        if (recordingsAdapter.itemCount == 0) {
            return
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_all_title)
            .setMessage(getString(R.string.move_selected_to_recently_deleted))
            .setPositiveButton(R.string.delete) { _: DialogInterface?, _: Int ->
                lifecycleScope.launch {
                    val ok = model.deleteRecordings(*allRecordings.toTypedArray())
                    if (!ok) {
                        Toast.makeText(this@ListActivity, R.string.delete_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    companion object {
        private const val TYPE_AUDIO = "audio/*"
        private const val KEY_PENDING_EXPORT = "pending_export"
    }
}
