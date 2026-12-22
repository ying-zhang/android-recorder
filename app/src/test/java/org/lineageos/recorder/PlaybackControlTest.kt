package org.lineageos.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackControlTest {
    private open class FakePort : PlayerPort {
        override var isPlaying: Boolean = false
        override var positionMs: Long = 0L
        val seeks = mutableListOf<Long>()
        override var looping: Boolean = false
        var lastSpeed: Float = 1f
        override fun seekTo(positionMs: Long) {
            seeks += positionMs
            this.positionMs = positionMs
        }
        override fun start() { isPlaying = true }
        override fun pause() { isPlaying = false }
        override fun setSpeed(speed: Float) { lastSpeed = speed }
    }

    private fun control(port: FakePort, duration: Long = 10_000L) =
        PlaybackControl(port, { duration }, {}, false)

    @Test fun seekNearCurrentPositionStillMovesPlayer() {
        val port = FakePort().apply { positionMs = 2_000L }
        val control = control(port)
        control.onPrepared()
        control.seekTo(2_300L, false)
        assertEquals(listOf(2_300L), port.seeks)
        assertEquals(2_300L, control.displayPositionMs())
        assertFalse(port.isPlaying)
    }

    @Test fun tapToPlayNearCurrentPositionStartsImmediately() {
        val port = FakePort().apply { positionMs = 2_000L }
        val control = control(port)
        control.onPrepared()
        control.seekTo(2_200L, true)
        assertTrue(port.isPlaying)
    }

    @Test fun latestSeekWinsWhenEarlierCompletionArrives() {
        val port = FakePort()
        val control = control(port)
        control.onPrepared()
        control.seekTo(5_000L, true)
        control.seekTo(8_000L, false)
        // Completion of the earlier seek must not clear the newer target.
        port.positionMs = 5_000L
        control.onSeekComplete()
        assertEquals(8_000L, control.displayPositionMs())
        assertFalse(port.isPlaying)
        port.positionMs = 8_000L
        control.onSeekComplete()
        assertEquals(8_000L, control.displayPositionMs())
        assertFalse(port.isPlaying)
    }

    @Test fun playAfterSeekStartsOnlyWhenSeekCompletes() {
        val port = FakePort()
        val control = control(port)
        control.onPrepared()
        control.seekTo(4_000L, true)
        assertFalse(port.isPlaying)
        control.onSeekComplete()
        assertTrue(port.isPlaying)
    }

    @Test fun loopingIsAppliedOnPrepare() {
        val port = FakePort()
        val control = PlaybackControl(port, { 10_000L }, {}, false)
        control.setLooping(true)
        assertFalse(port.looping)
        control.onPrepared()
        assertTrue(port.looping)
    }

    @Test fun speedChangeDoesNotStartPausedPlayback() {
        val port = object : FakePort() {
            override fun setSpeed(speed: Float) {
                lastSpeed = speed
                isPlaying = true // simulate a player that starts on speed change
            }
        }
        val control = control(port)
        control.onPrepared()
        control.setSpeed(1.5f)
        assertEquals(1.5f, port.lastSpeed)
        assertFalse(port.isPlaying)
    }
}
