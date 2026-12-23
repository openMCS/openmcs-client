//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.msrp

import org.junit.Assert.assertEquals
import org.openmcx.client.ice.Stun
import org.openmcx.client.ice.StunAddress
import org.openmcx.client.ice.StunBuilder
import org.openmcx.client.ice.StunClass
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The passive, controlled side (the MCData server's role) of one connection at a time: answers checks, sends its own, records the application's
 * frames. [config]: the client's view of the credentials.
 */
internal class ControlledIceEndpoint(val config: () -> IceTcpConfig, val refuse: Boolean = false, val reply: List<ByteArray> = emptyList()) : AutoCloseable {
    val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
    val frames = LinkedBlockingQueue<ByteArray>()
    val seen = LinkedBlockingQueue<String>()
    private val thread = Thread { while (runCatching { serve(server.accept()) }.isSuccess) {} }.also { it.isDaemon = true; it.start() }

    private fun out(s: Socket, payload: ByteArray) {
        s.getOutputStream().write(byteArrayOf((payload.size ushr 8).toByte(), payload.size.toByte()) + payload)
    }

    private fun serve(s: Socket) {
        val input = DataInputStream(s.getInputStream())
        var asked = false
        while (true) {
            val frame = runCatching { ByteArray(input.readUnsignedShort()).also(input::readFully) }.getOrNull() ?: return
            if (!Stun.isStun(frame)) { frames.add(frame); continue }
            val m = Stun.decode(frame)!!
            if (m.type == StunClass.SUCCESS) { seen.add("own check answered: ${Stun.checkIntegrity(frame, m, config().localPwd)} ${m.xorMapped}"); continue }
            if (m.type != StunClass.REQUEST) { seen.add("${m.type}"); continue }
            assertEquals("${config().remoteUfrag}:${config().localUfrag}", m.username)
            seen.add("check controlling=${m.iceControlling != null} use=${m.useCandidate} signed=${Stun.checkIntegrity(frame, m, config().remotePwd)}")
            if (refuse) { out(s, StunBuilder(StunClass.ERROR, m.transaction).error(401, "Unauthorized").finish(null as String?)); s.close(); return }
            out(s, StunBuilder(StunClass.SUCCESS, m.transaction).xorMapped(StunAddress(s.inetAddress.address, s.port)).finish(config().remotePwd))
            if (!asked) {
                asked = true
                out(s, StunBuilder(StunClass.REQUEST, ByteArray(12) { 7 }).username("${config().localUfrag}:${config().remoteUfrag}").priority(1L).iceControlled(5L).finish(config().localPwd))
            }
            if (m.useCandidate) reply.forEach { out(s, it) }
        }
    }

    fun next(): String? = seen.poll(5, TimeUnit.SECONDS)
    override fun close() = server.close()
}
