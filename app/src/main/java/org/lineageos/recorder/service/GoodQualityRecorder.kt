/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.recorder.service

import android.Manifest.permission
import android.content.Context
import android.media.MediaRecorder
import androidx.annotation.RequiresPermission
import java.io.File
import java.io.IOException

class GoodQualityRecorder(private val context: Context) : SoundRecording {
    private var recorder: MediaRecorder? = null
    private var isPaused = false

    @RequiresPermission(permission.RECORD_AUDIO)
    @Throws(IOException::class)
    override fun startRecording(file: File) {
        val mediaRecorder = MediaRecorder(context)
        try {
        mediaRecorder.apply {
            setOutputFile(file)
            setAudioSource(MediaRecorder.AudioSource.DEFAULT)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioSamplingRate(44100)
            val prefs = org.lineageos.recorder.utils.PreferencesManager(context)
            setAudioChannels(prefs.audioChannels)
            setAudioEncodingBitRate(prefs.bitRate)
            prepare()
            start()
        }
        recorder = mediaRecorder
        } catch (e: Exception) {
            mediaRecorder.release()
            throw e
        }
    }

    override fun stopRecording() = recorder?.let {
        if (isPaused) {
            isPaused = false
            it.resume()
        }

        // needed to prevent app crash when starting and stopping too fast
        try {
            it.stop()
        } catch (rte: RuntimeException) {
            return false
        } finally {
            it.release()
            recorder = null
        }

        return true
    } ?: false

    override fun pauseRecording() = recorder?.let {
        if (isPaused) {
            return false
        }

        isPaused = true

        it.pause()

        true
    } ?: false

    override fun resumeRecording() = recorder?.let {
        if (!isPaused) {
            return false
        }

        it.resume()

        isPaused = false

        true
    } ?: false

    override val currentAmplitude: Int
        get() = recorder?.maxAmplitude ?: 0

    override val fileExtension = "m4a"

    override val mimeType = "audio/mp4"
}
