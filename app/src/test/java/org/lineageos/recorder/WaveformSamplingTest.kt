/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import org.junit.Assert.*
import org.junit.Test
import org.lineageos.recorder.utils.WaveformLoader

class WaveformSamplingTest {
    @Test fun longRecordingUsesFixedWorkAndCoversWholeTimeline() {
        val hour = WaveformLoader.sampleTimesUs(3_600_000L, 240)
        val day = WaveformLoader.sampleTimesUs(86_400_000L, 240)
        assertEquals(64, hour.size)
        assertEquals(hour.size, day.size)
        assertTrue(hour.first() < 60_000_000L)
        assertTrue(hour.last() > 3_540_000_000L)
        assertEquals(1, hour.asList().zipWithNext().map { it.second - it.first }.distinct().size)
    }

    @Test fun shortAndEmptyRecordingsHaveValidSamplePositions() {
        assertTrue(WaveformLoader.sampleTimesUs(0L, 240).isEmpty())
        assertArrayEquals(longArrayOf(500L), WaveformLoader.sampleTimesUs(1L, 240))
        assertEquals(10, WaveformLoader.sampleTimesUs(600L, 240).size)
        assertEquals(2, WaveformLoader.sampleTimesUs(3_600_000L, 2).size)
    }

    @Test fun interpolationPreservesSilenceAndAmplitudeTrend() {
        assertArrayEquals(FloatArray(240), WaveformLoader.interpolate(floatArrayOf(0f), 240), 0f)
        val peaks = WaveformLoader.interpolate(floatArrayOf(0f, 1f, 0f), 240)
        assertEquals(0f, peaks.first(), 0f)
        assertEquals(0f, peaks.last(), 0f)
        assertTrue(peaks[120] > 0.98f)
        assertTrue(peaks.all { it in 0f..1f })
    }
}
