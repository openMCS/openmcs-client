//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openmcx.client.body.Affiliation
import org.openmcx.client.body.Multipart
import org.openmcx.client.body.Part
import org.openmcx.client.body.ResourceLists
import org.openmcx.client.http.HttpClient
import org.openmcx.client.http.HttpResponse
import org.openmcx.client.idms.Tokens
import org.openmcx.client.media.AmrWb
import org.openmcx.client.media.AudioDevices
import org.openmcx.client.media.AudioSink
import org.openmcx.client.media.AudioSource
import org.openmcx.client.media.SpeechCodecFactory
import org.openmcx.client.media.SpeechDecoder
import org.openmcx.client.media.SpeechEncoder
import org.openmcx.client.mcptt.AhMea
import org.openmcx.client.mcptt.CallError
import org.openmcx.client.mcptt.CallType
import org.openmcx.client.mcptt.LocalMedia
import org.openmcx.client.mcptt.ForwardingEntry
import org.openmcx.client.mcptt.ForwardingLists
import org.openmcx.client.mcptt.McpttInfo
import org.openmcx.client.mcptt.Mea
import org.openmcx.client.mcptt.Mig
import org.openmcx.client.mcptt.McpttSdp
import org.openmcx.client.mcptt.McpttService
import org.openmcx.client.mcptt.Commencement
import org.openmcx.client.mcptt.PrivateServiceRules
import org.openmcx.client.alert.EmergencyAlerts
import org.openmcx.client.location.LocationService
import java.time.Instant
import org.openmcx.client.sip.Headers
import org.openmcx.client.sip.SipRequest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The MCPTT call services of phase 3 on the wire of a fake SIP core (TS 24.379 V19.7.0): ambient listening (§11.1.6),
 * call-back (§11.1.5), remotely initiated private and group calls (§11.1.7, §10.1.5), transfer (§11.1.8), forwarding
 * (§11.1.9), and the emergency and imminent peril notification without an alert (§12.1.1.3).
 */
class SessionRecoveryTest {
    private val alice = "sip:alice.mcptt@mcx.test"
    private val bob = "sip:bob.mcptt@mcx.test"
    private val carol = "sip:client-c.mcptt@mcx.test"
    private val group = "sip:operations@mcx.test"
    private val psi = "sip:mcptt@mcx.test"

    private fun config(floorPriority: String = "", groups: List<String> = emptyList()) = ClientConfig.parse("""{
        "name": "client-a", "domain": "mcx.test", "client_id": "urn:uuid:1",
        "sip": {"public_user_id": "sip:alice@mcx.test", "private_user_id": "alice", "password": "s",
                "proxy": "sip-core", "proxy_port": 5061, "transport": "TLS", "register_expires": 3600},
        "idms": {"issuer": "https://idms", "client_id": "mcx-client", "redirect_uri": "http://127.0.0.1:8903/callback"},
        "cms": "https://cms", "gms": "https://gms",
        "mcptt": {"user_id": "$alice", "psi": "$psi", "groups": [${groups.joinToString { "\"$it\"" }}], "answer_mode": "automatic",
                  "session_expires": 1800, "manual_answer_timeout": 20, "subscribe_configuration": false,
                  "subscribe_group_documents": false $floorPriority},
        "media": {"port_range": [21000, 21400], "amr_wb_mode": 2}}""")

    private val noHttp = object : HttpClient {
        override suspend fun request(method: String, url: String, headers: Map<String, String>, body: ByteArray?) =
            HttpResponse(404, emptyMap(), ByteArray(0))
    }
    private val silence = object : AudioDevices {
        override fun source(duplex: Boolean) = object : AudioSource { override fun read(frame: ShortArray): Boolean { Thread.sleep(20); frame.fill(0); return true }; override fun close() {} }
        override fun sink() = object : AudioSink { override fun write(frame: ShortArray) {}; override fun close() {} }
    }
    private val codecs = object : SpeechCodecFactory {
        override fun encoder(mode: Int) = object : SpeechEncoder {
            override fun encode(pcm: ShortArray) = AmrWb.Frame(2, true, ByteArray((AmrWb.frameBits(2) + 7) / 8))
            override fun close() {}
        }
        override fun decoder() = object : SpeechDecoder { override fun decode(frame: AmrWb.Frame?) = ShortArray(AmrWb.FRAME_SAMPLES); override fun close() {} }
    }

    private fun tokens() = Tokens(accessToken = "AT", idToken = "ID", expiresAt = System.currentTimeMillis() / 1000 + 3600,
        mcpttId = alice, mcdataId = null, mcvideoId = null, sipUri = null, clientId = null, refreshToken = "RT", nonce = "n")

    private fun waitFor(what: String, seconds: Int = 10, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (!condition()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out: $what")
            Thread.sleep(50)
        }
    }

    /** The server's SDP: an answer to the client's offer in [request], or an offer ([floor] false: no floor control). */
    private fun serverSdp(request: SipRequest? = null, floor: Boolean = true, priority: Int? = null): String {
        val server = LocalMedia("127.0.0.1", 4002, 5002, 777, floorControl = floor)
        if (request == null) return McpttSdp.offer(server)
        val offer = McpttSdp.remote(part(request, "application/sdp")!!)
        return McpttSdp.answer(if (priority != null) offer.copy(floorPriority = priority) else offer, server)
    }

    private class Lab(val client: McxClient, val service: McpttService, val core: FakeSipCore)

    private fun start(floorPriority: String = "", status: (SipRequest) -> Int? = { null },
                      headers: (SipRequest) -> List<Pair<String, String>> = { emptyList() },
                      answer: (SipRequest) -> Pair<String, ByteArray>? = { null }, hold: (SipRequest) -> Boolean = { false },
                      http: HttpClient = noHttp, groups: List<String> = emptyList(),
                      afterOk: (SipRequest, FakeSipCore) -> Unit = { _, _ -> }): Lab {
        val cores = CopyOnWriteArrayList<FakeSipCore>()
        val client = McxClient(CoroutineScope(SupervisorJob() + Dispatchers.Default), config(floorPriority, groups), http,
            connector = { _, _ -> FakeSipCore(statusFor = status, holdFor = hold, bodyFor = answer, afterOk = afterOk, headersFor = { r -> headers(r) +
                // The MCPTT session identity in the 200 (OK)'s Contact (§17.2.5.1.1).
                (if (r.method == "INVITE" && r.to.tag == null) listOf("Contact" to "<sip:mcptt@127.0.0.1:5061;transport=tls;isfocus>") else emptyList()) }).also { cores += it } })
        client.tokens = tokens()
        client.serviceProtection = mapOf("mcptt" to (false to false))
        val service = McpttService(client, codecs, silence)
        client.handlers += service
        client.start()
        waitFor("ready") { client.status.value.phase == "ready" }
        return Lab(client, service, cores.last())
    }

    /** A 200 (OK) to an INVITE: the SDP answer and the mcptt-info [info]. */
    private fun ok(request: SipRequest, info: McpttInfo, priority: Int? = null): Pair<String, ByteArray>? {
        if (request.method != "INVITE") return null
        return Multipart.encode(listOf(Part("application/sdp", serverSdp(request, priority = priority).toByteArray()),
            Part(McpttInfo.CONTENT_TYPE, info.encode().toByteArray())))
    }

    private fun parts(request: SipRequest) = Multipart.parse(request.contentType, request.body)
    private fun info(request: SipRequest) = McpttInfo.parse(parts(request).first { it.mediaType == McpttInfo.CONTENT_TYPE }.text)
    private fun part(request: SipRequest, type: String) = parts(request).firstOrNull { it.mediaType == type }?.text

    private var cseq = 1

    /** A request from the core to the client: an initial INVITE (no [toTag]) or one in the dialog of [callId]. */
    private fun fromCore(core: FakeSipCore, method: String, callId: String, body: Pair<String, ByteArray>?,
                         extra: List<Pair<String, String>> = emptyList(), toTag: String? = null, branch: String = "z9hG4bKc${cseq}") {
        val headers = Headers().add("Via", "SIP/2.0/TLS 127.0.0.1:5061;branch=$branch").add("Max-Forwards", "70")
            .add("From", "<$psi>;tag=srv").add("To", "<sip:alice@mcx.test>" + (toTag?.let { ";tag=$it" } ?: ""))
            .add("Call-ID", callId).add("CSeq", "${cseq++} $method").add("Contact", "<sip:mcptt@127.0.0.1:5061;transport=tls;isfocus>")
            .add("P-Asserted-Identity", "<$psi>")
        extra.forEach { (n, v) -> headers.add(n, v) }
        if (body != null) headers.add("Content-Type", body.first)
        core.send(SipRequest(method, core.contact(), headers, body?.second ?: ByteArray(0)))
    }


    private fun messages(lab: Lab) = lab.core.requests.filter { it.method == "MESSAGE" }

    /** A service MESSAGE from the server (the PSI), as it passes requests and responses on: the info only. */
    private fun fromServer(lab: Lab, info: McpttInfo) {
        lab.core.message(McpttInfo.CONTENT_TYPE, info.copy(requestUri = alice).encode(), from = psi)
        assertEquals(200, lab.core.answer().status)
    }

    /** An incoming private (or ambient listening) INVITE from the server, with the server's offer. */
    private fun invite(lab: Lab, callId: String, info: McpttInfo, headers: List<Pair<String, String>>, direction: String = "sendrecv") {
        val offer = McpttSdp.offer(LocalMedia("127.0.0.1", 4002, 5002, 777, direction = direction))
        val body = Multipart.encode(listOf(Part("application/sdp", offer.toByteArray()), Part(McpttInfo.CONTENT_TYPE, info.encode().toByteArray())))
        fromCore(lab.core, "INVITE", callId, body, headers + listOf("Session-Expires" to "90", "Supported" to "timer"))
    }
    private fun affiliationCore(affiliating: () -> Boolean): (SipRequest, FakeSipCore) -> Unit = { r, core ->
        val presence = r.headers["Event"]?.substringBefore(';')?.trim() == "presence"
        if (presence && (r.method == "SUBSCRIBE" && r.headers["Expires"] != "0" || r.method == "PUBLISH")) {
            val subscribe = core.requests.last { it.method == "SUBSCRIBE" && it.headers["Event"]?.startsWith("presence") == true }
            val status = if (r.method == "PUBLISH" && affiliating()) "<mcpttPI10:affiliation group=\"$group\" status=\"affiliated\"/>" else ""
            core.notify(subscribe, "presence", "active;expires=3600", Affiliation.CONTENT_TYPE, """<?xml version="1.0"?><presence
                xmlns="${Affiliation.PIDF}" xmlns:mcpttPI10="urn:3gpp:ns:mcpttPresInfo:1.0" entity="$alice"><tuple id="urn:uuid:1"><status>$status</status></tuple></presence>""")
        }
    }

    private val idmsAnswers = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile private var refuseRefresh = false
    private val tokenHttp = object : HttpClient {
        override suspend fun request(method: String, url: String, headers: Map<String, String>, body: ByteArray?): HttpResponse {
            fun j(s: String) = HttpResponse(200, emptyMap(), s.toByteArray())
            if (url.contains(".well-known")) return j("""{"issuer":"https://idms","authorization_endpoint":"https://idms/auth","token_endpoint":"https://idms/token","jwks_uri":"https://idms/jwks"}""")
            if (url == "https://idms/token") {
                idmsAnswers += String(body!!)
                if (refuseRefresh) return HttpResponse(400, emptyMap(), """{"error":"invalid_grant"}""".toByteArray())
                return j("""{"access_token":"AT2","token_type":"Bearer","expires_in":3600,"refresh_token":"RT2"}""")
            }
            return HttpResponse(404, emptyMap(), ByteArray(0))
        }
    }

    private class MemoryStore(@Volatile var text: String? = null) : org.openmcx.client.idms.SessionStore {
        override fun load() = text
        override fun save(text: String) { this.text = text }
        override fun clear() { text = null }
    }

    /** A 412 to the renewal of the service authorisation (the server lost it): subscribed and affiliated again, then ready. */
    @Test
    fun affiliatesAgainAfterTheServerLostTheAuthorisation() = runBlocking {
        val lab = start(groups = listOf(group), http = tokenHttp, afterOk = affiliationCore { true },
            status = { r -> if (r.method == "PUBLISH" && r.headers["Event"] == "poc-settings" && r.headers["SIP-If-Match"] != null) 412 else null })
        waitFor("affiliated") { lab.client.status.value.mcptt.affiliations[group] == "affiliated" }
        fun n(m: String, e: String) = lab.core.requests.count { it.method == m && it.headers["Event"]?.startsWith(e) == true }
        val publishes = n("PUBLISH", "presence"); val subscribes = n("SUBSCRIBE", "presence")
        lab.client.refreshNow("token")
        assertEquals("ready", lab.client.status.value.phase)
        assertEquals(publishes + 1, n("PUBLISH", "presence"))
        assertEquals(subscribes + 1, n("SUBSCRIBE", "presence"))
        assertEquals("affiliated", lab.client.status.value.mcptt.affiliations[group])
        // The new publication, not the lost one's entity-tag.
        assertNull(lab.core.requests.last { it.method == "PUBLISH" && it.headers["Event"] == "presence" }.headers["SIP-If-Match"])
        lab.client.stop()
    }

    /** The server ends the affiliation status subscription: the client subscribes and affiliates again by itself. */
    @Test
    fun affiliatesAgainAfterTheSubscriptionEnded() = runBlocking {
        val lab = start(groups = listOf(group), http = tokenHttp, afterOk = affiliationCore { true })
        waitFor("affiliated") { lab.client.status.value.mcptt.affiliations[group] == "affiliated" }
        fun subscribes() = lab.core.requests.filter { it.method == "SUBSCRIBE" && it.headers["Event"]?.startsWith("presence") == true }
        val before = subscribes().size
        lab.core.notify(subscribes().first(), "presence", "terminated;reason=timeout", null, null)
        waitFor("not affiliated") { lab.client.status.value.mcptt.affiliations.isEmpty() }
        waitFor("affiliated again") { subscribes().size == before + 1 && lab.client.status.value.mcptt.affiliations[group] == "affiliated" }
        waitFor("ready") { lab.client.status.value.phase == "ready" }
        lab.client.stop()
    }

    /** PTT pressed right after the call is up is never lost. */
    @Test
    fun pressRightAfterTheSetupRequestsTheFloor() = runBlocking {
        val lab = start(groups = listOf(group), afterOk = affiliationCore { true },
            answer = { r -> ok(r, McpttInfo(sessionType = "prearranged", callingGroupId = group)) })
        waitFor("affiliated") { lab.client.status.value.mcptt.affiliations[group] == "affiliated" }
        repeat(200) {
            val call = lab.service.groupCall(group)
            assertTrue("press $it: ${call.state} ${call.releaseReason}", lab.service.pttPress(call))
            assertEquals("call $it: ${call.releaseReason}", "established", call.state)
            try { lab.service.hangup(call) } catch (e: Exception) { throw AssertionError("call $it: ${call.state} ${call.releaseReason}", e) }
        }
        lab.client.stop()
    }

    /** PTT pressed during the setup: the floor is requested once the call is up, if PTT is still held. */
    @Test
    fun pressDuringTheSetupWaitsForTheFloorControl() = runBlocking {
        var hold = false
        val lab = start(groups = listOf(group), afterOk = affiliationCore { true }, hold = { r -> hold && r.method == "INVITE" },
            answer = { r -> ok(r, McpttInfo(sessionType = "prearranged", callingGroupId = group)) })
        waitFor("affiliated") { lab.client.status.value.mcptt.affiliations[group] == "affiliated" }
        hold = true
        val scope = CoroutineScope(Dispatchers.Default)
        for (released in listOf(false, true)) {
            val invites = lab.core.requests.count { it.method == "INVITE" }
            val placing = scope.async { lab.service.groupCall(group) }
            waitFor("calling") { lab.service.active?.media != null && lab.core.requests.count { it.method == "INVITE" } == invites + 1 }
            val press = scope.async { lab.service.pttPress() }
            Thread.sleep(100)
            if (released) { lab.service.pttRelease(); assertFalse(press.await()) } else assertFalse(press.isCompleted)
            lab.core.releaseHeld()
            val call = placing.await()
            if (!released) assertTrue(press.await())
            Thread.sleep(100)
            assertEquals(if (released) org.openmcx.client.mcptt.FloorState.NO_PERMISSION else org.openmcx.client.mcptt.FloorState.PENDING_REQUEST,
                call.media!!.floor.state.value)
            lab.service.hangup()
        }
        lab.client.stop()
    }

    /** A Floor Taken whose Floor Ack cannot be sent still names the talker. */
    @Test
    fun floorMessageHandledWhenItsAckCannotBeSent() = runBlocking {
        val floor = org.openmcx.client.mcptt.FloorParticipant(CoroutineScope(Dispatchers.Default), 1,
            { throw java.io.IOException("ENETUNREACH") }, object : org.openmcx.client.mcptt.FloorListener {})
        floor.start()
        floor.receive(org.openmcx.client.mcptt.FloorMessage(org.openmcx.client.mcptt.FloorType.TAKEN, 1, true,
            listOf(org.openmcx.client.mcptt.FloorField.SSRC to byteArrayOf(0, 0, 0, 77, 0, 0))))
        assertEquals(77L, floor.currentMediaSsrc)
    }

    private fun browserClient(store: org.openmcx.client.idms.SessionStore?, open: (String) -> Unit) =
        McxClient(CoroutineScope(SupervisorJob() + Dispatchers.Default), config(), tokenHttp, connector = { _, _ -> FakeSipCore() },
            browser = BrowserLauncher { open(it) }, sessions = store)

    /** A failed sign-in in the browser waits for the user, on the same registration: the page is not opened again by itself. */
    @Test
    fun failedBrowserSignInWaitsForTheUser() = runBlocking {
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val client = browserClient(null) { url ->
            opened.incrementAndGet()
            val state = url.substringAfter("&state=").substringBefore('&')
            Thread { runCatching { java.net.Socket("127.0.0.1", java.net.URI(config().idms.redirectUri).port).use {
                it.getOutputStream().write("GET /callback?error=access_denied&state=$state HTTP/1.1\r\n\r\n".toByteArray()); it.getInputStream().readBytes() } } }.start()
        }
        client.start()
        waitFor("sign-in needed") { client.status.value.signedOut != null }
        assertTrue(client.status.value.signedOut!!, "access_denied" in client.status.value.signedOut!!)
        Thread.sleep(4_000)
        assertEquals(1, opened.get())
        assertTrue(client.status.value.registered)
        client.signIn()
        waitFor("opened again") { opened.get() == 2 }
        client.stop()
    }

    private fun stored() = org.openmcx.client.idms.StoredSession.encode(org.openmcx.client.idms.Tokens("AT1", "", 1, null, null, null, null, null, "RT1", "n"),
        config().idms.issuer, config().idms.clientId)

    /** After a restart the stored refresh token signs the user in; the browser stays closed, and the new refresh token is stored. */
    @Test
    fun storedSignInNeedsNoBrowser() = runBlocking {
        val store = MemoryStore(stored())
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val client = browserClient(store) { opened.incrementAndGet() }
        client.start()
        waitFor("signed in") { client.status.value.tokenRefreshes == 1 }
        assertTrue(idmsAnswers.single(), "refresh_token=RT1" in idmsAnswers.single())
        assertEquals(0, opened.get())
        assertTrue(store.text!!, "RT2" in store.text!! && "AT2" !in store.text!!)
        client.stop()
    }

    /** A stored refresh token that IdMS refuses is deleted, and the user is asked to sign in. */
    @Test
    fun refusedStoredSignInIsDeleted() = runBlocking {
        refuseRefresh = true
        val store = MemoryStore(stored())
        val client = browserClient(store) { }
        client.start()
        waitFor("signed out") { client.status.value.signedOut != null }
        assertNull(store.text)
        client.stop()
    }

    @Test
    fun storedSignInOfAnotherIdmsIsNotUsed() {
        assertNull(org.openmcx.client.idms.StoredSession.decode(stored()!!, "https://other", config().idms.clientId))
        val back = org.openmcx.client.idms.StoredSession.decode(stored()!!, config().idms.issuer, config().idms.clientId)!!
        assertEquals("RT1", back.refreshToken); assertEquals("", back.accessToken); assertEquals(0L, back.expiresAt)
    }
}
