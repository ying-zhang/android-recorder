/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder.utils

import android.content.Context
import android.media.MediaFormat
import org.lineageos.recorder.R
import java.text.NumberFormat
import kotlin.math.roundToLong

data class AudioInfo(
    val mime: String?,
    val channels: Int,
    val sampleRate: Int,
    val bitRate: Int,
    val estimatedKbps: Double?,
) {
    fun summary(context: Context): String = buildList {
        when (mime) {
            MediaFormat.MIMETYPE_AUDIO_AAC -> add("AAC")
            MediaFormat.MIMETYPE_AUDIO_MPEG -> add("MP3")
            MediaFormat.MIMETYPE_AUDIO_FLAC -> add("FLAC")
            MediaFormat.MIMETYPE_AUDIO_OPUS -> add("Opus")
            MediaFormat.MIMETYPE_AUDIO_VORBIS -> add("Vorbis")
            MediaFormat.MIMETYPE_AUDIO_RAW -> add("PCM")
        }
        when (channels) {
            1 -> add(context.getString(R.string.playback_mono))
            2 -> add(context.getString(R.string.playback_stereo))
            in 3..Int.MAX_VALUE -> add(context.getString(R.string.playback_channels, channels))
        }
        when {
            bitRate > 0 -> add("${(bitRate / 1000.0).roundToLong()} kbps")
            estimatedKbps != null -> add("≈${estimatedKbps.roundToLong()} kbps")
        }
        if (sampleRate > 0) {
            val rate = NumberFormat.getNumberInstance().format(sampleRate / 1000.0)
            add("$rate kHz")
        }
    }.joinToString(" · ")

    companion object {
        // File size includes container overhead. Only use it for single-track audio.
        fun from(format: MediaFormat, durationMs: Long, audioFileBytes: Long): AudioInfo {
            val bitRate = format.getInteger(MediaFormat.KEY_BIT_RATE, 0)
            return AudioInfo(
                format.getString(MediaFormat.KEY_MIME),
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT, 0),
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE, 0),
                bitRate,
                if (bitRate <= 0 && durationMs > 0 && audioFileBytes > 0)
                    audioFileBytes * 8.0 / durationMs else null,
            )
        }
    }
}
