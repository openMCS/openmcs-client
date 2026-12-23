//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class JitterBufferTest {
    private fun frame(n: Int) = AmrWb.Frame(2, true, byteArrayOf(n.toByte()))

    private fun played(b: JitterBuffer, count: Int) = List(count) { b.pull() }

    @Test
    fun startsAtTargetDepthAndPlaysInOrder() {
        val b = JitterBuffer(minDepth = 2)
        b.push(1000, listOf(frame(0)), 0)
        assertEquals(JitterBuffer.Pull.Silence, b.pull())
        b.push(1320, listOf(frame(1)), 20)
        b.push(1640, listOf(frame(2)), 40)
        val out = played(b, 3).map { (it as JitterBuffer.Pull.Frame).frame.speech[0].toInt() }
        assertEquals(listOf(0, 1, 2), out)
    }

    @Test
    fun reordersAndConcealsLoss() {
        val b = JitterBuffer(minDepth = 3)
        b.push(0, listOf(frame(0)), 0)
        b.push(640, listOf(frame(2)), 20)   // frame 1 lost
        b.push(960, listOf(frame(3)), 25)
        b.push(1280, listOf(frame(4)), 60)
        val out = played(b, 5)
        assertEquals(JitterBuffer.Pull.Frame(frame(0)), out[0])
        assertEquals(JitterBuffer.Pull.Lost, out[1])
        assertEquals(JitterBuffer.Pull.Frame(frame(2)), out[2])
        assertEquals(1, b.concealed)
    }

    @Test
    fun multiFramePacketsAndTimestampWrap() {
        val b = JitterBuffer(minDepth = 2)
        b.push(0xffffff00L, listOf(frame(0), frame(1)), 0)
        b.push((0xffffff00L + 640) and 0xffffffffL, listOf(frame(2), frame(3)), 40)
        val out = played(b, 4).map { (it as JitterBuffer.Pull.Frame).frame.speech[0].toInt() }
        assertEquals(listOf(0, 1, 2, 3), out)
    }

    /** TS 26.193: SID_FIRST, the first SID_UPDATE 3 frames later, then one every 8 frames; TS 26.192: comfort noise between. */
    @Test
    fun aPauseIsComfortNoiseWithoutAHole() {
        val b = JitterBuffer(minDepth = 2)
        val sid = AmrWb.Frame(AmrWb.FT_SID, true, ByteArray(5))
        val sent = (0..4).associateWith { frame(it) } + mapOf(5 to sid, 8 to sid, 16 to sid, 24 to sid) + (30..34).associateWith { frame(it) }
        val out = mutableListOf<JitterBuffer.Pull>()
        for (n in 0..36) {
            sent[n]?.let { b.push(n * 320L, listOf(it), n * 20L) }
            out += b.pull()
        }
        val start = out.indexOfFirst { it is JitterBuffer.Pull.Frame }
        for (n in 0..34) assertEquals("frame $n", sent[n]?.let { JitterBuffer.Pull.Frame(it) } ?: JitterBuffer.Pull.Comfort, out[start + n])
        assertEquals(0, b.concealed); assertEquals(0, b.late)
    }

    /** The pause ends without speech: comfort noise for half a second, then the burst is over. */
    @Test
    fun aPauseWithoutMoreSidEnds() {
        val b = JitterBuffer(minDepth = 1)
        b.push(0, listOf(AmrWb.Frame(AmrWb.FT_SID, true, ByteArray(5))), 0)
        val out = played(b, 40)
        assertEquals(25, out.count { it == JitterBuffer.Pull.Comfort })
        assertEquals(JitterBuffer.Pull.Silence, out.last())
    }

    /** Speech that comes after its playout time because of the pause's comfort noise is played, not dropped. */
    @Test
    fun speechDelayedInAPauseIsPlayed() {
        val b = JitterBuffer(minDepth = 1)
        b.push(0, listOf(AmrWb.Frame(AmrWb.FT_SID, true, ByteArray(5))), 0)
        played(b, 10)
        b.push(7 * 320L, listOf(frame(7)), 200)
        assertEquals(JitterBuffer.Pull.Frame(frame(7)), b.pull())
        assertEquals(0, b.late)
    }

    @Test
    fun packetizerFollowsPtimeAndPauses() {
        val none = AmrWb.Frame(AmrWb.FT_NO_DATA, false, ByteArray(0))
        val speech = AmrWb.Frame(0, true, ByteArray(17))
        val sid = AmrWb.Frame(AmrWb.FT_SID, true, ByteArray(5))
        val single = SpeechPacketizer(20, false)
        val sent = listOf(speech, speech, sid, none, none, sid, none, speech).mapIndexedNotNull { i, f -> single.add(f, i * 320L) }
        assertEquals(listOf(0L, 320L, 640L, 1600L, 2240L), sent.map { it.timestamp })
        assertEquals(listOf(true, false, false, false, true), sent.map { it.marker })
        val triple = SpeechPacketizer(60, true)
        val packets = List(7) { triple.add(speech, it * 320L) }.filterNotNull() + listOfNotNull(triple.pause())
        assertEquals(listOf(0L, 960L, 1920L), packets.map { it.timestamp })
        assertEquals(listOf(3, 3, 1), packets.map { AmrWb.unpack(it.payload, true).size })
        assertEquals(null, triple.flush())
    }

    @Test
    fun targetGrowsWithJitter() {
        val calm = JitterBuffer()
        val rough = JitterBuffer()
        val rnd = Random(1)
        for (i in 0 until 200) {
            calm.push(i * 320L, listOf(frame(i)), i * 20L)
            rough.push(i * 320L, listOf(frame(i)), i * 20L + rnd.nextLong(0, 80))
        }
        assertEquals(2, calm.target)
        assertTrue("rough target ${rough.target}", rough.target > calm.target)
    }
}
