//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.msrp

import org.openmcx.client.ice.Stun
import org.openmcx.client.ice.StunAddress
import org.openmcx.client.ice.StunBuilder
import org.openmcx.client.ice.StunClass
import org.openmcx.client.ice.StunMessage
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketImpl
import java.net.SocketTimeoutException
import java.security.SecureRandom

// ICE over TCP for one MSRP connection of an MCData pre-established session (TS 24.282 §18.3.2.1), as the OpenMCS
// server's src/media/ice_tcp.cpp: the RFC 4571 frames that RFC 6544 puts under everything on the connection, the STUN
// checks and the nomination, then the application's octets (MSRP, or the TLS under it). This client made the offer: it is
// the controlling agent. The pair is checked, then checked again with USE-CANDIDATE (regular nomination, RFC 6544 §8);
// the peer's own check is answered on the same connection. Nothing is retransmitted: TCP does (RFC 6544 §7.1).
//
// Specifications: RFC 6544, RFC 8445, RFC 8489, RFC 4571, RFC 8839.

/** The credentials both sides gave in SDP (RFC 8839 §5.4). */
data class IceTcpConfig(val localUfrag: String, val localPwd: String, val remoteUfrag: String, val remotePwd: String)

/**
 * [socket] under ICE: [check] first; then its streams carry the application's octets. It is a [Socket] so that a TLS
 * socket can be layered on it; it has no SocketImpl of its own (null), so that Android's TLS provider reads and writes
 * these streams and not a file descriptor.
 */
class IceSocket(private val socket: Socket, private val config: IceTcpConfig) : Socket(null as SocketImpl?) {
    private val random = SecureRandom()
    private val tieBreaker = random.nextLong()
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    private var check: ByteArray? = null
    private var nominating = false
    private var checked = false
    /** The pair is selected: this client's nomination was answered. */
    @Volatile var selected = false
        private set

    /** RFC 6544 §7 and §8: the checks and the nomination; an [MsrpError] when they fail or take more than [timeoutMs]. */
    fun check(timeoutMs: Long = CHECK_TIMEOUT_MS) {
        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            sendCheck(false)
            while (!selected) {
                socket.soTimeout = (deadline - System.currentTimeMillis()).coerceAtLeast(1).toInt()
                val frame = frame() ?: throw MsrpError("ICE: the connection was closed during the checks")
                if (!Stun.isStun(frame)) throw MsrpError("ICE: the peer sent data before the nomination")
                stun(frame)
            }
            socket.soTimeout = 0
        } catch (e: SocketTimeoutException) {
            throw MsrpError("ICE: checks without a result")
        } catch (e: MsrpError) {
            throw e
        } catch (e: IOException) {
            throw MsrpError("ICE: ${e.message}")
        }
    }

    private fun sendCheck(nominate: Boolean) {
        val id = ByteArray(12).also(random::nextBytes)
        check = id; nominating = nominate
        // RFC 8445 §7.1.1: the priority of a peer-reflexive candidate; the local preference of an active one (RFC 6544 §4.2).
        val priority = (110L shl 24) or (((6L shl 13) or 8191L) shl 8) or 255L
        val request = StunBuilder(StunClass.REQUEST, id).username("${config.remoteUfrag}:${config.localUfrag}")
            .priority(priority).iceControlling(tieBreaker)
        if (nominate) request.useCandidate()
        write(request.finish(config.remotePwd))
    }

    private fun stun(frame: ByteArray) {
        val message = Stun.decode(frame) ?: throw MsrpError("ICE: malformed STUN message")
        when (message.type) {
            StunClass.REQUEST -> answer(frame, message)
            StunClass.INDICATION -> {}
            StunClass.ERROR -> if (check?.contentEquals(message.transaction) == true) throw MsrpError("ICE check refused: ${message.errorCode}")
            StunClass.SUCCESS -> {
                if (check?.contentEquals(message.transaction) != true) return
                if (!Stun.checkIntegrity(frame, message, config.remotePwd)) throw MsrpError("ICE check answered with other credentials")
                check = null; checked = true
                if (nominating) selected = true else sendCheck(true)
            }
        }
    }

    /** RFC 8445 §7.3: a check of the peer. */
    private fun answer(frame: ByteArray, message: StunMessage) {
        fun refuse(code: Int, reason: String, password: String?): Nothing {
            write(StunBuilder(StunClass.ERROR, message.transaction).error(code, reason).finish(password))
            throw MsrpError("ICE: a check of the peer refused: $code $reason")
        }
        if (message.username != "${config.localUfrag}:${config.remoteUfrag}" || !Stun.checkIntegrity(frame, message, config.localPwd))
            refuse(401, "Unauthorized", null)
        // RFC 8445 §7.3.1.1: only the offerer opens connections here, so the roles cannot be switched.
        if (message.iceControlling != null) refuse(487, "Role Conflict", config.localPwd)
        write(StunBuilder(StunClass.SUCCESS, message.transaction)
            .xorMapped(StunAddress(socket.inetAddress.address, socket.port)).finish(config.localPwd))
    }

    /** RFC 4571 §2. */
    @Synchronized private fun write(payload: ByteArray, at: Int = 0, length: Int = payload.size) {
        val framed = ByteArray(2 + length)
        framed[0] = (length ushr 8).toByte(); framed[1] = length.toByte()
        System.arraycopy(payload, at, framed, 2, length)
        output.write(framed)
        output.flush()
    }

    private fun frame(): ByteArray? {
        val high = input.read()
        if (high < 0) return null
        val low = input.read()
        if (low < 0) return null
        val payload = ByteArray((high shl 8) or low)
        var at = 0
        while (at < payload.size) {
            val n = input.read(payload, at, payload.size - at)
            if (n < 0) return null
            at += n
        }
        return payload
    }

    private val application = object : InputStream() {
        private var frame = ByteArray(0)
        private var at = 0

        override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (at == frame.size) {
                val next = this@IceSocket.frame() ?: return -1
                if (Stun.isStun(next)) { stun(next); continue } // RFC 6544 §10.2
                frame = next; at = 0
            }
            val n = minOf(len, frame.size - at)
            System.arraycopy(frame, at, b, off, n)
            at += n
            return n
        }

        override fun available(): Int = frame.size - at
    }

    private val framed = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        // RFC 6544 §10.1: a frame that would be read as a STUN message is cut before the magic cookie.
        override fun write(b: ByteArray, off: Int, len: Int) {
            var at = off
            while (at < off + len) {
                val n = minOf(FRAME, off + len - at)
                val size = if (Stun.isStun(b.copyOfRange(at, at + minOf(n, STUN_HEADER)))) COOKIE_OFFSET else n
                this@IceSocket.write(b, at, size)
                at += size
            }
        }
    }

    override fun getInputStream(): InputStream = application
    override fun getOutputStream(): OutputStream = framed
    override fun close() = socket.close()
    override fun isConnected() = socket.isConnected
    override fun isClosed() = socket.isClosed
    override fun isBound() = socket.isBound
    override fun isInputShutdown() = socket.isInputShutdown
    override fun isOutputShutdown() = socket.isOutputShutdown
    override fun shutdownInput() = socket.shutdownInput()
    override fun shutdownOutput() = socket.shutdownOutput()
    override fun getInetAddress(): InetAddress? = socket.inetAddress
    override fun getLocalAddress(): InetAddress? = socket.localAddress
    override fun getPort() = socket.port
    override fun getLocalPort() = socket.localPort
    override fun getRemoteSocketAddress(): SocketAddress? = socket.remoteSocketAddress
    override fun getLocalSocketAddress(): SocketAddress? = socket.localSocketAddress
    override fun getSoTimeout() = socket.soTimeout
    override fun setSoTimeout(timeout: Int) { socket.soTimeout = timeout }
    override fun getTcpNoDelay() = socket.tcpNoDelay
    override fun setTcpNoDelay(on: Boolean) { socket.tcpNoDelay = on }
    override fun toString() = "ICE over $socket"

    companion object {
        /** As the server: RFC 8489 §6.2.2 suggests 39.5 s for a transaction over TCP; a communication does not wait that long. */
        const val CHECK_TIMEOUT_MS = 8_000L
        private const val FRAME = 16_384
        private const val STUN_HEADER = 20
        private const val COOKIE_OFFSET = 4
    }
}
