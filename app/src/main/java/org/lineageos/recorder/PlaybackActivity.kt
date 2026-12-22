/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.CompoundButton
import android.widget.ImageView
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.lineageos.recorder.models.Marker
import org.lineageos.recorder.models.MarkerType
import org.lineageos.recorder.playback.PlaybackAdapter
import org.lineageos.recorder.playback.PlaybackRow
import org.lineageos.recorder.playback.PlaybackRows
import org.lineageos.recorder.ui.PlaybackWaveformView
import org.lineageos.recorder.utils.PreferencesManager
import org.lineageos.recorder.utils.WaveformLoader
import java.io.IOException

/**
 * Player with waveform, markers and chapters (split by segment markers).
 */
class PlaybackActivity : AppCompatActivity(R.layout.activity_playback) {
    // Views
    private val toolbar by lazy { findViewById<Toolbar>(R.id.toolbar) }
    private val timeTextView by lazy { findViewById<TextView>(R.id.timeTextView) }
    private val waveformView by lazy { findViewById<PlaybackWaveformView>(R.id.waveformView) }
    private val addImportantButton by lazy { findViewById<MaterialButton>(R.id.addImportantButton) }
    private val addSegmentButton by lazy { findViewById<MaterialButton>(R.id.addSegmentButton) }
    private val rewindButton by lazy { findViewById<MaterialButton>(R.id.rewindButton) }
    private val forwardButton by lazy { findViewById<MaterialButton>(R.id.forwardButton) }
    private val playPauseImageView by lazy { findViewById<ImageView>(R.id.playPauseImageView) }
    private val emptyTextView by lazy { findViewById<TextView>(R.id.emptyTextView) }
    private val rowsRecyclerView by lazy { findViewById<RecyclerView>(R.id.rowsRecyclerView) }
    private val loopSwitch by lazy { findViewById<CompoundButton>(R.id.loopSwitch) }
    private val speedOptions by lazy { findViewById<MaterialButtonToggleGroup>(R.id.speedOptions) }
    private val speedButtons = mutableListOf<MaterialButton>()
    private var bindingControls = false

    private val preferences by lazy { PreferencesManager(this) }
    private val adapter by lazy {
        PlaybackAdapter(onClick = ::onRowClick, onLongClick = ::onRowLongClick)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, TICK_MS)
        }
    }

    private val player: MediaPlayer? get() = PlaybackSession.player
    private var uri: Uri? = null
    private var recordingTitle = ""
    private val prepared: Boolean get() = PlaybackSession.prepared
    private val durationMs: Long get() = PlaybackSession.durationMs
    private val markers = mutableListOf<Marker>()
    private var waveformLoadedFor: Uri? = null
    private val sessionListener = { onSessionChanged() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val parsed = (intent.getStringExtra(EXTRA_URI) ?: intent.dataString)
            ?.let { Uri.parse(it) }
        if (parsed == null) {
            finish()
            return
        }
        uri = parsed

        setSupportActionBar(toolbar)
        PlaybackSession.addListener(sessionListener)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        recordingTitle = intent.getStringExtra(EXTRA_TITLE)
            ?: displayNameOf(parsed)
            ?: getString(R.string.sound_record_default_name)
        title = recordingTitle

        markers.addAll(preferences.getMarkers(parsed.toString()))

        rowsRecyclerView.layoutManager = LinearLayoutManager(this)
        rowsRecyclerView.adapter = adapter

        waveformView.onSeek = { fraction -> seekTo((fraction * durationMs).toLong()) }
        addImportantButton.setOnClickListener { addMarker(MarkerType.IMPORTANT) }
        addSegmentButton.setOnClickListener { addMarker(MarkerType.SEGMENT) }
        playPauseImageView.setOnClickListener { togglePlay() }
        rewindButton.setOnClickListener { seekTo(currentPosition() - SKIP_MS) }
        forwardButton.setOnClickListener { seekTo(currentPosition() + SKIP_MS) }
        SPEEDS.forEach { speed ->
            val button = layoutInflater.inflate(R.layout.playback_speed_button, speedOptions, false) as MaterialButton
            button.apply {
                id = View.generateViewId()
                text = "${speed}×"
                isSaveEnabled = false
            }
            speedButtons += button
            speedOptions.addView(button)
        }
        speedOptions.addOnButtonCheckedListener { _, checkedId, checked ->
            if (checked && !bindingControls) {
                val index = speedButtons.indexOfFirst { it.id == checkedId }
                if (index >= 0) PlaybackSession.setSpeed(SPEEDS[index])
            }
        }
        loopSwitch.apply {
            isChecked = PlaybackSession.looping
            setOnCheckedChangeListener { _, checked ->
                if (!bindingControls) PlaybackSession.setLooping(checked)
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                closePlayback()
            }
        })
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        loadPlayer(parsed)
        updateControls()
        refreshRows()
    }

    override fun onStart() {
        super.onStart()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        if (PlaybackSession.uri == uri) onSessionChanged()
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        super.onStop()
    }

    override fun onSupportNavigateUp(): Boolean {
        closePlayback()
        return true
    }

    private fun closePlayback() {
        PlaybackSession.stop()
        stopService(android.content.Intent(this, PlaybackService::class.java))
        finish()
    }

    override fun onPause() {
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        PlaybackSession.removeListener(sessionListener)
        super.onDestroy()
    }

    private fun loadPlayer(source: Uri) {
        if (!PlaybackSession.open(this, source, recordingTitle)) {
            Toast.makeText(this, R.string.playback_load_failed, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun onSessionChanged() {
        if (PlaybackSession.loadFailed) {
            Toast.makeText(this, R.string.playback_load_failed, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (!PlaybackSession.prepared || PlaybackSession.uri != uri) return
        updateProgress()
        refreshRows()
        updateControls()
        if (waveformLoadedFor != uri) {
            waveformLoadedFor = uri
            loadWaveform()
        }
        playPauseImageView.setImageResource(if (PlaybackSession.isPlaying()) R.drawable.ic_pause else R.drawable.ic_play_arrow)
        playPauseImageView.contentDescription = getString(if (PlaybackSession.isPlaying()) R.string.pause else R.string.play)
        if (intent.getBooleanExtra(EXTRA_AUTOPLAY, false)) {
            intent.removeExtra(EXTRA_AUTOPLAY)
            startPlayback()
        }
    }

    private fun loadWaveform() {
        val source = uri ?: return
        PlaybackSession.waveform?.let {
            waveformView.peaks = it
            refreshTicks()
            return
        }
        lifecycleScope.launch {
            val peaks = WaveformLoader.load(
                this@PlaybackActivity,
                source,
                durationMs,
                WAVEFORM_BINS,
            )
            if (PlaybackSession.uri != source) return@launch
            if (peaks != null) {
                PlaybackSession.setWaveform(peaks)
            }
            waveformView.peaks = peaks
            refreshTicks()
        }
    }

    private fun updateControls() {
        bindingControls = true
        loopSwitch.isChecked = PlaybackSession.looping
        val speedIndex = SPEEDS.indexOfFirst { it == PlaybackSession.speed }
        if (speedIndex >= 0) speedOptions.check(speedButtons[speedIndex].id)
        bindingControls = false
    }

    private fun togglePlay() {
        if (!prepared) return
        if (PlaybackSession.isPlaying()) pausePlayback() else startPlayback()
    }

    private fun startPlayback() {
        PlaybackSession.play()
        PlaybackService.start(this)
        playPauseImageView.setImageResource(R.drawable.ic_pause)
        playPauseImageView.contentDescription = getString(R.string.pause)
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    private fun pausePlayback() {
        PlaybackSession.pause()
        playPauseImageView.setImageResource(R.drawable.ic_play_arrow)
        playPauseImageView.contentDescription = getString(R.string.play)
        handler.removeCallbacks(ticker)
        updateProgress()
    }

    private fun currentPosition(): Long {
        return if (prepared) PlaybackSession.positionMs() else 0L
    }

    private fun seekTo(positionMs: Long) {
        if (!prepared) return
        PlaybackSession.seekTo(positionMs, play = false)
        updateProgress()
    }

    private fun updateProgress() {
        val position = currentPosition()
        timeTextView.text = getString(
            R.string.playback_time,
            PlaybackRows.formatTime(position),
            PlaybackRows.formatTime(durationMs),
        )
        if (!waveformView.isScrubbing) {
            waveformView.progress = if (durationMs > 0L) {
                position.toFloat() / durationMs
            } else {
                0f
            }
        }
    }

    private fun addMarker(type: MarkerType) {
        if (!prepared) {
            return
        }
        markers.add(Marker(currentPosition(), type))
        markers.sortBy { it.timeMs }
        persistMarkers()
        refreshRows()

        Toast.makeText(
            this,
            if (type == MarkerType.IMPORTANT) {
                R.string.marker_important_toast
            } else {
                R.string.marker_segment_toast
            },
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun persistMarkers() {
        val source = uri ?: return
        preferences.saveMarkers(source.toString(), markers.toList())
    }

    private fun refreshRows() {
        adapter.submitList(PlaybackRows.build(markers, durationMs))
        rowsRecyclerView.isVisible = markers.isNotEmpty()
        emptyTextView.isVisible = markers.isEmpty()
        refreshTicks()
    }

    private fun refreshTicks() {
        waveformView.ticks = if (durationMs > 0L) {
            markers.map {
                PlaybackWaveformView.Tick(
                    (it.timeMs.toFloat() / durationMs).coerceIn(0f, 1f),
                    it.type,
                )
            }
        } else {
            emptyList()
        }
    }

    private fun onRowClick(row: PlaybackRow) {
        when (row) {
            is PlaybackRow.Chapter -> seekTo(row.startMs)
            is PlaybackRow.Mark -> seekTo(row.marker.timeMs)
        }
    }

    private fun onRowLongClick(row: PlaybackRow) {
        val target = when (row) {
            is PlaybackRow.Chapter -> row.boundaryMs?.let { Marker(it, MarkerType.SEGMENT) }
            is PlaybackRow.Mark -> row.marker
        } ?: return

        val message = if (target.type == MarkerType.SEGMENT) {
            R.string.playback_delete_segment_message
        } else {
            R.string.playback_delete_marker_message
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.playback_delete_marker_title)
            .setMessage(message)
            .setPositiveButton(R.string.delete) { _, _ ->
                markers.remove(target)
                persistMarkers()
                refreshRows()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun displayNameOf(source: Uri): String? = runCatching {
        contentResolver.query(
            source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    companion object {
        const val EXTRA_URI = "extra_uri"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_AUTOPLAY = "autoplay"

        private const val SKIP_MS = 10_000L
        private const val TICK_MS = 200L
        private const val WAVEFORM_BINS = 240
        private val SPEEDS = floatArrayOf(0.75f, 1f, 1.5f, 2f)
    }
}
