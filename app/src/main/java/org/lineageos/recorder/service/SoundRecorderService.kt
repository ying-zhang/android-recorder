/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder.service

import android.Manifest.permission
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.IBinder.DeathRecipient
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.RemoteException
import android.os.SystemClock
import android.text.format.DateUtils
import android.util.Log
import androidx.annotation.GuardedBy
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.lineageos.recorder.ListActivity
import org.lineageos.recorder.PlaybackActivity
import org.lineageos.recorder.R
import org.lineageos.recorder.RecorderActivity
import org.lineageos.recorder.models.Marker
import org.lineageos.recorder.models.MarkerType
import org.lineageos.recorder.models.UiStatus
import org.lineageos.recorder.repository.RecordingsRepository
import org.lineageos.recorder.utils.PreferencesManager
import org.lineageos.recorder.utils.RecordIntentHelper
import java.io.File
import java.lang.ref.WeakReference

class SoundRecorderService : LifecycleService() {
    // System services
    private val notificationManager by lazy {
        getSystemService(NotificationManager::class.java)
    }

    private val preferencesManager by lazy {
        PreferencesManager(this)
    }

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val powerManager by lazy { getSystemService(PowerManager::class.java) }

    private val lock = Any()

    @GuardedBy("lock")
    private val clients = HashMap<IBinder, RecorderClient>()

    private val handler: Handler = object : Handler(Looper.myLooper()!!) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_REGISTER_CLIENT -> registerClient(
                    RecorderClient.of(
                        msg.replyTo,
                        msg.replyTo.binder
                    )
                )

                MSG_UNREGISTER_CLIENT -> synchronized(lock) {
                    unregisterClientLocked(msg.replyTo.binder)
                }

                else -> super.handleMessage(msg)
            }
        }
    }
    private val messenger = Messenger(handler)
    private var sessionId = ""
    private var recorder: SoundRecording? = null
    private var recordFile: File? = null
    private var isPaused = false
    private var elapsedTime = 0L
    private var recordingStartedAt = 0L
    private var pausedAtMs = 0L
    private var saving = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var phoneReceiverRegistered = false

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (recorder != null && !isPaused && !saving) {
                    pauseRecording()
                }
            }
        }
    }

    private val phoneReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val state = intent.getStringExtra(android.telephony.TelephonyManager.EXTRA_STATE)
            if ((state == android.telephony.TelephonyManager.EXTRA_STATE_RINGING ||
                    state == android.telephony.TelephonyManager.EXTRA_STATE_OFFHOOK) &&
                recorder != null && !isPaused && !saving
            ) {
                // Pause for both ringing and an active call. The paused notification offers
                // Resume, which the user can tap after the call; we never auto-resume.
                pauseRecording()
            }
        }
    }

    private fun elapsedMs() = if (isPaused) pausedAtMs else SystemClock.elapsedRealtime() - recordingStartedAt

    private val markers = mutableListOf<Marker>()

    private val shutdownReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            stopRecording()
        }
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)

        return messenger.binder
    }

    override fun onCreate() {
        super.onCreate()

        ContextCompat.registerReceiver(
            this,
            shutdownReceiver,
            IntentFilter(Intent.ACTION_SHUTDOWN),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        if (notificationManager.getNotificationChannel(NOTIFICATION_CHANNEL) == null) {
            createNotificationChannel()
        }
    }

    override fun onDestroy() {
        isRecording = false
        unregisterReceiver(shutdownReceiver)
        unregisterPhoneReceiver()
        stopTimers()
        abandonRecordingFocus()
        releaseWakeLock()

        val pendingFile = recordFile
        if (recorder != null) runCatching { recorder?.stopRecording() }
        recorder = null
        recordFile = null
        if (!saving && pendingFile != null) {
            runCatching { pendingFile.delete() }
        }

        unregisterClients()

        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        // START_NOT_STICKY: if the process is killed there is no recoverable session, and
        // restarting with a null intent would leave an empty foreground service behind.
        when (intent?.action) {
            ACTION_START -> intent.getStringExtra(EXTRA_FILE_NAME)?.let { fileName ->
                if (recorder == null && !saving) {
                    sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: java.util.UUID.randomUUID().toString()
                }
                startRecording(fileName)
            } ?: run {
                notifyStatus(UiStatus.READY)
                stopSelf()
            }

            ACTION_STOP -> stopRecording()
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_MARK_IMPORTANT -> addMarker(MarkerType.IMPORTANT)
            ACTION_MARK_SEGMENT -> addMarker(MarkerType.SEGMENT)
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun registerPhoneReceiverIfPermitted() {
        if (phoneReceiverRegistered || !preferencesManager.pauseOnCall) return
        if (checkSelfPermission(permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                phoneReceiver,
                IntentFilter(android.telephony.TelephonyManager.ACTION_PHONE_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED
            )
            phoneReceiverRegistered = true
        }.onFailure {
            Log.w(TAG, "Unable to register phone state receiver", it)
        }
    }

    private fun unregisterPhoneReceiver() {
        if (!phoneReceiverRegistered) return
        runCatching { unregisterReceiver(phoneReceiver) }
        phoneReceiverRegistered = false
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Recorder:Recording"
        ).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            if (lock.isHeld) runCatching { lock.release() }
        }
        wakeLock = null
    }

    private fun requestRecordingFocus() {
        if (hasAudioFocus) return
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = audioFocusRequest ?: AudioFocusRequest.Builder(
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
        )
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(audioFocusListener, handler)
            .build()
            .also { audioFocusRequest = it }
        hasAudioFocus = audioManager.requestAudioFocus(request) ==
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonRecordingFocus() {
        if (!hasAudioFocus) return
        audioFocusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        hasAudioFocus = false
    }

    private fun startRecording(fileName: String): Boolean {
        if (recorder != null || saving) return false
        org.lineageos.recorder.PlaybackSession.pause()
        if (checkSelfPermission(permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "Missing permission to record audio")
            notifyStartFailed()
            stopSelf()
            return false
        }
        registerPhoneReceiverIfPermitted()

        val newRecorder = GoodQualityRecorder(this)
        val file = createNewAudioFile(fileName, newRecorder.fileExtension) ?: run {
            Log.e(TAG, "Failed to prepare output file")
            notifyStartFailed()
            stopSelf()
            return false
        }
        recordFile = file
        isPaused = false
        elapsedTime = 0
        recordingStartedAt = SystemClock.elapsedRealtime()
        markers.clear()
        pausedAtMs = 0L

        try {
            newRecorder.startRecording(file)
        } catch (e: Exception) {
            Log.e(TAG, "Error while starting the recorder", e)
            recordFile = null
            runCatching { file.delete() }
            notifyStartFailed(if (preferencesManager.audioChannels == 2)
                R.string.stereo_unavailable else R.string.recording_start_failed)
            stopSelf()
            return false
        }

        recorder = newRecorder
        runCatching { org.lineageos.recorder.repository.RecordingResults.begin(this, sessionId) }
            .onFailure { Log.e(TAG, "Could not persist session", it) }
        acquireWakeLock()
        requestRecordingFocus()
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                createRecordingNotification(0),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Unable to start recording foreground service", e)
            abortStart()
            return false
        }

        isRecording = true
        notifyStatus(UiStatus.RECORDING)
        notifyElapsedTime(0)
        startTimers()
        return true
    }

    private fun abortStart() {
        runCatching { recorder?.stopRecording() }
        recorder = null
        recordFile?.let { runCatching { it.delete() } }
        recordFile = null
        abandonRecordingFocus()
        releaseWakeLock()
        stopTimers()
        isRecording = false
        notifyStartFailed()
        notifyStatus(UiStatus.READY)
        stopSelf()
    }

    private fun stopRecording(): Boolean {
        if (saving) return false
        val activeRecorder = recorder ?: run {
            Log.e(TAG, "Trying to stop null recorder")
            return false
        }

        elapsedTime = elapsedMs() / 1000L
        saving = true
        stopTimers()
        abandonRecordingFocus()
        releaseWakeLock()
        notifyStatus(UiStatus.SAVING)

        val success = runCatching { activeRecorder.stopRecording() }.getOrDefault(false)
        val savedMarkers = markers.toList()
        val file = recordFile
        if (!success || file == null) {
            Log.e(TAG, "Failed to finalize recording file")
            handleSaveFailure()
            return false
        }

        lifecycleScope.launch {
            val uri = RecordingsRepository.addRecordingToContentProvider(
                this@SoundRecorderService,
                file,
                activeRecorder.mimeType,
                savedMarkers,
                sessionId
            )
            if (uri != null) {
                preferencesManager.saveMarkers(uri, savedMarkers)
                onRecordCompleted(uri)
            } else {
                Log.e(TAG, "Failed to save recording")
                handleSaveFailure()
            }
        }
        return true
    }

    private fun handleSaveFailure() {
        recordFile = null
        // Keep finalized files and their recovery journals after a provider/storage failure.
        onRecordFailed()
    }

    private fun pauseRecording(): Boolean {
        if (saving) return false
        if (isPaused) {
            Log.w(TAG, "Pausing already paused recording")
            return false
        }

        return recorder?.let {
            if (it.pauseRecording()) {
                pausedAtMs = elapsedMs()
                elapsedTime = pausedAtMs / 1000L
                isPaused = true
                stopTimers()
                abandonRecordingFocus()
                releaseWakeLock()
                notifyCurrentSoundAmplitude(0)
                notifyStatus(UiStatus.PAUSED)
                notificationManager.notify(
                    NOTIFICATION_ID,
                    createRecordingNotification(elapsedTime)
                )

                true
            } else {
                Log.e(TAG, "Failed to pause the recorder")
                false
            }
        } ?: run {
            Log.e(TAG, "Pausing null recorder")
            false
        }
    }

    private fun resumeRecording(): Boolean {
        if (saving) return false
        if (!isPaused) {
            Log.w(TAG, "Resuming non-paused recording")
            return false
        }

        return recorder?.let {
            if (it.resumeRecording()) {
                isPaused = false
                recordingStartedAt = SystemClock.elapsedRealtime() - pausedAtMs
                acquireWakeLock()
                requestRecordingFocus()
                startTimers()
                notifyStatus(UiStatus.RECORDING)
                notificationManager.notify(
                    NOTIFICATION_ID,
                    createRecordingNotification(elapsedTime)
                )

                true
            } else {
                Log.e(TAG, "Failed to resume the recorder")
                false
            }
        } ?: run {
            Log.e(TAG, "Resuming null recorder")
            false
        }
    }

    private fun onRecordCompleted(uri: String) {
        runCatching { org.lineageos.recorder.repository.RecordingResults.complete(this, sessionId, uri) }
            .onFailure { Log.e(TAG, "Could not persist completion", it) }
        isRecording = false
        recordFile = null
        markers.clear()
        preferencesManager.lastItemUri = Uri.parse(uri)
        preferencesManager.pendingRenameUri = if (preferencesManager.renameAfterRecording) uri else null
        abandonRecordingFocus()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)

        createShareNotification(uri)?.let { shareNotification ->
            notificationManager.notify(NOTIFICATION_ID, shareNotification)
        }

        recorder = null
        saving = false
        notifyClients(MSG_RECORDING_SAVED, uri)
        notifyStatus(UiStatus.READY)
        stopSelf()
    }

    private fun onRecordFailed() {
        if (sessionId.isNotEmpty()) runCatching {
            org.lineageos.recorder.repository.RecordingResults.complete(this, sessionId, null)
        }.onFailure { Log.e(TAG, "Could not persist failure", it) }
        isRecording = false
        recorder = null
        saving = false
        markers.clear()
        recordFile = null
        abandonRecordingFocus()
        releaseWakeLock()
        notificationManager.cancel(NOTIFICATION_ID)
        stopForeground(STOP_FOREGROUND_REMOVE)
        notifyClients(MSG_RECORDING_FAILED, "")
        notifyStatus(UiStatus.READY)
        stopSelf()
    }

    private fun createNewAudioFile(
        fileName: String,
        extension: String
    ): File? {
        val recordingDir = getExternalFilesDir(Environment.DIRECTORY_RECORDINGS) ?: run {
            Log.e(TAG, "External files dir is unavailable")
            return null
        }
        if (!recordingDir.exists() && !recordingDir.mkdirs()) {
            Log.e(TAG, "Failed to create parent directories for output")
            return null
        }
        // Never remove a previous session's only copy. Journaled files are retried at startup.

        val base = runCatching { String.format(fileName, extension) }.getOrNull() ?: return null
        var file = recordingDir.resolve(base)
        var suffix = 1
        while (file.exists()) {
            file = recordingDir.resolve(
                "${base.substringBeforeLast('.')} (${suffix++}).$extension"
            )
        }
        return file
    }

    /* Run MediaRecorder and UI notifications on the same looper. */
    private var lastNotifiedSecond = -1L
    private val updateRecording = object : Runnable {
        override fun run() {
            if (recorder == null || isPaused || saving) return
            elapsedTime = elapsedMs() / 1000L
            notifyCurrentSoundAmplitude(runCatching { recorder?.currentAmplitude ?: 0 }.getOrDefault(0))
            notifyElapsedTime(elapsedTime)
            if (lastNotifiedSecond != elapsedTime) {
                lastNotifiedSecond = elapsedTime
                notificationManager.notify(NOTIFICATION_ID, createRecordingNotification(elapsedTime))
            }
            handler.postDelayed(this, 200)
        }
    }
    private fun startTimers() { handler.removeCallbacks(updateRecording); handler.post(updateRecording) }
    private fun stopTimers() { handler.removeCallbacks(updateRecording) }

    /* Clients */
    private fun registerClient(client: RecorderClient) {
        synchronized(lock) {
            if (unregisterClientLocked(client.token)) {
                Log.i(TAG, "Client was already registered, override it.")
            }
            clients.put(client.token, client)
        }
        try {
            client.token.linkToDeath(RecorderClientDeathRecipient(this, client), 0)

            // Notify about the current status
            val currentStatus = when {
                saving -> UiStatus.SAVING
                recorder == null -> UiStatus.READY
                isPaused -> UiStatus.PAUSED
                else -> UiStatus.RECORDING
            }
            client.send(handler.obtainMessage(MSG_UI_STATUS, currentStatus))

            // Also notify about elapsed time
            if (currentStatus != UiStatus.READY) {
                client.send(handler.obtainMessage(MSG_TIME_ELAPSED, elapsedTime))
            }
        } catch (ignored: RemoteException) {
            // Already gone
        }
    }

    private fun unregisterClients() {
        synchronized(lock) {
            for (client in clients.values) {
                client.deathRecipient?.let {
                    client.token.unlinkToDeath(it, 0)
                }
            }
            clients.clear()
        }
    }

    @GuardedBy("lock")
    private fun unregisterClientLocked(token: IBinder): Boolean {
        val client = clients.remove(token) ?: return false
        client.deathRecipient?.let {
            token.unlinkToDeath(it, 0)
        }

        return true
    }

    private fun notifyStatus(newStatus: UiStatus) {
        notifyClients(MSG_UI_STATUS, newStatus)
    }

    private fun notifyCurrentSoundAmplitude(amplitude: Int) {
        notifyClients(MSG_SOUND_AMPLITUDE, amplitude)
    }

    private fun notifyElapsedTime(seconds: Long) {
        notifyClients(MSG_TIME_ELAPSED, seconds)
    }

    private fun notifyStartFailed(message: Int = R.string.recording_start_failed) {
        notifyClients(MSG_RECORDING_START_FAILED, message)
    }

    private fun notifyClients(what: Int, obj: Any) {
        val clients = synchronized(lock) { this.clients.values.toList() }
        for (client in clients) {
            client.send(handler.obtainMessage(what, obj))
        }
    }

    /* Notifications */
    private fun createNotificationChannel() {
        val name = getString(R.string.sound_channel_title)
        val description = getString(R.string.sound_channel_desc)

        val notificationChannel = NotificationChannel(
            NOTIFICATION_CHANNEL, name, NotificationManager.IMPORTANCE_LOW
        ).apply {
            this.description = description
        }

        notificationManager.createNotificationChannel(notificationChannel)
    }

    private fun createRecordingNotification(elapsedTime: Long): Notification {
        val intent = Intent(this, RecorderActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra("open_active_recording", true)
        val pi = PendingIntent.getActivity(
            this, 10, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPIntent = PendingIntent.getService(
            this, 0,
            Intent(this, SoundRecorderService::class.java)
                .setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val duration = DateUtils.formatElapsedTime(elapsedTime)
        val nb = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL)
            .setOngoing(true)
            .setContentText(getString(R.string.sound_notification_message, duration))
            .setSmallIcon(R.drawable.ic_mic)
            .setContentIntent(pi)
        if (isPaused) {
            val resumePIntent = PendingIntent.getService(
                this, 0,
                Intent(this, SoundRecorderService::class.java)
                    .setAction(ACTION_RESUME),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            nb.setContentTitle(getString(R.string.sound_recording_title_paused))
            nb.addAction(R.drawable.ic_play_arrow, getString(R.string.resume), resumePIntent)
        } else {
            val pausePIntent = PendingIntent.getService(
                this, 0,
                Intent(this, SoundRecorderService::class.java)
                    .setAction(ACTION_PAUSE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            nb.setContentTitle(getString(R.string.sound_recording_title_working))
            nb.addAction(R.drawable.ic_pause, getString(R.string.pause), pausePIntent)
        }
        nb.addAction(R.drawable.ic_stop, getString(R.string.stop), stopPIntent)
        nb.addAction(
            R.drawable.ic_bookmark,
            getString(R.string.marker_important),
            markerPendingIntent(ACTION_MARK_IMPORTANT, 3)
        )
        nb.addAction(
            R.drawable.ic_content_cut,
            getString(R.string.marker_segment),
            markerPendingIntent(ACTION_MARK_SEGMENT, 4)
        )
        return nb.build()
    }

    private fun markerPendingIntent(action: String, requestCode: Int) = PendingIntent.getService(
        this, requestCode, Intent(this, SoundRecorderService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun addMarker(type: MarkerType) {
        if (recorder == null || saving) return
        val at = elapsedMs()
        markers += Marker(at, type)
        elapsedTime = elapsedMs() / 1000L
        android.widget.Toast.makeText(
            this,
            if (type == MarkerType.IMPORTANT) R.string.marker_important_toast
            else R.string.marker_segment_toast,
            android.widget.Toast.LENGTH_SHORT
        ).show()
        notificationManager.notify(NOTIFICATION_ID, createRecordingNotification(elapsedTime))
    }

    private fun createShareNotification(uri: String): Notification? {
        val fileUri = Uri.parse(uri)

        preferencesManager.lastItemUri = fileUri

        val mimeType = recorder?.mimeType ?: "audio/mp4"

        val intent = Intent(this, ListActivity::class.java)

        val pi = PendingIntent.getActivity(
            this, 10, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val playPIntent = PendingIntent.getActivity(
            this, 0, Intent(this, PlaybackActivity::class.java)
                .putExtra(PlaybackActivity.EXTRA_URI, fileUri.toString())
                .putExtra(PlaybackActivity.EXTRA_AUTOPLAY, true),
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val sharePIntent = PendingIntent.getActivity(
            this, 0,
            RecordIntentHelper.getShareIntent(fileUri, mimeType),
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val deletePIntent = PendingIntent.getActivity(
            this, 0,
            RecordIntentHelper.getDeleteIntent(this),
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val duration = DateUtils.formatElapsedTime(elapsedTime)

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL)
            .setWhen(System.currentTimeMillis())
            .setContentTitle(getString(R.string.recording_completed_title))
            .setAutoCancel(true)
            .setContentText(getString(R.string.sound_notification_message, duration))
            .setSmallIcon(R.drawable.ic_mic)
            .addAction(R.drawable.ic_play_arrow, getString(R.string.play), playPIntent)
            .addAction(R.drawable.ic_share, getString(R.string.share), sharePIntent)
            .addAction(R.drawable.ic_delete, getString(R.string.delete), deletePIntent)
            .setContentIntent(pi)
            .build()
    }

    class RecorderClient private constructor(
        private val messenger: Messenger,
        val token: IBinder
    ) {
        var deathRecipient: DeathRecipient? = null

        fun send(message: Message?) {
            try {
                messenger.send(message)
            } catch (e: RemoteException) {
                Log.e(TAG, "Failed to send message", e)
            }
        }

        companion object {
            fun of(messenger: Messenger, token: IBinder) = RecorderClient(messenger, token)
        }
    }

    private class RecorderClientDeathRecipient(
        service: SoundRecorderService,
        private val client: RecorderClient
    ) : DeathRecipient {
        private val serviceRef: WeakReference<SoundRecorderService>

        init {
            serviceRef = WeakReference(service)
            client.deathRecipient = this
        }

        override fun binderDied() {
            val service = serviceRef.get() ?: return
            synchronized(service.lock) { service.unregisterClientLocked(client.token) }
        }
    }

    companion object {
        @Volatile var isRecording = false
            private set
        private const val TAG = "SoundRecorderService"

        const val ACTION_START = "START"
        const val ACTION_STOP = "STOP"
        const val ACTION_PAUSE = "PAUSE"
        const val ACTION_RESUME = "RESUME"
        const val ACTION_MARK_IMPORTANT = "MARK_IMPORTANT"
        const val ACTION_MARK_SEGMENT = "MARK_SEGMENT"

        const val MSG_REGISTER_CLIENT = 0
        const val MSG_UNREGISTER_CLIENT = 1
        const val MSG_UI_STATUS = 2
        const val MSG_SOUND_AMPLITUDE = 3
        const val MSG_TIME_ELAPSED = 4
        const val MSG_RECORDING_SAVED = 5
        const val MSG_RECORDING_FAILED = 6
        const val MSG_RECORDING_START_FAILED = 7

        const val EXTRA_FILE_NAME = "extra_filename"
        const val EXTRA_SESSION_ID = "extra_session_id"

        const val NOTIFICATION_ID = 60
        private const val NOTIFICATION_CHANNEL = "soundrecorder_notification_channel"
    }
}
