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
import android.media.PlaybackParams
import android.net.Uri
import java.io.IOException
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

    /** The user's loop choice for the open recording. Cleared when another recording opens or on stop. */
    private var loopRequested = false
    private var requestedSpeed = 1f
    private var waveformPeaks: FloatArray? = null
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

    fun isPlaying(): Boolean = prepared && mediaPlayer?.isPlaying == true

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

    val looping: Boolean
        get() = loopRequested

    /** Playback speed chosen for the open recording. Kept across configuration changes. */
    val speed: Float
        get() = requestedSpeed

    /** Cached waveform peaks for the open recording, so rotation does not decode again. */
    val waveform: FloatArray?
        get() = waveformPeaks

    fun setWaveform(peaks: FloatArray) {
        waveformPeaks = peaks
    }

    /**
     * Turns repeat-this-recording on or off. Allowed before the player is prepared: the choice is
     * kept and applied when it is. It never starts or stops playback.
     */
    fun setLooping(enabled: Boolean) {
        loopRequested = enabled
        control?.setLooping(enabled)
        notifyListeners()
    }

    fun setSpeed(speed: Float) {
        requestedSpeed = speed
        if (prepared) control?.setSpeed(speed)
        notifyListeners()
    }

    /**
     * Opens [source] for playback. Returns false if it cannot be opened. Reopening the recording
     * that is already open keeps its state, so a rotation does not restart playback.
     */
    fun open(context: Context, source: Uri, title: String): Boolean {
        if (source == uri && mediaPlayer != null && !loadFailed) {
            return true
        }
        if (source != uri) {
            loopRequested = false
            requestedSpeed = 1f
            waveformPeaks = null
        }
        pausedByFocusLoss = false
        releasePlayer()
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
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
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
                    if (requestedSpeed != 1f) {
                        control?.setSpeed(requestedSpeed)
                    }
                    notifyListeners()
                }
            }
            player.setOnCompletionListener { mp ->
                if (mediaPlayer === mp) {
                    pause()
                    mp.seekTo(0)
                    notifyListeners()
                }
            }
            player.setOnSeekCompleteListener { mp ->
                if (mediaPlayer === mp) {
                    control?.onSeekComplete()
                }
            }
            player.setOnErrorListener { mp, _, _ ->
                if (mediaPlayer === mp) {
                    loadFailed = true
                    notifyListeners()
                }
                true
            }
            player.prepareAsync()
        } catch (e: IOException) {
            player.release()
            return false
        } catch (e: IllegalArgumentException) {
            player.release()
            return false
        } catch (e: SecurityException) {
            player.release()
            return false
        }
        mediaPlayer = player
        control = PlaybackControl(
            port = MediaPlayerPort(player),
            durationMs = { durationMs },
            onChanged = { notifyListeners() },
            initialLooping = loopRequested,
        )
        uri = source
        this.title = title
        prepared = false
        durationMs = 0L
        loadFailed = false
        notifyListeners()
        return true
    }

    fun play() {
        if (org.lineageos.recorder.service.SoundRecorderService.isRecording) return
        val control = control ?: return
        if (!prepared || isPlaying()) {
            return
        }
        pausedByFocusLoss = false
        val manager = audioManager ?: return
        @Suppress("DEPRECATION")
        if (manager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        control.play()
    }

    fun pause() {
        pauseInternal(abandonFocus = true)
    }

    private fun pauseInternal(abandonFocus: Boolean) {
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
        if (isPlaying()) pause() else play()
    }

    /** Stops playback, releases the player and closes the recording. */
    fun stop() {
        releasePlayer()
        loopRequested = false
        requestedSpeed = 1f
        waveformPeaks = null
        pausedByFocusLoss = false
        notifyListeners()
    }

    private fun releasePlayer() {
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
