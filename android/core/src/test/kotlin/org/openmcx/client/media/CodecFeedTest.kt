//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.media

import org.junit.Assert.assertEquals
import org.junit.Test

/** A codec that has no input buffer free for a while delays the speech, and loses none of it. */
class CodecFeedTest {
    private val taken = mutableListOf<Int>()
    private var free = 0

    private fun take(frame: ByteArray): Boolean {
        if (free == 0) return false
        free--
        taken += frame[0].toInt()
        return true
    }

    private fun CodecFeed.push(number: Int) = push(byteArrayOf(number.toByte()), ::take)

    @Test fun framesWaitForABusyCodecAndGoInOrder() {
        val feed = CodecFeed()
        free = 1
        for (n in 0..5) feed.push(n) // the codec takes the first, then stalls
        assertEquals(listOf(0), taken)
        free = 10
        feed.push(6)
        assertEquals((0..6).toList(), taken)
        assertEquals(0, feed.dropped)
    }

    @Test fun onlyALongStallGivesUpTheOldest() {
        val feed = CodecFeed(limit = 3)
        for (n in 0..4) feed.push(n)
        free = 10
        feed.push(5)
        assertEquals(listOf(2, 3, 4, 5), taken)
        assertEquals(2, feed.dropped)
    }

    @Test fun whatWaitsIsHandedOverAtTheEnd() {
        val feed = CodecFeed()
        for (n in 0..2) feed.push(n)
        free = 2
        assertEquals(false, feed.hand(::take))
        free = 2
        assertEquals(true, feed.hand(::take))
        assertEquals(listOf(0, 1, 2), taken)
    }
}
