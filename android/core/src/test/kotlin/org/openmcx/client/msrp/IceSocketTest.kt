//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.msrp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.openmcx.client.ice.Stun
import org.openmcx.client.ice.StunBuilder
import org.openmcx.client.ice.StunClass
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/** ICE over TCP under MSRP (RFC 6544, TS 24.282 §18.3.2.1) against a controlled agent as the OpenMCS server's. */
class IceSocketTest {
    private val config = IceTcpConfig("mine", "my-password-of-22-characters", "peer", "the-password-of-the-peer-1")

    @Test fun checksNominatesAndFrames() {
        // What the peer sends after the nomination: two frames with a STUN keep-alive between them.
        val keepAlive = StunBuilder(StunClass.INDICATION, ByteArray(12) { 1 }).finish(null as String?)
        ControlledIceEndpoint({ config }, reply = listOf("MSRP".toByteArray(), keepAlive, " a 200 OK".toByteArray())).use { peer ->
            val socket = IceSocket(Socket(InetAddress.getLoopbackAddress(), peer.server.localPort), config)
            socket.check(5_000)
            assertTrue(socket.selected)
            assertEquals("check controlling=true use=false signed=true", peer.next())
            val rest = listOf(peer.next()!!, peer.next()!!).sorted() // the peer's own check answered, before or after the nomination
            assertEquals("check controlling=true use=true signed=true", rest[0])
            assertTrue(rest[1], rest[1].startsWith("own check answered: true 127.0.0.1:"))
            val got = ByteArray(13)
            DataInputStream(socket.getInputStream()).readFully(got)
            assertEquals("MSRP a 200 OK", String(got))
            // Octets that would be read as a STUN message are split before the magic cookie (RFC 6544 §10.1).
            val stunLike = byteArrayOf(0, 1, 0, 0, 0x21, 0x12, 0xa4.toByte(), 0x42) + ByteArray(40_000) { 9 }
            socket.getOutputStream().write(stunLike)
            var all = ByteArray(0)
            while (all.size < stunLike.size) all += peer.frames.poll(5, TimeUnit.SECONDS) ?: error("no frame")
            assertArrayEquals(stunLike, all)
            socket.close()
        }
    }

    @Test fun refusedCheckFails() {
        ControlledIceEndpoint({ config }, refuse = true).use { peer ->
            val socket = IceSocket(Socket(InetAddress.getLoopbackAddress(), peer.server.localPort), config)
            try { socket.check(5_000); fail("refused") } catch (e: MsrpError) { assertTrue(e.message, e.message!!.contains("401")) }
        }
    }

    @Test fun msrpSessionUnderIce(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ControlledIceEndpoint({ config }).use { peer ->
            val connector = SocketMsrpConnector()
            connector.evaluate("127.0.0.1", peer.server.localPort, config)
            repeat(3) { peer.next() }
            // The peer answers no MSRP: the binding SEND is seen under ICE, then the session is closed.
            val session = MsrpSession(scope, connector, MsrpUri("127.0.0.1", 9, "me"), responseTimeoutMs = 300)
            runCatching { session.connect(MsrpUri("127.0.0.1", peer.server.localPort, "srv"), config) }
            val frame = peer.frames.poll(5, TimeUnit.SECONDS)!!
            val bind = MsrpDecoder().feed(frame, frame.size)
            assertEquals("SEND", bind.single().method)
            assertTrue(bind.single().body.isEmpty())
            session.close()
        }
    }

    /** TLS inside the ICE frames (RFC 6544 §10): the layered socket reads and writes the framed streams. */
    @Test fun tlsRunsInTheFrames() {
        ControlledIceEndpoint({ config }).use { peer ->
            val socket = IceSocket(Socket(InetAddress.getLoopbackAddress(), peer.server.localPort), config)
            socket.check(5_000)
            val tls = (javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory).createSocket(socket, "127.0.0.1", 1, true) as javax.net.ssl.SSLSocket
            tls.soTimeout = 300
            runCatching { tls.startHandshake() }
            val hello = ByteArrayInputStream(peer.frames.poll(5, TimeUnit.SECONDS)!!)
            assertEquals("a TLS handshake record in an RFC 4571 frame", 22, hello.read())
            tls.close()
        }
    }
}
