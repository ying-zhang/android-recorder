/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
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
import kotlinx.coroutines.Job
import org.lineageos.recorder.models.Marker
import org.lineageos.recorder.models.MarkerType
import org.lineageos.recorder.playback.PlaybackAdapter
import org.lineageos.recorder.playback.PlaybackRow
import org.lineageos.recorder.playback.PlaybackRows
import org.lineageos.recorder.ui.PlaybackWaveformView
import org.lineageos.recorder.utils.PreferencesManager
import org.lineageos.recorder.utils.WaveformLoader
import org.lineageos.recorder.utils.AudioInfo

/**
 * Player with waveform, markers and chapters (split by segment markers).
 */
class PlaybackActivity : AppCompatActivity(R.layout.activity_playback) {
    // Views
    private val toolbar by lazy { findViewById<Toolbar>(R.id.toolbar) }
    private val timeTextView by lazy { findViewById<TextView>(R.id.timeTextView) }
    private val audioInfoTextView by lazy { findViewById<TextView>(R.id.audioInfoTextView) }
    private val waveformView by lazy { findViewById<PlaybackWaveformView>(R.id.waveformView) }
    private val addImportantButton by lazy { findViewById<MaterialButton>(R.id.addImportantButton) }
    private val addSegmentButton by lazy { findViewById<MaterialButton>(R.id.addSegmentButton) }
    private val rewindButton by lazy { findViewById<MaterialButton>(R.id.rewindButton) }
    private val forwardButton by lazy { findViewById<MaterialButton>(R.id.forwardButton) }
    private val playPauseImageView by lazy { findViewById<ImageView>(R.id.playPauseImageView) }
    private val emptyTextView by lazy { findViewById<TextView>(R.id.emptyTextView) }
    private val rowsRecyclerView by lazy { findViewById<RecyclerView>(R.id.rowsRecyclerView) }
    private val modeButton by lazy { findViewById<TextView>(R.id.modeButton) }
    private val timerButton by lazy { findViewById<TextView>(R.id.timerButton) }
    private val dialogs by lazy { AudioDialogs(this, AudioLibrary(this)) }
    private var activeQueue: PlayQueue? = null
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

    private var uri: Uri? = null
    private var recordingTitle = ""
    private val prepared: Boolean get() = PlaybackSession.prepared
    private val durationMs: Long get() = PlaybackSession.durationMs
    private val markers = mutableListOf<Marker>()
    private var waveformLoadedFor: Uri? = null
    private var waveformJob: Job? = null
    private val sessionListener = { onSessionChanged() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val parsed = if (savedInstanceState != null && PlaybackSession.isOpen) PlaybackSession.uri
            else sourceFrom(intent)
        if (parsed == null) {
            finish()
            return
        }
        uri = parsed

        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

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
        modeButton.setOnClickListener { dialogs.chooseMode(PlaybackSession::setMode) }
        timerButton.setOnClickListener {
            val times = listOf(0, 1, 5, 10, 15, 30, 45, 60, 90, 120)
            val labels = times.map {
                if (it == 0) getString(R.string.audio_off) else getString(R.string.audio_minutes, it)
            }
            MaterialAlertDialogBuilder(this).setTitle(R.string.audio_timer)
                .setItems(labels.toTypedArray()) { _, index -> PlaybackSession.sleepAfter(times[index]) }.show()
        }
        findViewById<View>(R.id.trackPrevious).setOnClickListener { PlaybackSession.skip(true) }
        findViewById<View>(R.id.trackNext).setOnClickListener { PlaybackSession.skip() }
        findViewById<View>(R.id.queueButton).setOnClickListener { dialogs.queue() }
        findViewById<View>(R.id.trackMore).setOnClickListener {
            PlaybackSession.queue?.current?.let(dialogs::trackOptions)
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

        showRecording(parsed)
    }

    private fun sourceFrom(intent: Intent): Uri? =
        (if (intent.action == Intent.ACTION_VIEW) intent.dataString
            else intent.getStringExtra(EXTRA_URI) ?: intent.dataString)?.let(Uri::parse)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val source = sourceFrom(intent) ?: return
        setIntent(intent)
        showRecording(source)
    }

    private fun showRecording(source: Uri) {
        recordingTitle = if (source == PlaybackSession.uri) PlaybackSession.title
            else intent.getStringExtra(EXTRA_TITLE) ?: displayNameOf(source)
                ?: getString(R.string.sound_record_default_name)
        activeQueue = null
        if (!loadPlayer(source)) return
        activeQueue = PlaybackSession.queue
        bindTrack(source)
        onSessionChanged()
    }

    private fun bindTrack(source: Uri) {
        waveformJob?.cancel()
        audioInfoTextView.isVisible = false
        waveformLoadedFor = null
        waveformView.peaks = null
        waveformView.progress = 0f
        uri = source
        recordingTitle = PlaybackSession.title
        title = recordingTitle
        intent.putExtra(EXTRA_URI, source.toString()).putExtra(EXTRA_TITLE, recordingTitle)
        markers.clear()
        markers.addAll(preferences.getMarkers(source.toString()))
        updateControls()
        refreshRows()
    }

    override fun onStart() {
        super.onStart()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        if (isFinishing) return
        if (PlaybackSession.queue == null) {
            finish()
            return
        }
        if (activeQueue !== PlaybackSession.queue) uri?.let(::showRecording)
        PlaybackSession.addListener(sessionListener)
        onSessionChanged()
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        PlaybackSession.removeListener(sessionListener)
        super.onStop()
    }

    override fun onSupportNavigateUp(): Boolean {
        closePlayback()
        return true
    }

    private fun closePlayback() {
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        PlaybackSession.removeListener(sessionListener)
        super.onDestroy()
    }

    private fun loadPlayer(source: Uri): Boolean {
        if (!PlaybackSession.open(this, source, recordingTitle, intent.action != Intent.ACTION_VIEW)) {
            Toast.makeText(this, R.string.audio_unavailable, Toast.LENGTH_SHORT).show()
            finish()
            return false
        }
        return true
    }

    private fun onSessionChanged() {
        if (activeQueue == null) return
        if (PlaybackSession.queue == null) {
            finish()
            return
        }
        if (PlaybackSession.queue !== activeQueue || isFinishing) return
        if (PlaybackSession.loadFailed) {
            Toast.makeText(this, R.string.audio_unavailable, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val current = PlaybackSession.uri ?: return
        if (current != uri || (waveformLoadedFor != null && !prepared)) bindTrack(current)
        if (!PlaybackSession.prepared) return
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

    private fun displayAudioInfo(info: AudioInfo) {
        val summary = info.summary(this)
        audioInfoTextView.text = summary
        audioInfoTextView.isVisible = summary.isNotEmpty()
    }

    private fun loadWaveform() {
        val source = uri ?: return
        PlaybackSession.audioInfo?.let(::displayAudioInfo)
        PlaybackSession.waveform?.let {
            waveformView.peaks = it
            refreshTicks()
            return
        }
        waveformJob = lifecycleScope.launch {
            val peaks = WaveformLoader.load(
                this@PlaybackActivity,
                source,
                durationMs,
                WAVEFORM_BINS,
            ) { info ->
                if (PlaybackSession.uri == source && uri == source) {
                    PlaybackSession.audioInfo = info
                    displayAudioInfo(info)
                }
            }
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
        val queue = PlaybackSession.queue
        modeButton.setText(queue?.mode?.label ?: R.string.mode_once)
        val multiple = (queue?.tracks?.size ?: 0) > 1
        findViewById<View>(R.id.trackPrevious).isVisible = multiple
        findViewById<View>(R.id.trackNext).isVisible = multiple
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
        if (!PlaybackSession.isPlaying()) {
            Toast.makeText(this, R.string.playback_start_failed, Toast.LENGTH_SHORT).show()
            return
        }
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
        val remaining = PlaybackSession.sleepMinutes
        val timer = if (remaining == 0L) getString(R.string.audio_sleep) else getString(R.string.audio_minutes, remaining)
        if (timerButton.text != timer) timerButton.text = timer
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
        private val SPEEDS = floatArrayOf(0.5f, 0.75f, 1f, 1.5f, 2f)
    }
}
