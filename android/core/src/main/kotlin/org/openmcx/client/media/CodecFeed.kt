//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.media

/**
 * The speech frames on their way into a codec. A codec that is behind (a busy device) has no input buffer free for a
 * moment: the frames wait here, in order, and go in as soon as it takes them, so that the speech comes late and not with
 * holes. More than [limit] frames waiting (20 ms each) would delay a live call too much: the oldest are given up.
 */
class CodecFeed(private val limit: Int = 25) {
    private val waiting = ArrayDeque<ByteArray>()

    /** Frames given up so far. */
    var dropped = 0
        private set

    /** Add [frame], and hand over what waits, oldest first, while [take] accepts it (false: no input buffer is free). */
    fun push(frame: ByteArray, take: (ByteArray) -> Boolean) {
        waiting.addLast(frame)
        hand(take)
        while (waiting.size > limit) { waiting.removeFirst(); dropped++ }
    }

    /** Hand over what waits, with nothing new to add. True when nothing waits any more. */
    fun hand(take: (ByteArray) -> Boolean): Boolean {
        while (waiting.isNotEmpty() && take(waiting.first())) waiting.removeFirst()
        return waiting.isEmpty()
    }

    fun clear() = waiting.clear()
}
