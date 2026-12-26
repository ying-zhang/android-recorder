/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import android.content.Context
import android.widget.EditText
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder

internal class AudioDialogs(private val context: Context, private val library: AudioLibrary,
                            private val changed: () -> Unit = {}) {
    fun label(name: String) = name.ifEmpty { context.getString(R.string.audio_favorites) }

    fun actions(title: String, options: Map<Int, () -> Unit>) {
        MaterialAlertDialogBuilder(context).setTitle(title)
            .setItems(options.keys.map { context.getString(it) }.toTypedArray()) { _, which ->
                options.values.elementAt(which)()
            }.show()
    }

    fun chooseMode(select: (PlayMode) -> Unit) {
        val modes = PlayMode.values()
        MaterialAlertDialogBuilder(context).setTitle(R.string.audio_mode)
            .setItems(modes.map { context.getString(it.label) }.toTypedArray()) { _, which ->
                select(modes[which])
            }.show()
    }

    fun nameDialog(old: String? = null, save: (String) -> Unit) {
        val input = EditText(context).apply {
            hint = context.getString(R.string.audio_name)
            setSingleLine()
            setText(old)
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(if (old == null) R.string.audio_new_list else R.string.rename)
            .setView(input).setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null).show()
        dialog.getButton(-1).setOnClickListener {
            val name = input.text.toString().trim()
            if (name.isEmpty() || name in library.playlists || name == label("")) {
                input.error = context.getString(R.string.audio_invalid)
            } else {
                save(name)
                dialog.dismiss()
                changed()
            }
        }
    }

    fun add(tracks: List<Track>) {
        val names = listOf(AudioLibrary.FAVORITES) + library.playlists
        val labels = names.map(::label) + context.getString(R.string.audio_new_list)
        MaterialAlertDialogBuilder(context).setTitle(R.string.audio_add_list)
            .setItems(labels.toTypedArray()) { _, index ->
                if (index == names.size) nameDialog { library.save(it, tracks) }
                else {
                    val name = names[index]
                    library.save(name, library.playlist(name) + tracks)
                    Toast.makeText(context, context.getString(R.string.audio_added, label(name)), Toast.LENGTH_SHORT).show()
                    changed()
                }
            }.show()
    }

    fun trackOptions(track: Track) {
        val favorites = library.playlist(AudioLibrary.FAVORITES)
        val saved = favorites.any { it.uri == track.uri }
        val favorite = if (saved) R.string.audio_unfavorite else R.string.audio_favorite
        actions(track.title, mapOf(
            favorite to {
                library.save(AudioLibrary.FAVORITES,
                    if (saved) favorites.filterNot { it.uri == track.uri } else favorites + track)
                changed()
            },
            R.string.audio_add_list to { add(listOf(track)) },
            R.string.audio_resume to {
                MaterialAlertDialogBuilder(context)
                    .setMultiChoiceItems(arrayOf(context.getString(R.string.audio_resume)),
                        booleanArrayOf(PlaybackSession.rememberExternal())) { _, _, checked ->
                        PlaybackSession.rememberExternal(checked)
                    }.setPositiveButton(android.R.string.ok, null).show()
            }
        ))
    }

    fun queue() {
        val q = PlaybackSession.queue ?: return
        val tracks = q.tracks.toList()
        val labels = tracks.map { (if (it == q.current) "▶  " else "") + it.title }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(context.getString(R.string.audio_queue_title, tracks.size) +
                if (tracks.size > 1) "\n" + context.getString(R.string.audio_queue_hint) else "")
            .setItems(labels.toTypedArray()) { _, index -> PlaybackSession.jump(tracks[index]) }
            .setNeutralButton(R.string.audio_queue_save) { _, _ -> add(tracks) }
            .setNegativeButton(R.string.cancel, null).show()
        dialog.listView.setSelection(tracks.indexOf(q.current))
        dialog.listView.setOnItemLongClickListener { _, _, index, _ ->
            val track = tracks[index]
            dialog.dismiss()
            val options = linkedMapOf<Int, () -> Unit>()
            if (index > 0) options[R.string.audio_move_up] = { q.move(track, -1); queue() }
            if (index < tracks.lastIndex) options[R.string.audio_move_down] = { q.move(track, 1); queue() }
            if (track != q.current) options[R.string.audio_remove] = { PlaybackSession.removeFromQueue(track); queue() }
            options[R.string.audio_add_list] = { add(listOf(track)) }
            actions(track.title, options)
            true
        }
    }
}
