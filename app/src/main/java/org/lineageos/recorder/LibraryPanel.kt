/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.text.format.DateUtils
import android.widget.ImageButton
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class LibraryPanel(private val host: ListActivity, state: Bundle?, private val tabChanged: () -> Unit) {
    private val library = AudioLibrary(host)
    val dialogs = AudioDialogs(host, library) { selected.clear(); render() }
    private val tabs = host.findViewById<TabLayout>(R.id.libraryTabs)
    val recordings get() = tabs.selectedTabPosition == 0
    private val external get() = tabs.selectedTabPosition == 1
    private val panel = host.findViewById<View>(R.id.libraryPanel)
    private val items = host.findViewById<ListView>(R.id.libraryItems)
    private val empty = host.findViewById<TextView>(R.id.libraryEmpty)
    private val access = host.findViewById<Button>(R.id.libraryAccess)
    private val play = host.findViewById<Button>(R.id.libraryPlay)
    private val add = host.findViewById<Button>(R.id.libraryAdd)
    private val more = host.findViewById<Button>(R.id.libraryMore)
    private val mini = host.findViewById<View>(R.id.miniPlayer)
    private val mic = host.findViewById<View>(R.id.startRecordingButton)
    private val selected = mutableSetOf<String>()
    private var music = emptyList<Track>()
    private var tracks = emptyList<Track>()
    private var names = emptyList<String>()
    private var playlist: String? = state?.getString("playlist")
    private var scan: Job? = null
    private val showingNames get() = !external && playlist == null
    private val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE
    private fun granted() = host.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    private val prefs = host.getSharedPreferences("library_ui", 0)
    private val request = host.registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refresh()
    }
    private val files = host.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        import(it, false)
    }
    private val tree = host.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) import(listOf(it), true)
    }
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (selected.isNotEmpty()) selected.clear() else playlist = null
            render()
        }
    }
    private val adapter = object : BaseAdapter() {
        override fun getCount() = if (showingNames) names.size else tracks.size
        override fun getItem(position: Int) = if (showingNames) dialogs.label(names[position]) else tracks[position].title
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: host.layoutInflater.inflate(R.layout.list_item, parent, false)
            val track = if (showingNames) null else tracks[position]
            val checked = track?.uri in selected
            val card = row.findViewById<View>(R.id.recordingCard)
            val icon = row.findViewById<ImageView>(R.id.playImageView)
            val menu = row.findViewById<View>(R.id.menuImageView)
            val title = getItem(position)
            row.findViewById<TextView>(R.id.titleTextView).text = title
            row.findViewById<TextView>(R.id.dateTextView).text = if (track == null) {
                host.getString(R.string.audio_count, library.playlist(names[position]).size)
            } else {
                val format = title.substringAfterLast('.', "").uppercase().ifBlank { host.getString(R.string.audio_library) }
                if (track.duration > 0) host.getString(R.string.recording_summary, format,
                    DateUtils.formatElapsedTime(track.duration / 1000)) else format
            }
            card.setBackgroundResource(if (track?.recording == true) R.drawable.bg_recording_card else R.drawable.bg_audio_card)
            card.isSelected = checked
            icon.setImageResource(when {
                checked -> R.drawable.ic_check_circle
                selected.isNotEmpty() -> R.drawable.ic_radio_button_unchecked
                track?.recording == true -> R.drawable.ic_mic
                else -> R.drawable.ic_library_music
            })
            icon.contentDescription = host.getString(when {
                checked -> R.string.list_item_selected
                selected.isNotEmpty() -> R.string.list_item_not_selected
                showingNames -> R.string.audio_lists
                else -> R.string.play
            })
            for (view in listOf(card, icon)) {
                view.setOnClickListener { click(position) }
                view.setOnLongClickListener {
                    if (track == null) manage(names[position]) else toggle(track)
                    true
                }
            }
            menu.isVisible = selected.isEmpty() && (track != null || names[position].isNotEmpty())
            menu.setOnClickListener {
                if (track == null) manage(names[position])
                else dialogs.actions(title, mapOf(
                    R.string.play to { click(position) },
                    R.string.audio_select to { toggle(track) },
                    R.string.audio_add_list to { dialogs.add(listOf(track)) },
                    R.string.audio_remove to { remove(listOf(track)) }
                ))
            }
            return row
        }
    }

    init {
        host.onBackPressedDispatcher.addCallback(host, back)
        items.adapter = adapter
        access.setOnClickListener {
            if (host.shouldShowRequestPermissionRationale(permission)) request.launch(permission)
            else host.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + host.packageName)))
        }
        play.setOnClickListener {
            val choices = chosen()
            if (choices.isNotEmpty()) dialogs.chooseMode { start(choices, choices.first(), it) }
        }
        add.setOnClickListener {
            when {
                selected.isNotEmpty() -> dialogs.add(chosen())
                external -> dialogs.actions(host.getString(R.string.audio_add), mapOf(
                    R.string.audio_import to { files.launch(arrayOf("audio/*")) },
                    R.string.audio_folder to { tree.launch(null) }
                ))
                showingNames -> dialogs.nameDialog { library.save(it, emptyList()) }
                else -> addToCurrent()
            }
        }
        more.setOnClickListener { options() }
        host.findViewById<View>(R.id.miniTitle).setOnClickListener { openPlayer() }
        host.findViewById<View>(R.id.miniPlay).setOnClickListener {
            PlaybackSession.toggle()
            if (PlaybackSession.isPlaying()) PlaybackService.start(host)
        }
        host.findViewById<View>(R.id.miniPrevious).setOnClickListener { PlaybackSession.skip(true) }
        host.findViewById<View>(R.id.miniNext).setOnClickListener { PlaybackSession.skip() }
        host.findViewById<View>(R.id.miniClose).setOnClickListener { PlaybackSession.stop() }
        tabs.selectTab(tabs.getTabAt(state?.getInt("tab") ?: 0))
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                selected.clear()
                playlist = null
                items.setSelection(0)
                tabChanged()
                refresh()
                if (external && !granted() && !prefs.getBoolean("asked", false)) {
                    prefs.edit().putBoolean("asked", true).apply()
                    request.launch(permission)
                }
            }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) {
                if (!recordings) {
                    selected.clear()
                    playlist = null
                    refresh()
                }
            }
        })
    }

    fun save(state: Bundle) {
        state.putInt("tab", tabs.selectedTabPosition)
        state.putString("playlist", playlist)
    }

    private fun import(uris: List<Uri>, folder: Boolean) {
        if (uris.isEmpty()) return
        host.lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) { library.importDocuments(uris, folder) }
            if (count < uris.size) reportFailure()
            refresh()
        }
    }

    private fun reportFailure() = Toast.makeText(host, R.string.audio_failed, Toast.LENGTH_LONG).show()

    fun refresh() {
        scan?.cancel()
        render()
        if (!recordings) scan = host.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { library.scan(granted()) }
            music = result.tracks
            if (result.unavailable) reportFailure()
            render()
        }
    }

    private fun render() {
        panel.isVisible = !recordings
        mic.isVisible = recordings
        back.isEnabled = !recordings && (selected.isNotEmpty() || playlist != null)
        host.title = host.getString(R.string.app_name)
        if (recordings) return
        val firstVisible = items.firstVisiblePosition
        val top = items.getChildAt(0)?.top ?: 0
        access.isVisible = external && !granted()
        names = listOf(AudioLibrary.FAVORITES) + library.playlists
        tracks = if (external) music else playlist?.let(library::playlist).orEmpty()
        selected.retainAll(tracks.map { it.uri }.toSet())
        val selecting = selected.isNotEmpty()
        host.title = when {
            selecting -> host.getString(R.string.audio_selected, selected.size)
            playlist != null -> dialogs.label(playlist!!)
            else -> host.getString(if (external) R.string.audio_library else R.string.audio_lists)
        }
        play.isVisible = !showingNames
        play.isEnabled = tracks.isNotEmpty()
        play.setText(if (selecting) R.string.play else R.string.audio_play_all)
        add.setText(when {
            selecting -> R.string.audio_add_list
            showingNames -> R.string.audio_new_list
            else -> R.string.audio_add
        })
        more.isVisible = !showingNames
        adapter.notifyDataSetChanged()
        if (firstVisible in 0 until adapter.count) items.setSelectionFromTop(firstVisible, top)
        empty.isVisible = adapter.isEmpty
    }

    private fun chosen() = tracks.filter { selected.isEmpty() || it.uri in selected }

    private fun click(position: Int) {
        when {
            showingNames -> { playlist = names[position]; render(); items.setSelection(0) }
            selected.isNotEmpty() -> toggle(tracks[position])
            else -> start(tracks, tracks[position], PlayMode.ORDER)
        }
    }

    private fun toggle(track: Track) {
        if (!selected.add(track.uri)) selected.remove(track.uri)
        render()
    }

    fun start(list: List<Track>, first: Track, mode: PlayMode) {
        selected.clear()
        render()
        PlaybackSession.startQueue(host, list, first, mode, true)
        if (!PlaybackSession.isOpen) {
            Toast.makeText(host, R.string.audio_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        PlaybackService.start(host)
        openPlayer()
    }

    private fun openPlayer() {
        val uri = PlaybackSession.uri ?: return
        host.startActivity(Intent(host, PlaybackActivity::class.java)
            .putExtra(PlaybackActivity.EXTRA_URI, uri.toString())
            .putExtra(PlaybackActivity.EXTRA_TITLE, PlaybackSession.title))
    }

    val sessionChanged: () -> Unit = {
        val session = PlaybackSession
        mini.isVisible = session.isOpen
        host.findViewById<TextView>(R.id.miniTitle).text = session.title
        val multiple = (session.queue?.tracks?.size ?: 0) > 1
        host.findViewById<View>(R.id.miniPrevious).isVisible = multiple
        host.findViewById<View>(R.id.miniNext).isVisible = multiple
        host.findViewById<ImageButton>(R.id.miniPlay).apply {
            setImageResource(if (session.isPlaying()) R.drawable.ic_pause else R.drawable.ic_play_arrow)
            contentDescription = host.getString(if (session.isPlaying()) R.string.pause else R.string.play)
        }
        val params = mic.layoutParams as ViewGroup.MarginLayoutParams
        params.bottomMargin = ((if (session.isOpen) 88 else 24) * host.resources.displayMetrics.density).toInt()
        mic.layoutParams = params
        val list = host.findViewById<View>(R.id.listRecyclerView)
        list.setPadding(0, 0, 0, params.bottomMargin + (80 * host.resources.displayMetrics.density).toInt())
    }

    private fun addToCurrent() {
        val name = playlist ?: return
        val keys = tracks.map { it.uri }.toSet()
        val candidates = (music + host.recordingTracks()).filterNot { it.uri in keys }
        if (candidates.isEmpty()) {
            Toast.makeText(host, R.string.audio_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val checked = BooleanArray(candidates.size)
        MaterialAlertDialogBuilder(host).setTitle(R.string.audio_add)
            .setMultiChoiceItems(candidates.map { it.title }.toTypedArray(), checked) { _, index, value ->
                checked[index] = value
            }.setPositiveButton(R.string.audio_add) { _, _ ->
                library.save(name, tracks + candidates.filterIndexed { i, _ -> checked[i] })
                render()
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun options() {
        val options = linkedMapOf<Int, () -> Unit>()
        if (tracks.isNotEmpty()) options[R.string.audio_all] = {
            selected.addAll(tracks.map { it.uri })
            render()
        }
        if (selected.isNotEmpty()) {
            options[R.string.cancel] = { selected.clear(); render() }
            options[R.string.audio_remove] = { remove(chosen()) }
            if (!external && selected.size == 1) {
                val index = tracks.indexOf(chosen().first())
                if (index > 0) options[R.string.audio_move_up] = { move(index, -1) }
                if (index < tracks.lastIndex) options[R.string.audio_move_down] = { move(index, 1) }
            }
        } else if (external) {
            options[R.string.audio_refresh] = ::refresh
            options[R.string.audio_restore] = { library.restoreHidden(); refresh() }
            if (library.folders.isNotEmpty()) options[R.string.audio_folders] = {
                val folders = library.folders.toList()
                MaterialAlertDialogBuilder(host).setTitle(R.string.audio_folders)
                    .setItems(folders.map { Uri.decode(it.substringAfterLast('/')) }.toTypedArray()) { _, i ->
                        library.removeFolder(folders[i])
                        refresh()
                    }.show()
            }
        } else {
            playlist?.takeIf { it.isNotEmpty() }?.let { name ->
                options[R.string.audio_list_manage] = { manage(name) }
            }
            options[R.string.audio_lists] = { playlist = null; render() }
        }
        dialogs.actions(host.title.toString(), options)
    }

    private fun remove(removed: List<Track>) {
        confirm(R.string.audio_remove_prompt) {
            if (external) library.hide(removed)
            else library.save(playlist!!, tracks - removed.toSet())
            selected.clear()
            refresh()
        }
    }

    private fun move(index: Int, offset: Int) {
        val reordered = tracks.toMutableList()
        reordered.add(index + offset, reordered.removeAt(index))
        library.save(playlist!!, reordered)
        render()
    }

    private fun manage(name: String) {
        if (name == AudioLibrary.FAVORITES) {
            playlist = name
            render()
            return
        }
        dialogs.actions(name, mapOf(
            R.string.rename to { dialogs.nameDialog(name) {
                library.rename(name, it)
                if (playlist == name) playlist = it
            } },
            R.string.delete to { confirm(R.string.audio_delete_prompt) {
                library.delete(name)
                playlist = null
                render()
            } }
        ))
    }

    private fun confirm(message: Int, action: () -> Unit) {
        MaterialAlertDialogBuilder(host).setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ -> action() }
            .setNegativeButton(R.string.cancel, null).show()
    }
}
