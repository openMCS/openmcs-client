//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.client

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test
import org.openmcx.client.media.AmrWb
import org.openmcx.client.media.AudioDevices
import org.openmcx.client.media.AudioSink
import org.openmcx.client.media.AudioSource
import org.openmcx.client.media.SpeechCodecFactory
import org.openmcx.client.media.SpeechDecoder
import org.openmcx.client.media.SpeechEncoder
import org.openmcx.client.mcptt.Call
import org.openmcx.client.mcptt.CallType
import org.openmcx.client.mcptt.McpttService
import org.openmcx.client.mcvideo.VideoCall

/**
 * The list of the calls in progress while a call is released (a BYE from the server) and its
 * floor control or conference events are still being handled on other threads: a released call leaves the list for good.
 */
class CallListTest {
    private val rounds = 3000

    /** Calls released while they are reported as changed, one after the other: how many are in the list ([left]) afterwards. */
    private fun race(left: () -> Int, changed: (Int) -> Unit, release: suspend (Int) -> Unit): Int = runBlocking(Dispatchers.Default) {
        (0 until rounds).sumOf { id ->
            val events = List(3) { launch { repeat(20) { changed(id) } } }
            yield()
            release(id)
            events.forEach { it.join() }
            left()
        }
    }

    @Test
    fun aReleasedMcpttCallStaysOutOfTheList() {
        val lab = McvideoLab()
        try {
            val service = McpttService(lab.client, codecs, silence)
            val calls = List(rounds) { Call(it, CallType.PREARRANGED, false, "sip:alice.mcptt@mcx.test", "sip:operations@mcx.test") }
            assertEquals(0, race({ service.calls.value.size }, { service.changed(calls[it]) }) {
                service._calls.value = listOf(calls[it])
                service.release(calls[it], "released by the server")
            })
        } finally { lab.stop() }
    }

    @Test
    fun aReleasedMcvideoCallStaysOutOfTheList() {
        val lab = McvideoLab()
        try {
            val calls = List(rounds) { VideoCall(it, false, null, true, "sip:video-a@mcx.test", "prearranged") }
            assertEquals(0, race({ lab.video.calls.value.size }, { lab.video.changed(calls[it]) }) {
                lab.video._calls.value = listOf(calls[it])
                lab.video.release(calls[it], "released by the server")
            })
        } finally { lab.stop() }
    }

    private val silence = object : AudioDevices {
        override fun source(duplex: Boolean) = object : AudioSource { override fun read(frame: ShortArray) = false; override fun close() {} }
        override fun sink() = object : AudioSink { override fun write(frame: ShortArray) {}; override fun close() {} }
    }
    private val codecs = object : SpeechCodecFactory {
        override fun encoder(mode: Int) = object : SpeechEncoder {
            override fun encode(pcm: ShortArray) = AmrWb.Frame(2, true, ByteArray((AmrWb.frameBits(2) + 7) / 8))
            override fun close() {}
        }
        override fun decoder() = object : SpeechDecoder { override fun decode(frame: AmrWb.Frame?) = ShortArray(AmrWb.FRAME_SAMPLES); override fun close() {} }
    }
}
