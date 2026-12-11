//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.mcvideo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** The parameter sets the capture puts before each IDR when the encoder doesn't repeat them itself. */
class H264RtpParameterSetsTest {
    private fun nal(type: Int, vararg rest: Int) = byteArrayOf((0x60 or type).toByte(), *rest.map { it.toByte() }.toByteArray())
    private val sps = nal(7, 0x42, 0xc0, 0x1f)
    private val pps = nal(8, 0xce, 0x3c, 0x80)
    private val sets = listOf(sps, pps)

    /** An encoder without KEY_PREPEND_HEADER_TO_SYNC_FRAMES: its IDR alone gets the cached SPS and PPS first. */
    @Test fun idrWithoutParameterSetsGetsThem() {
        val idr = nal(5, 0x88, 0x84)
        val out = H264Rtp.withParameterSets(listOf(idr), sets)
        assertEquals(listOf(7, 8, 5), out.map(H264Rtp::nalType))
        assertSame(sps, out[0]); assertSame(pps, out[1]); assertSame(idr, out[2])
    }

    /** An encoder that repeats them: nothing is added, so they aren't sent twice. */
    @Test fun idrWithParameterSetsIsUnchanged() {
        val picture = listOf(sps, pps, nal(5, 0x88))
        assertSame(picture, H264Rtp.withParameterSets(picture, sets))
    }

    /** Pictures between IDRs go as they are. */
    @Test fun nonIdrIsUnchanged() {
        val picture = listOf(nal(1, 0x9a))
        assertSame(picture, H264Rtp.withParameterSets(picture, sets))
    }

    /** An IDR in slices: the parameter sets come once, before the first slice. */
    @Test fun multiSliceIdrGetsThemOnce() {
        val out = H264Rtp.withParameterSets(listOf(nal(6, 0x05), nal(5, 0x88), nal(5, 0x89)), sets)
        assertEquals(listOf(7, 8, 6, 5, 5), out.map(H264Rtp::nalType))
    }
}
