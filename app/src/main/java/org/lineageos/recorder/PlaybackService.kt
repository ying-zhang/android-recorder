/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.media.AudioManager
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.app.ServiceCompat

/**
 * Keeps a recording playing while the app is in the background. It is a foreground service with
 * a media notification (play or pause, stop). The player itself lives in [PlaybackSession].
 * The service stops when the session is closed.
 */
class PlaybackService : Service() {
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { PlaybackSession.pause() }
    }
    private lateinit var mediaSession: android.media.session.MediaSession
    private val sessionListener: () -> Unit = { onSessionChanged() }

    override fun onCreate() {
        super.onCreate()
        androidx.core.content.ContextCompat.registerReceiver(
            this, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.playback_notification_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        mediaSession = android.media.session.MediaSession(this, "RecorderPlayback").apply {
            setCallback(object : android.media.session.MediaSession.Callback() {
                override fun onPlay() { PlaybackSession.play() }
                override fun onPause() { PlaybackSession.pause() }
                override fun onStop() { PlaybackSession.stop() }
                override fun onSeekTo(pos: Long) { PlaybackSession.seekTo(pos, false) }
            })
            isActive = true
        }
        PlaybackSession.addListener(sessionListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must call startForeground promptly after a foreground start request
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        when (intent?.action) {
            ACTION_TOGGLE -> PlaybackSession.toggle()
            ACTION_STOP -> PlaybackSession.stop()
        }
        if (!PlaybackSession.isOpen) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        unregisterReceiver(noisyReceiver)
        PlaybackSession.removeListener(sessionListener)
        mediaSession.release()
        PlaybackSession.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun onSessionChanged() {
        if (!PlaybackSession.isOpen) {
            stopSelf()
            return
        }
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val isPlaying = PlaybackSession.isPlaying()
        val name = PlaybackSession.title.substringBeforeLast('.')
        val openIntent = Intent(this, PlaybackActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(PlaybackActivity.EXTRA_URI, PlaybackSession.uri?.toString())
            .putExtra(PlaybackActivity.EXTRA_TITLE, PlaybackSession.title)
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val actions = android.media.session.PlaybackState.ACTION_PLAY or android.media.session.PlaybackState.ACTION_PAUSE or
            android.media.session.PlaybackState.ACTION_STOP or android.media.session.PlaybackState.ACTION_SEEK_TO
        mediaSession.setPlaybackState(android.media.session.PlaybackState.Builder()
            .setActions(actions).setState(if (isPlaying) android.media.session.PlaybackState.STATE_PLAYING else android.media.session.PlaybackState.STATE_PAUSED,
                PlaybackSession.positionMs(), PlaybackSession.speed).build())
        mediaSession.setMetadata(android.media.MediaMetadata.Builder()
            .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, name)
            .putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, PlaybackSession.durationMs).build())
        return Notification.Builder(this, CHANNEL_ID)
            .setStyle(Notification.MediaStyle().setMediaSession(mediaSession.sessionToken).setShowActionsInCompactView(0, 1))
            .setSmallIcon(R.drawable.ic_play_circle)
            .setContentTitle(name.ifEmpty { getString(R.string.sound_record_default_name) })
            .setContentIntent(contentIntent)
            .setOngoing(isPlaying)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .addAction(
                if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow,
                getString(if (isPlaying) R.string.pause else R.string.play),
                actionIntent(ACTION_TOGGLE, 1),
            )
            .addAction(R.drawable.ic_stop, getString(R.string.stop), actionIntent(ACTION_STOP, 2))
            .build()
    }

    private fun actionIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, PlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    companion object {
        private const val CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 0x504C

        const val ACTION_TOGGLE = "org.lineageos.recorder.playback.TOGGLE"
        const val ACTION_STOP = "org.lineageos.recorder.playback.STOP"

        /** Starts the service in the foreground. Call only while the app is visible. */
        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, PlaybackService::class.java),
            )
        }
    }
}
