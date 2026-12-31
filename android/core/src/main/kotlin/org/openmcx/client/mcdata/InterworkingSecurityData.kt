//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.mcdata

import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.openmcx.client.body.Multipart
import org.openmcx.client.body.Part
import org.openmcx.client.body.ResourceLists
import org.openmcx.client.client.Icsi
import org.openmcx.client.client.McxClient
import org.openmcx.client.client.ProcedureResult
import org.openmcx.client.client.ServiceHandler
import org.openmcx.client.sip.NameAddr
import org.openmcx.client.sip.ServerTransaction
import org.openmcx.client.sip.SipRequest

/** The External network type (TS 29.582 clause 17.2.2). */
enum class ExternalNetwork(val code: Int) { P25(1), TETRA(2) }

/**
 * An Interworking Security Data message (TS 29.582 clause 17.2.1, table 17.2.1-1): the opaque LMR security payload an
 * LMR-aware client exchanges with an interworking function (TS 23.283 clause 10.12.1.1, the Non-3GPP security message;
 * TS 100 392-19-1 clause 13.4.3 for TETRA key management).
 */
class InterworkingSecurityData(val network: ExternalNetwork?, val payload: ByteArray) {
    fun encode(): ByteArray {
        if (payload.size + 1 > 0xffff) throw McdataCodecError("Interworking Security Data payload too long")
        return ByteBuffer.allocate(1 + (if (network == null) 0 else 1) + 4 + payload.size).apply {
            put(TYPE.toByte())
            network?.let { put(it.code.toByte()) }
            put(PAYLOAD_IEI.toByte()); putShort((payload.size + 1).toShort()); put(PayloadType.BINARY.toByte()); put(payload)
        }.array()
    }

    companion object {
        const val CONTENT_TYPE = "application/vnd.3gpp.interworking-data"
        private const val TYPE = 0x01
        private const val PAYLOAD_IEI = 0x78

        /** A reserved network type, or a Payload other than one BINARY, is invalid (clauses 17.2.1, 17.2.2). */
        fun decode(bytes: ByteArray): InterworkingSecurityData {
            fun octet(at: Int) = bytes.getOrNull(at)?.toInt()?.and(0xff) ?: throw McdataCodecError("truncated Interworking Security Data")
            if (octet(0) != TYPE) throw McdataCodecError("not Interworking Security Data")
            val network = if (octet(1) == PAYLOAD_IEI) null
                else ExternalNetwork.entries.firstOrNull { it.code == octet(1) } ?: throw McdataCodecError("reserved external network type")
            val at = if (network == null) 1 else 2
            if (octet(at) != PAYLOAD_IEI) throw McdataCodecError("Interworking Security Data without its Payload")
            val length = octet(at + 1) shl 8 or octet(at + 2)
            if (length < 1 || bytes.size != at + 3 + length) throw McdataCodecError("wrong Interworking Security Data Payload length")
            if (octet(at + 3) != PayloadType.BINARY) throw McdataCodecError("Interworking Security Data payload not BINARY")
            return InterworkingSecurityData(network, bytes.copyOfRange(at + 4, bytes.size))
        }
    }
}

/** A received Interworking Security Data message: its sender, external network and opaque payload. */
data class ReceivedSecurityData(val from: String?, val network: ExternalNetwork?, val payload: List<Byte>)

/** The MCData client's Interworking Security Data procedures (TS 29.582 clauses 17.3.1 and 17.3.2), as the Linux client's. */
class SecurityDataService(private val user: String, private val psi: String, private val event: (String) -> Unit = {}) : ServiceHandler {
    private val _received = MutableStateFlow<List<ReceivedSecurityData>>(emptyList())
    val received: StateFlow<List<ReceivedSecurityData>> = _received

    /**
     * Clause 17.3.1: the MESSAGE to the participating MCData function (step 5) with the MCData feature tag and ICSI (steps
     * 2 to 4), the resource-lists naming [target] (step 6) and the interworking-data body (step 7). Step 8: no security
     * context with the interworking function is set up here.
     */
    suspend fun send(client: McxClient, target: String, message: InterworkingSecurityData): ProcedureResult {
        if (!client.status.value.mcdata.authorised) throw IllegalStateException("MCData not authorised")
        val request = client.ua.newRequest("MESSAGE", psi, NameAddr(psi))
        val (type, body) = parts(client.config.clientId, target, message)
        request.headers.add("Accept-Contact", "*;+g.3gpp.mcdata;require;explicit")
            .add("Accept-Contact", "*;+g.3gpp.icsi-ref=\"${Icsi.encoded(Icsi.MCDATA)}\";require;explicit")
            .add("P-Preferred-Service", Icsi.MCDATA)
            .add("Content-Type", type)
        val response = client.ua.send(SipRequest(request.method, request.uri, request.headers, body))
        event("mcdata security data: ${message.payload.size} octets to $target answered ${response.status}")
        return ProcedureResult("security data to $target", response.status, response.headers["Warning"])
    }

    internal fun parts(clientId: String, target: String, message: InterworkingSecurityData) = Multipart.encode(listOf(
        Part(McdataInfo.CONTENT_TYPE, McdataInfo(clientId = clientId).encode().toByteArray()),
        Part(ResourceLists.CONTENT_TYPE, ResourceLists.encode(listOf(target)).toByteArray()),
        Part(InterworkingSecurityData.CONTENT_TYPE, message.encode())))

    /**
     * Clause 17.3.2: the answer to a MESSAGE carrying [contentType] / [body]; null when it holds no interworking-data
     * body. The payload is kept for the user of the LMR security, up to [KEPT]: then steps 1 and 2 (no resources: 480).
     */
    fun received(contentType: String?, body: ByteArray): Int? {
        val parts = runCatching { Multipart.parse(contentType, body) }.getOrNull() ?: return null
        val data = parts.firstOrNull { it.mediaType == InterworkingSecurityData.CONTENT_TYPE } ?: return null
        val (info, message) = try {
            McdataInfo.parse((parts.firstOrNull { it.mediaType == McdataInfo.CONTENT_TYPE } ?: throw McdataCodecError("no mcdata-info")).text) to
                InterworkingSecurityData.decode(data.content)
        } catch (e: Exception) { event("mcdata security data: not read: ${e.message}"); return 400 }
        if (info.requestUri != user) { event("mcdata security data: for ${info.requestUri}, refused"); return 403 }
        if (_received.value.size >= KEPT) return 480
        _received.update { it + ReceivedSecurityData(info.callingUserId, message.network, message.payload.toList()) }
        event("mcdata security data: ${message.payload.size} octets from ${info.callingUserId}")
        return 200
    }

    override suspend fun handle(tx: ServerTransaction): Boolean {
        if (tx.request.method != "MESSAGE") return false
        tx.respond(received(tx.request.contentType, tx.request.body) ?: return false)
        return true
    }

    companion object { const val KEPT = 64 }
}
