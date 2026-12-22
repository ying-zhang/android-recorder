/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder

import android.content.ComponentName
import android.content.DialogInterface
import android.net.Uri
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.drawable.AnimatedVectorDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.provider.MediaStore
import android.text.format.DateUtils
import android.view.View
import android.widget.TextView
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlinx.coroutines.launch
import org.lineageos.recorder.models.UiStatus
import org.lineageos.recorder.service.SoundRecorderService
import org.lineageos.recorder.ui.WaveFormView
import org.lineageos.recorder.utils.FileNameTemplate
import org.lineageos.recorder.utils.PermissionManager
import org.lineageos.recorder.utils.PreferencesManager
import org.lineageos.recorder.utils.Utils
import org.lineageos.recorder.viewmodels.RecordingsViewModel
import java.time.LocalDateTime
import kotlin.reflect.safeCast

class RecorderActivity : AppCompatActivity(R.layout.activity_main) {
    // View models
    private val model: RecordingsViewModel by viewModels()

    // Views
    private val contentView by lazy { findViewById<View>(android.R.id.content) }
    private val elapsedTimeText by lazy { findViewById<TextView>(R.id.elapsedTimeTextView) }
    private val floatingActionButton by lazy { findViewById<FloatingActionButton>(R.id.floatingActionButton) }
    private val pauseResumeImageView by lazy { findViewById<FloatingActionButton>(R.id.pauseResumeImageView) }
    private val recordingWaveFormView by lazy { findViewById<WaveFormView>(R.id.recordingWaveFormView) }
    private val titleTextView by lazy { findViewById<TextView>(R.id.titleTextView) }

    private val permissionManager by lazy { PermissionManager(this) }
    private val preferencesManager by lazy { PreferencesManager(this) }

    private lateinit var sessionId: String
    private var resultUri: Uri? = null
    private var resultDialog: androidx.appcompat.app.AlertDialog? = null
    private val results get() = org.lineageos.recorder.repository.RecordingResults
    private var autoStartRequested = false
    private var returnAudio = false
    private var hasRecordedAudio = false
    private var recordingFailed = false
    private var startPending = false

    private var uiStatus = UiStatus.READY

    private val messenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                SoundRecorderService.MSG_UI_STATUS -> setStatus(msg.obj as UiStatus)
                SoundRecorderService.MSG_SOUND_AMPLITUDE -> setVisualizerAmplitude(msg.obj as Int)
                SoundRecorderService.MSG_TIME_ELAPSED -> setElapsedTime(msg.obj as Long)
                SoundRecorderService.MSG_RECORDING_SAVED -> {
                    resultUri = (msg.obj as? String)?.let(Uri::parse)
                    hasRecordedAudio = resultUri != null
                }
                SoundRecorderService.MSG_RECORDING_FAILED -> recordingFailed = true
                SoundRecorderService.MSG_RECORDING_START_FAILED -> showStartFailed(msg.obj as Int)
                else -> super.handleMessage(msg)
            }
        }
    })

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val messengerService = Messenger(service)
            this@RecorderActivity.service = messengerService
            try {
                val msg = Message.obtain(
                    null,
                    SoundRecorderService.MSG_REGISTER_CLIENT
                )
                msg.replyTo = messenger
                messengerService.send(msg)
            } catch (e: RemoteException) {
                // In this case the service has crashed before we could even
                // do anything with it; we can count on soon being
                // disconnected (and then reconnected if it can be restarted)
                // so there is no need to do anything here.
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }
    private var service: Messenger? = null
    private var isServiceBound = false

    public override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        sessionId = savedInstanceState?.getString("session_id")
            ?: results.active(this) ?: java.util.UUID.randomUUID().toString()
        resultUri = savedInstanceState?.getString("result_uri")?.let(Uri::parse)
        hasRecordedAudio = resultUri != null
        autoStartRequested = savedInstanceState == null && intent.getBooleanExtra(EXTRA_START_RECORDING, false)
        intent.removeExtra(EXTRA_START_RECORDING)
        // Setup edge-to-edge
        WindowCompat.setDecorFitsSystemWindows(window, false)

        floatingActionButton.setOnClickListener { toggleSoundRecorder() }
        pauseResumeImageView.setOnClickListener { togglePause() }

        ViewCompat.setOnApplyWindowInsetsListener(contentView) { _, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())

            contentView.updatePadding(
                top = insets.top,
                left = insets.left,
                right = insets.right,
                bottom = insets.bottom,
            )

            windowInsets
        }

        if (MediaStore.Audio.Media.RECORD_SOUND_ACTION == intent.action) {
            returnAudio = true
        }

        findViewById<View>(R.id.markImportantButton).setOnClickListener { mark(SoundRecorderService.ACTION_MARK_IMPORTANT) }
        findViewById<View>(R.id.markSegmentButton).setOnClickListener { mark(SoundRecorderService.ACTION_MARK_SEGMENT) }
        doBindService()
    }

    public override fun onDestroy() {
        doUnbindService()
        resultDialog?.dismiss()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("session_id", sessionId)
        outState.putString("result_uri", resultUri?.toString())
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == PermissionManager.REQUEST_CODE) {
            if (permissionManager.hasEssentialPermissions()) {
                toggleAfterPermissionRequest()
            } else {
                permissionManager.onEssentialPermissionsDenied()
            }
        }
    }

    private fun setStatus(status: UiStatus) {
        applyUiStatus(status)
        if (autoStartRequested) {
            autoStartRequested = false
            if (status == UiStatus.READY) toggleSoundRecorder()
        }
        if (status != UiStatus.READY) return

        results.read(this, sessionId)?.let { result ->
            resultUri = result.uri?.let(Uri::parse)
            hasRecordedAudio = resultUri != null
            recordingFailed = resultUri == null
        }
        if (recordingFailed) {
            recordingFailed = false
            hasRecordedAudio = false
            showSaveFailed()
            return
        }

        if (!hasRecordedAudio) return
        if (returnAudio) {
            Utils.cancelShareNotification(this)
            promptUser()
        } else {
            hasRecordedAudio = false
            startActivity(Intent(this, ListActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
            results.acknowledge(this, sessionId)
            finish()
        }
    }

    private fun showSaveFailed() {
        if (resultDialog?.isShowing == true) return
        resultDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.recording_save_failed_title)
            .setMessage(R.string.recording_save_failed_message)
            .setPositiveButton(android.R.string.ok) { _, _ -> results.acknowledge(this, sessionId) }
            .show()
    }

    private fun showStartFailed(message: Int) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.recording_start_failed_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun setVisualizerAmplitude(amplitude: Int) {
        recordingWaveFormView.post { recordingWaveFormView.setAmplitude(amplitude) }
    }

    private fun setElapsedTime(seconds: Long) {
        elapsedTimeText.post {
            elapsedTimeText.text = DateUtils.formatElapsedTime(seconds)
        }
    }

    private fun toggleAfterPermissionRequest() {
        Handler(Looper.getMainLooper()).postDelayed({ toggleSoundRecorder() }, 500)
    }

    private fun toggleSoundRecorder() {
        when (uiStatus) {
            UiStatus.READY -> {
                if (permissionManager.requestEssentialPermissions()) return
                if (startPending) return
                startPending = true
                sessionId = java.util.UUID.randomUUID().toString()
                resultUri = null
                lifecycleScope.launch {
                    startPending = false
                    if (uiStatus != UiStatus.READY) return@launch
                    startService(
                        Intent(this@RecorderActivity, SoundRecorderService::class.java)
                            .setAction(SoundRecorderService.ACTION_START)
                            .putExtra(SoundRecorderService.EXTRA_SESSION_ID, sessionId)
                            .putExtra(
                                SoundRecorderService.EXTRA_FILE_NAME,
                                newRecordFileName()
                            )
                    )
                }
            }

            UiStatus.RECORDING, UiStatus.PAUSED -> {
                startService(
                    Intent(this, SoundRecorderService::class.java)
                        .setAction(SoundRecorderService.ACTION_STOP)
                )
            }

            UiStatus.SAVING -> Unit
        }
    }

    private fun mark(action: String) {
        if (uiStatus != UiStatus.RECORDING && uiStatus != UiStatus.PAUSED) return
        startService(Intent(this, SoundRecorderService::class.java).setAction(action))
    }

    private fun togglePause() {
        when (uiStatus) {
            UiStatus.RECORDING -> startService(
                Intent(this, SoundRecorderService::class.java)
                    .setAction(SoundRecorderService.ACTION_PAUSE)
            )

            UiStatus.PAUSED -> startService(
                Intent(this, SoundRecorderService::class.java)
                    .setAction(SoundRecorderService.ACTION_RESUME)
            )

            UiStatus.READY, UiStatus.SAVING -> {}
        }
    }

    private fun applyUiStatus(status: UiStatus) {
        uiStatus = status
        val isActive = status == UiStatus.RECORDING || status == UiStatus.PAUSED
        findViewById<View>(R.id.markButtons).isVisible = isActive
        floatingActionButton.isEnabled = status != UiStatus.SAVING
        recordingWaveFormView.setPaused(status != UiStatus.RECORDING)

        if (UiStatus.READY == status) {
            titleTextView.text = getString(R.string.main_sound_action)
            floatingActionButton.setImageResource(R.drawable.ic_mic)
            floatingActionButton.contentDescription = getString(R.string.main_sound_action)
            elapsedTimeText.isVisible = false
            recordingWaveFormView.isVisible = false
            pauseResumeImageView.isVisible = false
            recordingWaveFormView.setAmplitude(0)
        } else if (UiStatus.SAVING == status) {
            titleTextView.text = getString(R.string.sound_recording_title_saving)
            floatingActionButton.setImageResource(R.drawable.ic_stop)
            floatingActionButton.contentDescription = getString(R.string.sound_recording_title_saving)
            elapsedTimeText.isVisible = true
            recordingWaveFormView.isVisible = false
            pauseResumeImageView.isVisible = false
        } else {
            floatingActionButton.setImageResource(R.drawable.ic_stop)
            floatingActionButton.contentDescription = getString(R.string.stop)
            elapsedTimeText.isVisible = true
            recordingWaveFormView.isVisible = true
            recordingWaveFormView.setAmplitude(0)
            pauseResumeImageView.isVisible = true
            val prDrawable: Drawable?
            if (UiStatus.PAUSED == status) {
                titleTextView.text = getString(R.string.sound_recording_title_paused)
                pauseResumeImageView.contentDescription = getString(R.string.resume)
                prDrawable = ContextCompat.getDrawable(this, R.drawable.avd_play_to_pause)
            } else {
                titleTextView.text = getString(R.string.sound_recording_title_working)
                pauseResumeImageView.contentDescription = getString(R.string.pause)
                prDrawable = ContextCompat.getDrawable(this, R.drawable.avd_pause_to_play)
            }
            pauseResumeImageView.tooltipText = pauseResumeImageView.contentDescription
            pauseResumeImageView.setImageDrawable(prDrawable)
            AnimatedVectorDrawable::class.safeCast(prDrawable)?.start()
        }
    }

    private fun doBindService() {
        bindService(
            Intent(this, SoundRecorderService::class.java),
            serviceConnection, BIND_AUTO_CREATE
        )
        isServiceBound = true
    }

    private fun doUnbindService() {
        service?.let {
            try {
                val msg = Message.obtain(
                    null,
                    SoundRecorderService.MSG_UNREGISTER_CLIENT
                )
                msg.replyTo = messenger
                it.send(msg)
            } catch (e: RemoteException) {
                // There is nothing special we need to do if the service
                // has crashed.
            }
        }

        if (isServiceBound) {
            unbindService(serviceConnection)
            isServiceBound = false
        }
    }

    private fun confirmLastResult() {
        val resultIntent = Intent().setData(resultUri)
            .setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        setResult(RESULT_OK, resultIntent)
        results.acknowledge(this, sessionId)
        finish()
    }

    private fun discardLastResult() {
        val uri = resultUri ?: return
        lifecycleScope.launch {
            val deleted = model.deleteRecordings(uri)
            if (deleted) {
                if (preferencesManager.lastItemUri == uri) preferencesManager.lastItemUri = null
                results.acknowledge(this@RecorderActivity, sessionId)
                cancelResult(true)
            } else android.widget.Toast.makeText(this@RecorderActivity,
                R.string.delete_failed, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun cancelResult(quit: Boolean) {
        setResult(RESULT_CANCELED, Intent())
        hasRecordedAudio = false
        resultUri = null
        results.acknowledge(this, sessionId)
        if (quit) {
            finish()
        }
    }

    private fun promptUser() {
        if (resultDialog?.isShowing == true) return
        resultDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.confirm_result_title)
            .setMessage(R.string.confirm_result_message)
            .setPositiveButton(R.string.confirm) { _: DialogInterface?, _: Int ->
                confirmLastResult()
            }
            .setNegativeButton(R.string.discard) { _: DialogInterface?, _: Int ->
                discardLastResult()
            }
            .setNeutralButton(R.string.record_again) { _: DialogInterface?, _: Int ->
                cancelResult(false)
            }
            .setCancelable(false)
            .show()
    }

    private fun newRecordFileName(): String {
        val fallback = getString(R.string.sound_record_default_name)
        val now = LocalDateTime.now()
        val rendered = FileNameTemplate.render(
            preferencesManager.fileNameTemplate, now, fallback
        )
        return "$rendered.%1\$s"
    }

    companion object {
        const val EXTRA_START_RECORDING = "start_recording"
    }
}
