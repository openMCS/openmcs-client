//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openmcx.client.body.McService
import org.openmcx.client.body.Multipart
import org.openmcx.client.body.PocSettings
import org.openmcx.client.body.ResourceLists
import org.openmcx.client.documents.DocumentSubscriptions
import org.openmcx.client.documents.ServiceCallSettings
import org.openmcx.client.http.HttpClient
import org.openmcx.client.http.HttpResponse
import org.openmcx.client.idms.Tokens
import org.openmcx.client.sip.SipRequest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The user's selection of another user profile (TS 23.280 §10.1.1.1), the partial fetches (TS 24.484 §6.3.8.2.2, TS 24.481
 * §6.3.16.2) and the UE configuration documents, against a fake CMS, GMS and SIP core.
 */
class ConfigurationProceduresTest {
    private val alice = "sip:alice.mcptt@mcx.test"
    private val group = "sip:operations@mcx.test"
    private val cms = ConcurrentHashMap<String, HttpResponse>()
    private val sent = CopyOnWriteArrayList<Triple<String, String, String>>()
    private val http = object : HttpClient {
        override suspend fun request(method: String, url: String, headers: Map<String, String>, body: ByteArray?): HttpResponse {
            sent += Triple(method, url, body?.let { String(it) }.orEmpty())
            return cms["$method $url"] ?: HttpResponse(404, emptyMap(), ByteArray(0))
        }
    }

    private fun ok(text: String, type: String = "application/xml") = HttpResponse(200, mapOf("Content-Type" to listOf(type)), text.toByteArray())
    private fun profileUrl(index: Int) = "GET https://cms/org.3gpp.mcptt.user-profile/users/$alice/mcptt-user-profile-$index.xml"
    private fun profile(index: Int, name: Int = index) = ok("<mcptt-user-profile xmlns=\"urn:3gpp:mcptt:user-profile:1.0\" XUI-URI=\"$alice\" " +
        "user-profile-index=\"$index\"><OnNetwork><MCPTTGroupInfo><entry><uri-entry>sip:group-$name@mcx.test</uri-entry></entry></MCPTTGroupInfo>" +
        "</OnNetwork></mcptt-user-profile>")

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!condition()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out: $what"); Thread.sleep(20) }
    }

    private val cores = CopyOnWriteArrayList<FakeSipCore>()
    private fun start(video: String = "", statusFor: (SipRequest) -> Int? = { null }): McxClient {
        val config = ClientConfig.parse("""{
            "name": "client-a", "domain": "mcx.test", "client_id": "urn:uuid:1",
            "sip": {"public_user_id": "sip:alice@mcx.test", "private_user_id": "alice", "password": "s",
                    "proxy": "sip-core", "proxy_port": 5061, "transport": "TLS", "register_expires": 3600},
            "idms": {"issuer": "https://idms", "client_id": "mcx-client", "redirect_uri": "http://127.0.0.1:8901/callback"},
            "cms": "https://cms", "gms": "https://gms",
            "mcptt": {"user_id": "$alice", "psi": "sip:mcptt@mcx.test", "groups": [], "subscribe_group_documents": false},
            $video
            "media": {"port_range": [22000, 22400], "amr_wb_mode": 2}}""")
        val client = McxClient(CoroutineScope(SupervisorJob() + Dispatchers.Default), config, http, connector = { _, _ -> FakeSipCore(statusFor = statusFor).also { cores += it } })
        client.tokens = Tokens(accessToken = "AT", idToken = "ID", expiresAt = System.currentTimeMillis() / 1000 + 3600, mcpttId = alice,
            mcdataId = null, mcvideoId = null, sipUri = null, clientId = null, refreshToken = "RT", nonce = "n")
        client.serviceProtection = mapOf("mcptt" to (false to false))
        client.start()
        waitFor("the configuration subscription") { client.status.value.configurationSubscription == 200 }
        return client
    }

    private fun subscriptions() = cores[0].requests.filter { it.method == "SUBSCRIBE" && it.headers["Event"] == "xcap-diff" }
    private fun notified(subscribe: SipRequest) = cores[0].notify(subscribe, "xcap-diff", "active;expires=3600", "application/xcap-diff+xml",
        "<xcap-diff xmlns=\"urn:ietf:params:xml:ns:xcap-diff\" xcap-root=\"https://cms/\"/>")
    private fun publishedIndexes() = cores[0].requests.filter { it.method == "PUBLISH" && it.headers["Event"] == "poc-settings" }.map { r ->
        PocSettings.parse(Multipart.parse(r.contentType, r.body).first { it.mediaType == PocSettings.CONTENT_TYPE }.text).single().profileIndex }

    private fun listed(request: SipRequest) = ResourceLists.parse(Multipart.parse(request.contentType, request.body)
        .first { it.mediaType == ResourceLists.CONTENT_TYPE }.text)
    private fun inDialog(request: SipRequest) = request.headers["To"]!!.contains("tag=")

    /**
     * Selected, published and followed by a re-SUBSCRIBE with the modified list (TS 24.484 §6.3.13.2.2 p3); one that
     * cannot be read changes nothing; deleted: the activation's.
     */
    @Test fun anotherUserProfile() = runBlocking {
        cms[profileUrl(1)] = profile(1); cms[profileUrl(2)] = profile(2)
        val client = start()
        assertEquals(listOf(1), publishedIndexes())
        client.selectProfile(McService.MCPTT, 2)
        assertEquals(2, client.profileIndexOf(McService.MCPTT))
        assertEquals(listOf("sip:group-2@mcx.test"), client.profile!!.groups)
        assertEquals(listOf(1, 2), publishedIndexes())
        // §6.3.13.2.2 p3: a re-SUBSCRIBE in the dialog of the subscription (not its end and a new initial SUBSCRIBE), b) 1)
        // the modified list, one relative <entry> per document, the selected profile's; d) the MCPTT ICSI in the Contact.
        val (new, again) = subscriptions()
        assertEquals(2, subscriptions().size)
        assertTrue(inDialog(again) && !inDialog(new))
        assertEquals(new.callId to DocumentSubscriptions.EXPIRES_SECONDS.toString(), again.callId to again.headers["Expires"])
        assertEquals(ResourceLists.CONTENT_TYPE, again.contentType!!.substringBefore(';'))
        val entries = listed(again)
        assertTrue(entries.contains("org.3gpp.mcptt.user-profile/users/$alice/mcptt-user-profile-2.xml"))
        assertTrue(entries.none { it.contains("mcptt-user-profile-1") || it.startsWith("/") || it.contains("://") })
        assertTrue(again.headers["Contact"]!!.contains("g.3gpp.icsi-ref"))

        cms[profileUrl(4)] = profile(5)
        for (index in listOf(3, 4)) assertTrue(runCatching { client.selectProfile(McService.MCPTT, index) }.isFailure)
        assertEquals(2, client.profileIndexOf(McService.MCPTT))
        assertEquals(listOf("sip:group-2@mcx.test"), client.profile!!.groups)

        cms.remove(profileUrl(2))
        notified(new)
        waitFor("the profile of the activation") { client.profile?.groups == listOf("sip:group-1@mcx.test") && publishedIndexes().last() == 1 }
        assertEquals(1, client.profileIndexOf(McService.MCPTT))
        client.stop()
    }

    /**
     * RFC 6665 §4.1.2.2: a re-SUBSCRIBE answered 481 (the subscription terminated) leaves a new initial SUBSCRIBE that
     * names the modified list; any other refusal ends the old subscription (Expires 0) before the new one.
     */
    @Test fun refusedResubscription() = runBlocking {
        cms[profileUrl(1)] = profile(1); cms[profileUrl(2)] = profile(2)
        val refusals = java.util.concurrent.ConcurrentLinkedQueue(listOf(481, 500))
        val client = start(statusFor = { r ->
            if (r.method == "SUBSCRIBE" && r.headers["Event"] == "xcap-diff" && inDialog(r) && r.headers["Expires"] != "0") refusals.poll() else null
        })
        client.selectProfile(McService.MCPTT, 2)
        val (first, refused, second) = subscriptions()
        assertTrue(inDialog(refused) && refused.callId == first.callId)
        assertTrue(!inDialog(second) && second.callId != first.callId && listed(second).any { it.endsWith("mcptt-user-profile-2.xml") })
        assertEquals(3, subscriptions().size)
        client.selectProfile(McService.MCPTT, 1)
        val (again, end, third) = subscriptions().drop(3)
        assertEquals(listOf(second.callId, second.callId), listOf(again.callId, end.callId))
        assertEquals("0", end.headers["Expires"])
        assertTrue(!inDialog(third) && listed(third).any { it.endsWith("mcptt-user-profile-1.xml") })
        assertEquals(200, client.status.value.configurationSubscription)
        client.stop()
    }

    @Test fun partialFetches() = runBlocking {
        val client = start()
        val document = "https://cms/org.3gpp.mcptt.ue-config/users/$alice/urn:uuid:1/~~/"
        cms["GET ${document}mcptt-UE-configuration%2Fcommon"] = ok("<common/>", "application/xcap-el+xml")
        cms["GET ${document}mcptt-UE-configuration%2F%40domain"] = ok("mcx.test", "application/xcap-att+xml")
        assertEquals(ConfigurationProcedures.Node(200, "element", "<common/>"), client.configuration.fetchNode("ue-config", "mcptt-UE-configuration/common"))
        assertEquals(ConfigurationProcedures.Node(200, "attribute", "mcx.test"), client.configuration.fetchNode("ue-config", "mcptt-UE-configuration/@domain"))
        assertEquals(404, client.configuration.fetchNode("ue-init-config", "x").status)
        assertTrue(sent.last().second.startsWith("https://cms/org.3gpp.mcptt.ue-init-config/users/sip:urn:uuid:1/urn:uuid:1/~~/"))
        // Unknown, and of services this client does not have.
        for (name in listOf("nothing", "mcptt-profile", "mcdata-profile", "mcvideo-ue-config"))
            assertTrue(name, runCatching { client.configuration.fetchNode(name, "x") }.exceptionOrNull() is IllegalArgumentException)

        val url = "https://gms/org.openmobilealliance.groups/global/byGroupID/$group"
        cms["POST $url"] = ok("<group xmlns=\"urn:oma:xml:poc:list-service\"><list-service uri=\"$group\"/></group>", "application/vnd.oma.poc.groups+xml")
        assertEquals(group, client.fetchGroupWithoutMembers(group)!!.uri)
        assertTrue(sent.last().third.contains("<get-excluding-memberlist/>"))
        assertNotNull(client.groupDocuments[group])
        client.stop()
    }

    /** Read at the NOTIFY; another service's document or an unreadable one changes nothing. */
    @Test fun theUeConfigurationOfAnotherServiceIsNotTaken() = runBlocking {
        val client = start(""""mcvideo": {"user_id": "sip:alice.mcvideo@mcx.test", "psi": "sip:mcvideo@mcx.test", "groups": [],
            "transmission_timers": {"t101": 1500}},""")
        val url = "GET https://cms/org.3gpp.mcvideo.ue-config/users/sip:alice.mcvideo@mcx.test/urn:uuid:1"
        fun document(service: String, ns: String) = ok("<$service-UE-configuration xmlns=\"$ns\"/>")
        cms[url] = document("mcdata", "urn:3gpp:mcdata:mcdataUEConfig:1.0")
        val subscribe = subscriptions().single()
        notified(subscribe)
        waitFor("read") { client.configuration.readings["mcvideo"] != null }
        assertEquals(false to emptySet<String>(), client.configuration.readings["mcvideo"]!!.valid to client.configuration.services.keys)
        cms[url] = document("mcvideo", "urn:3gpp:mcvideo:mcvideoUEConfig:1.0")
        notified(subscribe)
        waitFor("taken") { "mcvideo" in client.configuration.services }
        // TS 24.581 §11.1.1: the provisioned timer stays, the others are the document's; 0 is not used.
        client.configuration.calls = mapOf("mcvideo" to ServiceCallSettings(transmissionTimers = mapOf("t100" to 2000, "t101" to 3000, "t102" to 0)))
        val timers = client.configuration.transmissionTimers()
        assertEquals(listOf(2000L, 1500L, 1000L), listOf(timers.t100Ms, timers.t101Ms, timers.t102Ms))
        client.stop()
    }
}
