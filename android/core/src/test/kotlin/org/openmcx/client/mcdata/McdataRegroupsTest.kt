//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.mcdata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openmcx.client.body.Multipart
import org.openmcx.client.body.Part

class McdataRegroupsTest {
    private val psi = "sip:mcdata@mcx.test"

    // TS 24.282 annex D.6, as the participating function sends it (§23.2.2.4).
    private fun document(action: String, groups: List<String> = emptyList(), users: List<String> = emptyList()) =
        """<?xml version="1.0"?><mcdataregroup xmlns="urn:3gpp:ns:preconfiguredRegroup:1.0"><mcdataregroup-Params>""" +
            """<preconfig-group-id><preconfigured-group>sip:operations@mcx.test</preconfigured-group></preconfig-group-id>""" +
            """<mcdata-regroup-uri><mcdata-regroup-uri>sip:mcdata-regroup-t@mcx.test</mcdata-regroup-uri></mcdata-regroup-uri>""" +
            (if (groups.isNotEmpty()) "<groups-for-regroup>${groups.joinToString("") { "<group>$it</group>" }}</groups-for-regroup>" else "") +
            (if (users.isNotEmpty()) "<users-for-regroup>${users.joinToString("") { "<user>$it</user>" }}</users-for-regroup>" else "") +
            "<regroup-action>$action</regroup-action></mcdataregroup-Params></mcdataregroup>"

    private fun message(xml: String) = Multipart.encode(listOf(
        Part(McdataInfo.CONTENT_TYPE, McdataInfo(clientId = "urn:uuid:1").encode().toByteArray()),
        Part(McdataRegroup.CONTENT_TYPE, xml.toByteArray())))

    @Test fun groupRegroupCreatedThenRemoved() {
        // §23.2.1.3 2), 3)a), c), 4); §23.2.1.4: 200 (OK), the identity stored with its groups, affiliated; then forgotten.
        val regroups = McdataRegroups(psi)
        val (type, body) = message(document("create", groups = listOf("sip:operations@mcx.test", "sip:operations-noemergency@mcx.test")))
        assertEquals(200, regroups.received(type, body, psi))
        val r = regroups.state.value.regroups.getValue("sip:mcdata-regroup-t@mcx.test")
        assertEquals("sip:operations@mcx.test", r.preconfigured)
        assertEquals(listOf("sip:operations@mcx.test", "sip:operations-noemergency@mcx.test"), r.groups)
        assertFalse(r.userRegroup)
        assertTrue(regroups.affiliated("sip:mcdata-regroup-t@mcx.test"))
        val (type2, body2) = message(document("remove"))
        assertEquals(200, regroups.received(type2, body2, psi))
        assertFalse(regroups.affiliated("sip:mcdata-regroup-t@mcx.test"))
        assertEquals(2, regroups.state.value.notifications)
    }

    @Test fun userRegroupIsKeptAsOne() {
        // §23.2.1.3 3)b): <users-for-regroup> makes it a user regroup.
        val regroups = McdataRegroups(psi)
        val (type, body) = message(document("create", users = listOf("sip:bob.mcdata@mcx.test")))
        assertEquals(200, regroups.received(type, body, psi))
        assertTrue(regroups.state.value.regroups.getValue("sip:mcdata-regroup-t@mcx.test").userRegroup)
    }

    @Test fun otherMessagesAndSendersAreNotTaken() {
        val regroups = McdataRegroups(psi)
        val (type, body) = Multipart.encode(listOf(Part(McdataInfo.CONTENT_TYPE, McdataInfo(clientId = "urn:uuid:1").encode().toByteArray())))
        assertNull(regroups.received(type, body, psi))
        val (t2, b2) = message(document("create", groups = listOf("sip:operations@mcx.test")))
        assertEquals(403, regroups.received(t2, b2, "sip:bob.mcdata@mcx.test"))
        val (t3, b3) = message("<nonsense/>")
        assertEquals(400, regroups.received(t3, b3, psi))
        assertTrue(regroups.state.value.regroups.isEmpty())
    }

    @Test fun theDocumentOfARequestAndTheConfiguredGroup() {
        // §23.2.1.1, annex D.6; §23.1: the regroup has the configuration, keys included, of its preconfigured group.
        val asked = McdataRegroup("create", "sip:r@mcx.test", "sip:operations@mcx.test", users = listOf("sip:bob.mcdata@mcx.test"))
        assertEquals(asked, McdataRegroup.parse(asked.encode()))
        val told = mutableListOf<String?>()
        val regroups = McdataRegroups(psi, created = { told += it.preconfigured })
        val (type, body) = message(asked.encode())
        assertEquals(200, regroups.received(type, body, psi))
        assertEquals("sip:operations@mcx.test", regroups.configuredGroup("sip:r@mcx.test"))
        assertEquals("sip:other@mcx.test", regroups.configuredGroup("sip:other@mcx.test"))
        val removal = McdataRegroup("remove", "sip:r@mcx.test", "sip:operations@mcx.test")
        val (type2, body2) = message(removal.encode())
        assertEquals(200, regroups.received(type2, body2, psi))
        assertEquals("sip:r@mcx.test", regroups.configuredGroup("sip:r@mcx.test"))
        assertEquals(listOf<String?>("sip:operations@mcx.test"), told)
    }
}
