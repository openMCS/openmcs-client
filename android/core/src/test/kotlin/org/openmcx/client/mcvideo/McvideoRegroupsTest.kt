//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.mcvideo

import org.junit.Assert.assertEquals
import org.junit.Test

class McvideoRegroupsTest {
    /** TS 33.180 §7.3.11, TS 24.581 §13.3.3: the group whose GMK keys a call on a regroup, or on a group that is part of one. */
    @Test
    fun keyGroupOfACall() {
        val known = listOf(
            VideoRegroup("create", "sip:rg@x", "sip:pre@x", groups = listOf("sip:g@x", "sip:h@x")),
            // A temporary group of the GMS: its own preconfigured group.
            VideoRegroup("create", "sip:t@x", "sip:t@x", groups = listOf("sip:i@x", "sip:j@x")),
        ).associateBy { it.uri }
        fun keyed(group: String, held: Boolean) = VideoRegroup.callKeyGroup(group, known) { held }
        assertEquals("sip:pre@x", keyed("sip:rg@x", false))
        assertEquals("sip:pre@x", keyed("sip:g@x", true))
        assertEquals("sip:g@x", keyed("sip:g@x", false))
        assertEquals("sip:t@x", keyed("sip:t@x", false))
        assertEquals("sip:t@x", keyed("sip:i@x", true))
        assertEquals("sip:k@x", keyed("sip:k@x", true))
    }
}
