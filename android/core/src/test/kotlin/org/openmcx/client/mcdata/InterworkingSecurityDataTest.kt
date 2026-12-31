//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.mcdata

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openmcx.client.body.Multipart
import org.openmcx.client.body.Part
import org.openmcx.client.body.ResourceLists

class InterworkingSecurityDataTest {
    private val user = "sip:alice.mcdata@mcx.test"

    private fun bytes(vararg values: Int) = values.map { it.toByte() }.toByteArray()
    private fun message(data: ByteArray, to: String? = user) = Multipart.encode(listOf(
        Part(McdataInfo.CONTENT_TYPE, McdataInfo(requestUri = to, callingUserId = "sip:tetra-1001.mcdata@mcx.test").encode().toByteArray()),
        Part(InterworkingSecurityData.CONTENT_TYPE, data)))

    @Test fun coding() {
        // TS 29.582 table 17.2.1-1: type, external network type (optional), Payload TLV-E with content type BINARY.
        assertArrayEquals(bytes(1, 2, 0x78, 0, 3, 2, 0xab, 0xcd), InterworkingSecurityData(ExternalNetwork.TETRA, bytes(0xab, 0xcd)).encode())
        assertArrayEquals(bytes(1, 0x78, 0, 2, 2, 7), InterworkingSecurityData(null, bytes(7)).encode())
        for (network in listOf(null, ExternalNetwork.P25, ExternalNetwork.TETRA)) {
            val read = InterworkingSecurityData.decode(InterworkingSecurityData(network, ByteArray(300) { it.toByte() }).encode())
            assertEquals(network, read.network)
            assertArrayEquals(ByteArray(300) { it.toByte() }, read.payload)
        }
        for (bad in listOf(bytes(), bytes(1), bytes(3, 2, 0x78, 0, 1, 2), bytes(1, 3, 0x78, 0, 1, 2), bytes(1, 2, 0x77, 0, 1, 2),
            bytes(1, 2, 0x78, 0, 2, 1, 5), bytes(1, 2, 0x78, 0, 3, 2, 5), bytes(1, 2, 0x78, 0, 1, 2, 5), bytes(1, 2, 0x78, 0, 0)))
            assertThrows(McdataCodecError::class.java) { InterworkingSecurityData.decode(bad) }
    }

    @Test fun receivedAreKept() {
        // Clause 17.3.2.
        val service = SecurityDataService(user, "sip:mcdata@mcx.test")
        val data = InterworkingSecurityData(ExternalNetwork.TETRA, bytes(1, 0xff)).encode()
        message(data).let { (type, body) -> assertEquals(200, service.received(type, body)) }
        assertEquals(listOf(ReceivedSecurityData("sip:tetra-1001.mcdata@mcx.test", ExternalNetwork.TETRA, listOf(1, -1))), service.received.value)
        message(data, to = "sip:bob.mcdata@mcx.test").let { (type, body) -> assertEquals(403, service.received(type, body)) }
        message(bytes(1, 9)).let { (type, body) -> assertEquals(400, service.received(type, body)) }
        Multipart.encode(listOf(Part(InterworkingSecurityData.CONTENT_TYPE, data))).let { (type, body) -> assertEquals(400, service.received(type, body)) }
        Multipart.encode(listOf(Part(McdataInfo.CONTENT_TYPE, McdataInfo().encode().toByteArray()))).let { (type, body) -> assertNull(service.received(type, body)) }
        repeat(SecurityDataService.KEPT - 1) { message(data).let { (type, body) -> assertEquals(200, service.received(type, body)) } }
        message(data).let { (type, body) -> assertEquals(480, service.received(type, body)) }
    }

    @Test fun theRequest() {
        // Clause 17.3.1 steps 6 and 7.
        val (type, body) = SecurityDataService(user, "sip:mcdata@mcx.test").parts("urn:uuid:1", "sip:tetra-1001.mcdata@mcx.test",
            InterworkingSecurityData(ExternalNetwork.TETRA, bytes(5)))
        val parts = Multipart.parse(type, body).associateBy { it.mediaType }
        assertEquals(listOf("sip:tetra-1001.mcdata@mcx.test"), ResourceLists.parse(parts.getValue(ResourceLists.CONTENT_TYPE).text))
        assertArrayEquals(bytes(1, 2, 0x78, 0, 2, 2, 5), parts.getValue(InterworkingSecurityData.CONTENT_TYPE).content)
        assertTrue(McdataInfo.CONTENT_TYPE in parts)
    }
}
