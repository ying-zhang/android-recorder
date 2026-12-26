/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import org.lineageos.recorder.service.SoundRecorderService
import android.media.PlaybackParams
import android.net.Uri
import android.util.Log
import org.lineageos.recorder.utils.AudioInfo
import java.util.concurrent.CopyOnWriteArraySet

/**
 * The recording being played, kept for the whole process so playback continues when the
 * playback screen is left. [PlaybackActivity] and [PlaybackService] both use it. Everything here
 * runs on the main thread, where [MediaPlayer] callbacks are delivered.
 */
object PlaybackSession {
    private var mediaPlayer: MediaPlayer? = null
    private var control: PlaybackControl? = null
    private var appContext: Context? = null
    private var audioManager: AudioManager? = null
    private var pausedByFocusLoss = false
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                pausedByFocusLoss = false
                pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                val wasPlaying = isPlaying()
                pauseInternal(abandonFocus = false)
                pausedByFocusLoss = wasPlaying
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (pausedByFocusLoss) {
                    pausedByFocusLoss = false
                    play()
                }
            }
        }
    }

    var queue: PlayQueue? = null
        private set
    private var autoplay = false
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var sleepAt = 0L
    val sleepMinutes: Long
        get() = ((sleepAt - SystemClock.elapsedRealtime() + 59999) / 60000).coerceAtLeast(0)
    private val timer = Runnable {
        sleepAt = 0
        pause()
    }

    fun sleepAfter(minutes: Int) {
        handler.removeCallbacks(timer)
        sleepAt = 0
        if (minutes > 0) {
            sleepAt = SystemClock.elapsedRealtime() + minutes * 60000L
            handler.postDelayed(timer, minutes * 60000L)
        }
        notifyListeners()
    }

    private val checkpoint = object : Runnable {
        override fun run() {
            savePosition()
            if (isPlaying()) handler.postDelayed(this, 15000)
        }
    }

    private fun positions() = appContext?.getSharedPreferences("play_positions", Context.MODE_PRIVATE)

    fun rememberExternal() = positions()?.getBoolean("external", false) == true

    fun rememberExternal(enabled: Boolean) {
        positions()?.edit()?.putBoolean("external", enabled)?.apply()
    }

    private fun remember() = queue?.current?.recording == true || rememberExternal()

    private fun savePosition() {
        if (!prepared || !remember()) return
        val key = uri?.toString() ?: return
        val position = positionMs()
        val editor = positions()?.edit() ?: return
        if (position in 1000 until durationMs - 1000) editor.putLong(key, position)
        else editor.remove(key)
        editor.apply()
    }

    fun setMode(mode: PlayMode) {
        queue?.mode = mode
        control?.setLooping(mode == PlayMode.ONE)
        notifyListeners()
    }

    fun startQueue(context: Context, tracks: List<Track>, first: Track, mode: PlayMode, play: Boolean) {
        val next = PlayQueue(tracks, first, mode)
        savePosition()
        releasePlayer()
        requestedSpeed = 1f
        queue = next
        load(context, first, play)
    }

    fun removeFromQueue(track: Track) {
        queue?.remove(track)
        notifyListeners()
    }

    fun skip(back: Boolean = false) {
        val context = appContext ?: return
        val q = queue ?: return
        savePosition()
        val next = q.step(back) ?: return
        releasePlayer()
        load(context, next, true, resume = false)
    }

    fun jump(track: Track) {
        val context = appContext ?: return
        val q = queue ?: return
        if (track !in q.tracks) return
        savePosition()
        q.select(track)
        releasePlayer()
        load(context, track, true)
    }

    private fun complete(context: Context) {
        positions()?.edit()?.remove(uri.toString())?.apply()
        val next = if (SoundRecorderService.isRecording) null else queue?.step(automatic = true)
        if (next == null) {
            seekTo(0, false)
            pause()
        } else {
            releasePlayer()
            load(context, next, true, resume = false)
        }
    }

    private var requestedSpeed = 1f
    private var waveformPeaks: FloatArray? = null
    var audioInfo: AudioInfo? = null
        internal set
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    /** The open recording, or null when nothing is loaded. */
    var uri: Uri? = null
        private set

    /** Shown in the notification. */
    var title: String = ""
        private set

    var prepared: Boolean = false
        private set

    var durationMs: Long = 0L
        private set

    /** True when the open recording could not be prepared or played. */
    var loadFailed: Boolean = false
        private set

    val player: MediaPlayer?
        get() = mediaPlayer

    val isOpen: Boolean
        get() = mediaPlayer != null

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun isPlaying(): Boolean = prepared && runCatching { mediaPlayer?.isPlaying == true }.getOrDefault(false)

    /** Position to show: the newest seek target while a seek is in flight, else the real position. */
    fun positionMs(): Long = control?.displayPositionMs() ?: 0L

    /**
     * Seeks the open recording. Returns false when it is not prepared yet, so the caller can keep
     * the request and apply it later. The last request wins; [play] starts playback when the seek
     * completes.
     */
    fun seekTo(positionMs: Long, play: Boolean): Boolean {
        val control = control ?: return false
        if (!prepared) return false
        control.seekTo(positionMs, play)
        return true
    }

    /** Playback speed chosen for the open recording. Kept across configuration changes. */
    val speed: Float
        get() = requestedSpeed

    /** Cached waveform peaks for the open recording, so rotation does not decode again. */
    val waveform: FloatArray?
        get() = waveformPeaks

    fun setWaveform(peaks: FloatArray) {
        waveformPeaks = peaks
    }

    fun setSpeed(speed: Float) {
        requestedSpeed = speed
        if (prepared && !SoundRecorderService.isRecording) control?.setSpeed(speed)
        notifyListeners()
    }

    /**
     * Opens [source] for playback. Returns false if it cannot be opened. Reopening the recording
     * that is already open keeps its state, so a rotation does not restart playback.
     */
    fun open(context: Context, source: Uri, title: String, recording: Boolean = true): Boolean {
        if (source == uri && mediaPlayer != null && !loadFailed) {
            return true
        }
        val track = Track(source.toString(), title, recording)
        startQueue(context, listOf(track), track, PlayMode.ONCE, false)
        return isOpen
    }

    private fun load(context: Context, track: Track, play: Boolean, resume: Boolean = true) {
        val source = Uri.parse(track.uri)
        waveformPeaks = null
        audioInfo = null
        pausedByFocusLoss = false
        autoplay = play && !SoundRecorderService.isRecording
        val app = context.applicationContext
        appContext = app
        audioManager = app.getSystemService(AudioManager::class.java)
        val player = MediaPlayer()
        try {
            player.setWakeMode(app, PowerManager.PARTIAL_WAKE_LOCK)
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(if (org.lineageos.recorder.utils.PreferencesManager(app).useEarpiece)
                        AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                    .setContentType(if (track.recording) AudioAttributes.CONTENT_TYPE_SPEECH else AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            player.setDataSource(app, source)
            player.setOnPreparedListener { mp ->
                if (mediaPlayer === mp) {
                    prepared = true
                    durationMs = mp.duration.toLong().coerceAtLeast(0L)
                    if (org.lineageos.recorder.utils.PreferencesManager(app).useEarpiece) {
                        audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.firstOrNull {
                            it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                        }?.let { mp.setPreferredDevice(it) }
                    }
                    control?.onPrepared()
                    if (resume && remember()) {
                        val saved = positions()?.getLong(track.uri, 0) ?: 0
                        if (saved in 1000 until durationMs - 1000) seekTo(saved, false)
                    }
                    if (requestedSpeed != 1f && !SoundRecorderService.isRecording) {
                        control?.setSpeed(requestedSpeed)
                    }
                    if (autoplay) {
                        autoplay = false
                        play()
                        if (!isPlaying()) Toast.makeText(app, R.string.playback_start_failed, Toast.LENGTH_SHORT).show()
                    }
                    notifyListeners()
                }
            }
            player.setOnCompletionListener { mp ->
                if (mediaPlayer === mp) {
                    complete(app)
                }
            }
            player.setOnSeekCompleteListener { mp ->
                if (mediaPlayer === mp) {
                    control?.onSeekComplete()
                }
            }
            player.setOnErrorListener { mp, what, extra ->
                if (mediaPlayer === mp) {
                    Log.e("PlaybackSession", "Player error for $source: what=$what extra=$extra")
                    releasePlayer()
                    loadFailed = true
                    notifyListeners()
                }
                true
            }
            mediaPlayer = player
            control = PlaybackControl(
                port = MediaPlayerPort(player),
                durationMs = { durationMs },
                onChanged = { notifyListeners() },
                initialLooping = queue?.mode == PlayMode.ONE,
            )
            uri = source
            title = track.title
            prepared = false
            durationMs = 0L
            loadFailed = false
            player.prepareAsync()
        } catch (e: Exception) {
            Log.e("PlaybackSession", "Cannot open $source", e)
            if (mediaPlayer === player) releasePlayer() else player.release()
            loadFailed = true
        }
        notifyListeners()
    }

    fun play() {
        if (SoundRecorderService.isRecording) return
        val control = control ?: return
        if (!prepared || isPlaying()) {
            return
        }
        pausedByFocusLoss = false
        val manager = audioManager ?: return
        @Suppress("DEPRECATION")
        if (manager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Log.w("PlaybackSession", "Playback audio focus was denied")
            notifyListeners()
            return
        }
        control.play()
        handler.removeCallbacks(checkpoint)
        if (isPlaying()) handler.postDelayed(checkpoint, 15000)
    }

    fun pause() {
        pauseInternal(abandonFocus = true)
    }

    private fun pauseInternal(abandonFocus: Boolean) {
        autoplay = false
        handler.removeCallbacks(checkpoint)
        savePosition()
        pausedByFocusLoss = false
        val control = control ?: return
        if (prepared) {
            control.pause()
        } else {
            notifyListeners()
        }
        if (abandonFocus) {
            @Suppress("DEPRECATION")
            audioManager?.abandonAudioFocus(focusListener)
        }
    }

    fun toggle() {
        if (isPlaying() || autoplay) pause() else play()
    }

    /** Stops playback, releases the player and closes the recording. */
    fun stop() {
        savePosition()
        releasePlayer()
        handler.removeCallbacks(timer)
        sleepAt = 0
        queue = null
        autoplay = false
        loadFailed = false
        audioInfo = null
        requestedSpeed = 1f
        waveformPeaks = null
        pausedByFocusLoss = false
        notifyListeners()
    }

    private fun releasePlayer() {
        handler.removeCallbacks(checkpoint)
        val player = mediaPlayer ?: return
        @Suppress("DEPRECATION")
        audioManager?.abandonAudioFocus(focusListener)
        mediaPlayer = null
        control = null
        uri = null
        appContext = null
        audioManager = null
        prepared = false
        durationMs = 0L
        loadFailed = false
        runCatching { player.stop() }
        player.release()
    }

    private fun notifyListeners() {
        listeners.forEach { it() }
    }

    /** MediaPlayer behind [PlayerPort]. Calls that the player rejects in its current state are ignored. */
    private class MediaPlayerPort(private val player: MediaPlayer) : PlayerPort {
        override val isPlaying: Boolean
            get() = runCatching { player.isPlaying }.getOrDefault(false)

        override val positionMs: Long
            get() = runCatching { player.currentPosition.toLong() }.getOrDefault(0L)

        override fun seekTo(positionMs: Long) {
            // Closest frame, not the previous sync point: the highlight follows the real position
            runCatching { player.seekTo(positionMs, MediaPlayer.SEEK_CLOSEST) }
        }

        override fun start() {
            runCatching { player.start() }
        }

        override fun pause() {
            runCatching { player.pause() }
        }

        override fun setSpeed(speed: Float) {
            // Keep the paused or playing state as it was. See PlaybackControl.setSpeed.
            runCatching { player.playbackParams = PlaybackParams().setSpeed(speed) }
        }

        override var looping: Boolean
            get() = runCatching { player.isLooping }.getOrDefault(false)
            set(value) {
                runCatching { player.isLooping = value }
            }
    }
}
