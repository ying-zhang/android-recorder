/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class PlayQueueTest {
    private val tracks = (1..6).map { Track("uri:$it", "$it.mp3") }

    @Test fun completionRespectsModeAtEnd() {
        val queue = PlayQueue(tracks, tracks.last(), PlayMode.ORDER)
        assertNull(queue.step(automatic = true))
        queue.mode = PlayMode.REPEAT
        assertEquals(tracks.first(), queue.step(automatic = true))
        queue.mode = PlayMode.ONCE
        assertNull(queue.step(automatic = true))
        queue.mode = PlayMode.ONE
        assertEquals(tracks.first(), queue.step(automatic = true))
        assertEquals(tracks[1], queue.step())
    }

    @Test fun shuffledRoundsCoverEveryTrackAndBackRetracesHistory() {
        val q = PlayQueue(tracks, tracks[2], PlayMode.SHUFFLE, Random(17))
        val order = listOf(q.current) + List(29) { q.step()!! }
        order.chunked(6).forEach { assertEquals(tracks.toSet(), it.toSet()) }
        assertTrue(order.zipWithNext().none { it.first == it.second })
        assertEquals(order[28], q.step(back = true))
        assertEquals(order[29], q.step())
    }

    @Test fun editsPreserveCurrentAndDoNotResurrectRemovedTracks() {
        val q = PlayQueue(tracks, tracks.first(), PlayMode.ORDER)
        q.move(tracks[2], -1)
        assertEquals(tracks[2], q.step())
        q.mode = PlayMode.SHUFFLE
        q.remove(tracks[1])
        q.remove(q.current)
        assertTrue(q.current in q.tracks)
        repeat(25) { assertNotEquals(tracks[1], q.step()) }
    }
}
