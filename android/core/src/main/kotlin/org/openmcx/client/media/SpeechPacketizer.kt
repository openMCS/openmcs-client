//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.media

/**
 * The encoded 20 ms frames of a talk burst as RTP payloads of [ptime] ms (RFC 4867), [octetAligned] or not. Frames of a
 * pause that the encoder does not send (NO_DATA, TS 26.193) leave a gap in the timestamps, not a packet; the marker bit is
 * on the first packet of each talkspurt (RFC 3551 §4.1).
 */
class SpeechPacketizer(ptime: Int, private val octetAligned: Boolean) {
    class Packet(val payload: ByteArray, val timestamp: Long, val marker: Boolean)

    private val framesPerPacket = (ptime / 20).coerceIn(1, 12)
    private val pending = mutableListOf<AmrWb.Frame>()
    private var timestamp = 0L
    private var talkspurt = true

    /** The packet that [frame], sampled at the RTP time [at], completes, if any. */
    fun add(frame: AmrWb.Frame, at: Long): Packet? {
        if (pending.isEmpty()) timestamp = at
        pending += frame
        return if (pending.size < framesPerPacket) null else flush()
    }

    /** The frames waiting as a packet: before a gap (a muted microphone) and at the end of the speech. */
    fun flush(): Packet? {
        while (pending.lastOrNull()?.ft == AmrWb.FT_NO_DATA) pending.removeAt(pending.lastIndex)
        if (pending.isEmpty()) return null
        val speech = pending.any { it.ft < AmrWb.FT_SID }
        val packet = Packet(AmrWb.pack(pending, octetAligned), timestamp, speech && talkspurt)
        talkspurt = !speech
        pending.clear()
        return packet
    }

    /** The microphone is muted: the next packet starts a talkspurt. */
    fun pause(): Packet? = flush().also { talkspurt = true }
}

/**
 * The end of the speech: what a codec that is behind still holds of it goes to [send], which is told each frame's place in
 * the stream by its call; for [limitMs] at most, then the rest is given up.
 */
fun SpeechEncoder.finish(limitMs: Long = 500, send: (AmrWb.Frame) -> Unit) {
    val end = System.nanoTime() + limitMs * 1_000_000
    while (System.nanoTime() < end) send(remaining() ?: return)
    discard()
}
