/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder.list

import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.view.menu.MenuBuilder
import androidx.appcompat.view.menu.MenuPopupHelper
import androidx.appcompat.widget.PopupMenu
import androidx.lifecycle.Observer
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.recyclerview.selection.ItemDetailsLookup
import androidx.recyclerview.selection.ItemKeyProvider
import androidx.recyclerview.selection.SelectionTracker
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import org.lineageos.recorder.R
import org.lineageos.recorder.models.Recording
import org.lineageos.recorder.viewmodels.RecordingsViewModel
import java.text.SimpleDateFormat
import java.util.Locale

class RecordingsAdapter(
    private val model: RecordingsViewModel,
    private val callbacks: RecordingItemCallbacks,
) : ListAdapter<Recording, RecordingsAdapter.ViewHolder>(diffCallback) {
    // We store a reverse lookup list for performance reasons
    private var recordingToIndex: Map<Recording, Int>? = null

    var selectionTracker: SelectionTracker<Recording>? = null

    val itemKeyProvider = object : ItemKeyProvider<Recording>(SCOPE_CACHED) {
        override fun getKey(position: Int) = getItem(position)

        override fun getPosition(key: Recording) = recordingToIndex?.get(key) ?: -1
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = ViewHolder(
        LayoutInflater.from(parent.context).inflate(R.layout.list_item, parent, false),
    )

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val recording = getItem(position)

        val selectionStatus = selectionTracker?.isSelected(recording) == true

        val label = monthFormatter.format(recording.dateAdded)
        val showMonth = position == 0 || label != monthFormatter.format(getItem(position - 1).dateAdded)
        holder.bind(recording, selectionStatus, if (showMonth) label else null)
    }

    override fun onCurrentListChanged(
        previousList: MutableList<Recording>,
        currentList: MutableList<Recording>
    ) {
        super.onCurrentListChanged(previousList, currentList)

        val previousIndices = recordingToIndex
        val dataTypeToIndex = mutableMapOf<Recording, Int>()
        for (i in currentList.indices) {
            dataTypeToIndex[currentList[i]] = i
        }
        this.recordingToIndex = dataTypeToIndex.toMap()

        // DiffUtil only compares the recording itself. Its month header also depends on
        // the preceding item, which can change on insertion, removal or restore.
        currentList.forEachIndexed { index, item ->
            val oldIndex = previousIndices?.get(item) ?: return@forEachIndexed
            if (previousList.getOrNull(oldIndex - 1)?.dateAdded !=
                currentList.getOrNull(index - 1)?.dateAdded) {
                notifyItemChanged(index)
            }
        }
    }

    override fun onViewAttachedToWindow(holder: ViewHolder) {
        super.onViewAttachedToWindow(holder)

        holder.onViewAttachedToWindow()
    }

    override fun onViewDetachedFromWindow(holder: ViewHolder) {
        super.onViewDetachedFromWindow(holder)

        holder.onViewDetachedToWindow()
    }

    inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        // Views
        private val dateTextView by lazy { itemView.findViewById<TextView>(R.id.dateTextView) }
        private val menuImageView by lazy { itemView.findViewById<ImageView>(R.id.menuImageView) }
        private val playImageView by lazy { itemView.findViewById<ImageView>(R.id.playImageView) }
        private val titleTextView by lazy { itemView.findViewById<TextView>(R.id.titleTextView) }

        private lateinit var recording: Recording

        // Selection
        private var inSelectionMode = false
        private var isSelected = false

        private val inSelectionModeObserver = Observer { inSelectionMode: Boolean ->
            this.inSelectionMode = inSelectionMode

            updateSelection()
        }

        val itemDetails = object : ItemDetailsLookup.ItemDetails<Recording>() {
            override fun getPosition() = bindingAdapterPosition
            override fun getSelectionKey() = recording
        }

        init {
            itemView.setOnClickListener { callbacks.onPlay(recording) }
            itemView.findViewById<View>(R.id.recordingCard).setOnClickListener { callbacks.onPlay(recording) }
            playImageView.setOnClickListener { callbacks.onPlay(recording) }
            menuImageView.setOnClickListener { showPopupMenu(it) }
        }

        fun onViewAttachedToWindow() {
            itemView.findViewTreeLifecycleOwner()?.let {
                model.inSelectionMode.observe(it, inSelectionModeObserver)
            }
        }

        fun onViewDetachedToWindow() {
            model.inSelectionMode.removeObserver(inSelectionModeObserver)
        }

        fun bind(recording: Recording, isSelected: Boolean = false, month: String? = null) {
            itemView.findViewById<TextView>(R.id.monthHeaderTextView).apply {
                text = month
                visibility = if (month == null) View.GONE else View.VISIBLE
            }
            this.recording = recording
            this.isSelected = isSelected

            titleTextView.text = recording.title
            dateTextView.text = itemView.context.getString(
                R.string.recording_summary,
                recordedAtFormatter.format(recording.dateAdded),
                android.text.format.DateUtils.formatElapsedTime(recording.duration / 1000L),
            )

            updateSelection()
        }

        private fun updateSelection(
            inSelectionMode: Boolean = this.inSelectionMode,
            isSelected: Boolean = this.isSelected,
        ) {
            itemView.findViewById<View>(R.id.recordingCard).isSelected = inSelectionMode && isSelected
            playImageView.contentDescription = itemView.context.getString(
                when {
                    !inSelectionMode -> R.string.open_recording
                    isSelected -> R.string.list_item_selected
                    else -> R.string.list_item_not_selected
                }
            )
            playImageView.setImageResource(
                when (inSelectionMode) {
                    false -> R.drawable.ic_mic
                    true -> when (isSelected) {
                        false -> R.drawable.ic_radio_button_unchecked
                        true -> R.drawable.ic_check_circle
                    }
                }
            )
        }

        @Suppress("RestrictedApi")
        private fun showPopupMenu(view: View) {
            val wrapper = ContextThemeWrapper(
                itemView.context,
                R.style.AppTheme_PopupMenuOverlapAnchor
            )
            val popupMenu = PopupMenu(wrapper, view, Gravity.NO_GRAVITY)
            popupMenu.inflate(R.menu.menu_list_item)
            popupMenu.setOnMenuItemClickListener { item: MenuItem -> onActionSelected(item.itemId) }
            val helper = MenuPopupHelper(
                wrapper,
                (popupMenu.menu as MenuBuilder),
                view
            )
            helper.setForceShowIcon(true)
            helper.show()
        }

        private fun onActionSelected(actionId: Int) = when (actionId) {
            R.id.action_export -> {
                callbacks.onExport(recording)
                true
            }
            R.id.action_rename -> {
                callbacks.onRename(recording)
                true
            }

            R.id.action_share -> {
                callbacks.onShare(recording)
                true
            }

            R.id.action_delete -> {
                callbacks.onDelete(recording)
                true
            }

            else -> false
        }
    }

    companion object {
        private val diffCallback = object : DiffUtil.ItemCallback<Recording>() {
            override fun areItemsTheSame(
                oldItem: Recording,
                newItem: Recording
            ) = oldItem.uri == newItem.uri

            override fun areContentsTheSame(
                oldItem: Recording,
                newItem: Recording
            ) = oldItem == newItem
        }

        private val recordedAtFormatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        private val monthFormatter = android.icu.text.SimpleDateFormat("yMMMM", Locale.getDefault())
    }
}
