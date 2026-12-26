/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.recorder.utils

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Approximate amplitude envelope from evenly spaced short windows, never a full-file decode. */
object WaveformLoader {
    private const val MAX_WINDOWS = 64
    private const val WINDOW_US = 60_000L
    private const val TIMEOUT_US = 2_000L
    private const val WINDOW_BUDGET_MS = 200L
    private const val TOTAL_BUDGET_MS = 4_000L
    // A cancelled activity must release its decoder before the next activity creates one.
    private val decoding = Mutex()

    suspend fun load(context: Context, uri: Uri, durationMs: Long, bins: Int,
        onAudioInfo: (AudioInfo) -> Unit): FloatArray? =
        withContext(Dispatchers.IO) {
            require(bins > 0)
            decoding.withLock {
                try {
                    decodePeaks(context, uri, bins, durationMs, onAudioInfo)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null // Waveform failure must never prevent playback.
                }
            }
        }

    internal fun sampleTimesUs(durationMs: Long, bins: Int): LongArray {
        require(bins > 0)
        if (durationMs <= 0) return longArrayOf()
        val count = minOf(bins, MAX_WINDOWS, (durationMs / 60L).coerceAtLeast(1L).toInt())
        return LongArray(count) { index ->
            ((index + 0.5) * durationMs * 1000.0 / count).toLong()
        }
    }

    internal fun interpolate(samples: FloatArray, bins: Int): FloatArray = FloatArray(bins) { index ->
        val position = ((index + 0.5f) * samples.size / bins - 0.5f)
            .coerceIn(0f, (samples.size - 1).toFloat())
        val left = position.toInt()
        val right = minOf(left + 1, samples.lastIndex)
        samples[left] + (samples[right] - samples[left]) * (position - left)
    }

    private suspend fun decodePeaks(context: Context, uri: Uri, bins: Int, durationMs: Long,
        onAudioInfo: (AudioInfo) -> Unit): FloatArray? {
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
            val extractor = MediaExtractor()
            try {
                if (descriptor.declaredLength >= 0) {
                    extractor.setDataSource(descriptor.fileDescriptor, descriptor.startOffset, descriptor.declaredLength)
                } else {
                    extractor.setDataSource(descriptor.fileDescriptor)
                }
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: return null
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                val duration = if (durationMs > 0) durationMs else
                    if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000L else 0L
                val audioInfo = AudioInfo.from(format, duration,
                    if (extractor.trackCount == 1) descriptor.length else -1L)
                withContext(Dispatchers.Main) { onAudioInfo(audioInfo) }
                val times = sampleTimesUs(duration, bins)
                if (times.isEmpty()) return null
                val peaks = FloatArray(times.size)
                val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME) ?: return null)
                var started = false
                try {
                    codec.configure(format, null, null, 0)
                    codec.start()
                    started = true
                    val deadline = SystemClock.elapsedRealtime() + TOTAL_BUDGET_MS
                    var encoding = AudioFormat.ENCODING_PCM_16BIT
                    for (index in times.indices) {
                        currentCoroutineContext().ensureActive()
                        if (SystemClock.elapsedRealtime() >= deadline) return null
                        extractor.seekTo(times[index], MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        codec.flush()
                        val windowDeadline = minOf(deadline, SystemClock.elapsedRealtime() + WINDOW_BUDGET_MS)
                        val info = MediaCodec.BufferInfo()
                        var inputDone = false
                        var outputCount = 0
                        var peak = 0f
                        while (SystemClock.elapsedRealtime() < windowDeadline) {
                            currentCoroutineContext().ensureActive()
                            if (!inputDone) {
                                val input = codec.dequeueInputBuffer(TIMEOUT_US)
                                if (input >= 0) {
                                    val buffer = codec.getInputBuffer(input) ?: return null
                                    buffer.clear()
                                    val size = extractor.readSampleData(buffer, 0)
                                    inputDone = size < 0
                                    codec.queueInputBuffer(input, 0, size.coerceAtLeast(0),
                                        if (inputDone) 0L else extractor.sampleTime,
                                        if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                                    if (!inputDone) extractor.advance()
                                }
                            }
                            val output = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                encoding = codec.outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING,
                                    AudioFormat.ENCODING_PCM_16BIT)
                            } else if (output >= 0) {
                                try {
                                    codec.getOutputBuffer(output)?.let { buffer ->
                                        if (info.size > 0) {
                                            buffer.position(info.offset)
                                            buffer.limit(info.offset + info.size)
                                            peak = maxOf(peak, peakOf(buffer, encoding))
                                            outputCount++
                                        }
                                    }
                                } finally {
                                    codec.releaseOutputBuffer(output, false)
                                }
                                if (outputCount >= 3 || info.presentationTimeUs >= times[index] + WINDOW_US ||
                                    info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                            }
                        }
                        if (outputCount == 0) return null
                        peaks[index] = peak
                    }
                    return interpolate(peaks, bins)
                } finally {
                    try { if (started) codec.stop() } finally { codec.release() }
                }
            } finally {
                extractor.release()
            }
        }
        return null
    }

    private fun peakOf(buffer: ByteBuffer, encoding: Int): Float {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        var peak = 0f
        // A few hundred PCM values per window are enough for this approximate envelope.
        val bytesPerSample = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
        val stride = (buffer.remaining() / bytesPerSample / 512).coerceAtLeast(1) * bytesPerSample
        var offset = buffer.position()
        while (offset + bytesPerSample <= buffer.limit()) {
            val value = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) abs(buffer.getFloat(offset))
                else abs(buffer.getShort(offset).toInt()) / 32768f
            if (value.isFinite()) peak = maxOf(peak, value.coerceIn(0f, 1f))
            offset += stride
        }
        return peak
    }
}
