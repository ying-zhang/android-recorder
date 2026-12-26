/* SPDX-License-Identifier: Apache-2.0 */
package org.lineageos.recorder

import kotlin.random.Random

data class Track(val uri: String, val title: String, val recording: Boolean = false, val duration: Long = 0)

enum class PlayMode(val label: Int) {
    ONCE(R.string.mode_once), ORDER(R.string.mode_order), REPEAT(R.string.mode_repeat),
    ONE(R.string.mode_one), SHUFFLE(R.string.mode_shuffle)
}

/** A shuffled round visits each track once. Going back retraces actual playback. */
class PlayQueue(
    tracks: List<Track>,
    start: Track,
    initial: PlayMode,
    private val random: Random = Random.Default,
) {
    private val items = tracks.distinctBy { it.uri }.toMutableList()
    val tracks: List<Track> get() = items
    var current = items.first { it.uri == start.uri }
        private set
    private val past = ArrayDeque<Track>()
    private val future = ArrayDeque<Track>()
    var mode = initial
        set(value) {
            field = value
            resetRound()
        }

    init { resetRound() }

    private fun resetRound() {
        past.clear()
        future.clear()
        if (mode == PlayMode.SHUFFLE) future.addAll((items - current).shuffled(random))
    }

    fun select(track: Track) {
        require(track in items)
        current = track
        resetRound()
    }

    fun move(track: Track, offset: Int) {
        val index = items.indexOf(track)
        if (index >= 0 && index + offset in items.indices) {
            items.add(index + offset, items.removeAt(index))
        }
    }

    fun remove(track: Track) {
        if (track == current) return
        items.remove(track)
        past.removeAll { it == track }
        future.removeAll { it == track }
    }

    fun step(back: Boolean = false, automatic: Boolean = false): Track? {
        val index = items.indexOf(current)
        if (automatic) when (mode) {
            PlayMode.ONCE -> return null
            PlayMode.ORDER -> if (index == items.lastIndex) return null
            PlayMode.ONE -> return current
            else -> Unit
        }
        if (mode == PlayMode.SHUFFLE && items.size > 1) {
            if (back) {
                if (past.isEmpty()) return null
                future.addFirst(current)
                current = past.removeLast()
            } else {
                if (future.isEmpty()) {
                    val round = items.shuffled(random).toMutableList()
                    if (round.first() == current) round.add(round.removeAt(0))
                    future.addAll(round)
                }
                past.addLast(current)
                if (past.size > items.size) past.removeFirst()
                current = future.removeFirst()
            }
        } else {
            current = items[(index + if (back) items.size - 1 else 1) % items.size]
        }
        return current
    }
}
