//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.media

import org.openmcx.client.sdp.MediaDescription

/**
 * The AMR-WB format (RFC 4867 §8.1) used of an audio line: its payload type, alignment and `mode-set` (empty: every
 * mode), and the milliseconds of speech in a packet the peer asks for (`a=ptime` within its `a=maxptime`).
 */
data class SpeechFormat(val payloadType: Int, val octetAligned: Boolean, val modeSet: List<Int>, val ptime: Int) {
    companion object {
        private const val COMMON_PAYLOAD_TYPE = 96

        /**
         * RFC 3264 §6.1: the first format of [audio] this client can decode, in the peer's order of preference: 16 kHz, one
         * channel, without CRCs, robust sorting or interleaving. In protected speech payload type 96, bandwidth-efficient,
         * goes first when it is there: the server cannot repack what it relays encrypted, so all use that one. Null: none.
         *
         * @throws IllegalArgumentException for a malformed `mode-set`
         */
        fun choose(audio: MediaDescription): SpeechFormat? {
            val milliseconds = minOf(audio.attribute("ptime")?.trim()?.toIntOrNull() ?: 20, audio.attribute("maxptime")?.trim()?.toIntOrNull() ?: 240)
            val ptime = (milliseconds / 20).coerceIn(1, 12) * 20 // whole frames; TS 26.179 §4.1.3: maxptime 240
            val usable = audio.formats.mapNotNull { it.toIntOrNull() }.mapNotNull { pt ->
                val encoding = audio.rtpmap[pt]?.uppercase()
                if (encoding != "AMR-WB/16000" && encoding != "AMR-WB/16000/1") return@mapNotNull null
                val fmtp = parameters(audio.fmtp(pt.toString()) ?: "")
                if (listOf("crc", "robust-sorting", "interleaving").any { it in fmtp && fmtp[it] != "0" }) return@mapNotNull null
                SpeechFormat(pt, fmtp["octet-align"] == "1", AmrWb.modeSet(fmtp["mode-set"]), ptime)
            }
            return usable.firstOrNull { audio.proto == "RTP/SAVP" && it.payloadType == COMMON_PAYLOAD_TYPE && !it.octetAligned } ?: usable.firstOrNull()
        }

        private fun parameters(text: String): Map<String, String?> = text.split(';').map { it.trim() }.filter { it.isNotEmpty() }
            .associate { p -> p.substringBefore('=').trim().lowercase() to p.substringAfter('=', "").trim().ifEmpty { null } }
    }
}
