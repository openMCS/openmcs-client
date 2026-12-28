//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openmcx.client.body.Multipart
import org.openmcx.client.documents.UserProfile
import org.openmcx.client.documents.partnerEntry
import org.openmcx.client.documents.partnerProfile
import org.openmcx.client.documents.dataPartnerProfile
import org.openmcx.client.mcdata.McdataInfo
import org.openmcx.client.mcdata.McdataProfile
import org.openmcx.client.documents.videoPartnerProfile
import org.openmcx.client.http.HttpClient
import org.openmcx.client.http.HttpResponse
import org.openmcx.client.idms.FakeIdms
import org.openmcx.client.idms.StoredSession
import org.openmcx.client.idms.Tokens
import org.openmcx.client.mcptt.McpttInfo
import org.openmcx.client.mcptt.McpttService
import org.openmcx.client.mcvideo.McvideoInfo
import org.openmcx.client.mcvideo.McvideoProfile
import org.openmcx.client.media.AmrWb
import org.openmcx.client.media.AudioDevices
import org.openmcx.client.media.AudioSink
import org.openmcx.client.media.AudioSource
import org.openmcx.client.media.SpeechCodecFactory
import org.openmcx.client.media.SpeechDecoder
import org.openmcx.client.media.SpeechEncoder
import org.openmcx.client.sip.SipRequest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Migration to a partner system (TS 24.379 §7A.2, TS 33.180 §5.1.4.2), as the Linux client: the provisioning there, the
 * tokens, the REGISTER for migration before the service authorisation, a refusal, and the deauthorisation notification.
 */
class MigrationTest {
    private val visitor = "sip:visitor.mcptt@b.test"
    private val alice = "sip:alice.mcptt@mcx.test"
    private val videoVisitor = "sip:visitor.mcvideo@b.test"
    private val videoAlice = "sip:alice.mcvideo@mcx.test"

    private val home = Json.parseToJsonElement("""{
        "name": "client-a", "domain": "mcx.test", "client_id": "urn:uuid:1",
        "sip": {"public_user_id": "sip:alice@mcx.test", "private_user_id": "alice", "password": "s", "ims_aka_pcscf": "10.0.0.1",
                "proxy": "sip-core", "proxy_port": 5061, "transport": "TLS", "register_expires": 3600},
        "idms": {"issuer": "https://idms:8443", "client_id": "mcx-lab-client", "redirect_uri": "http://127.0.0.1:8904/callback",
                 "username": "alice", "password": "secret"},
        "cms": "https://cms", "gms": "https://gms", "lms": "https://lms", "http": {"proxy": "https://proxy.mcx.test"},
        "endpoints": {"idms": "10.0.0.2"},
        "mcptt": {"user_id": "$alice", "psi": "sip:mcptt@mcx.test", "groups": ["sip:g@mcx.test"], "profile_index": 3,
                  "answer_mode": "automatic", "session_expires": 1800, "manual_answer_timeout": 20,
                  "subscribe_configuration": false, "subscribe_group_documents": false},
        "mcdata": {"user_id": "sip:alice.mcdata@mcx.test", "psi": "sip:mcdata@mcx.test", "groups": []},
        "mcvideo": {"user_id": "sip:alice.mcvideo@mcx.test", "psi": "sip:mcvideo@mcx.test", "groups": []},
        "recovery": {"first_retry_ms": 200, "last_retry_ms": 400},
        "media": {"port_range": [22000, 22400], "amr_wb_mode": 2},
        "partners": {"b.test": {"sip": {"proxy": "sip.b.test", "proxy_port": 5071, "private_user_id": "visitor", "password": "p"},
                                "lms": null, "endpoints": {"idms.b.test": "10.1.0.2"}}}}""").jsonObject

    private fun tokens(expiresIn: Long = 3600, refresh: String? = "RT") = Tokens(accessToken = "PARTNER", idToken = "ID",
        expiresAt = System.currentTimeMillis() / 1000 + expiresIn, mcpttId = visitor, mcdataId = null, mcvideoId = null,
        sipUri = "sip:visitor@b.test", clientId = null, refreshToken = refresh, nonce = "")

    private fun partner(entry: String = partnerEntry()) = UserProfile.parse(partnerProfile(entry)).migratablePartners.single()
    private fun there(home: JsonObject = this.home) = Migration.configuration(home, partner(), tokens(), 3)

    /** The provisioning of a user who migrates with MCVideo too. */
    private fun thereWithVideo() = Migration.configuration(home, partner(), tokens().copy(mcvideoId = videoVisitor), 3,
        McvideoProfile.parse(videoPartnerProfile()).migratablePartners.single(), 2)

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

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!condition()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out: $what")
            Thread.sleep(20)
        }
    }

    private fun client(cores: MutableList<FakeSipCore>, json: JsonObject = there(), session: Tokens? = tokens(), http: HttpClient = noHttp,
                       idms: HttpClient = noHttp, statusFor: (SipRequest) -> Int? = { null }) =
        McxClient(CoroutineScope(SupervisorJob() + Dispatchers.Default), ClientConfig.parse(json.toString()), http,
            connector = { _, _ -> FakeSipCore(statusFor = statusFor).also { cores += it } }, idmsHttp = idms, session = session).also {
            it.serviceProtection = mapOf("mcptt" to (false to false), "mcdata" to (false to false), "mcvideo" to (false to false))
            it.start()
        }

    private fun info(request: SipRequest) = McpttInfo.parse(Multipart.parse(request.contentType, request.body).first { it.mediaType == McpttInfo.CONTENT_TYPE }.text)
    private fun isMigration(request: SipRequest) = request.method == "REGISTER" && request.body.isNotEmpty()
    private fun videoInfo(request: SipRequest) = Multipart.parse(request.contentType, request.body)
        .firstOrNull { it.mediaType == McvideoInfo.CONTENT_TYPE }?.let { McvideoInfo.parse(it.text) }

    @Test
    fun theProvisioningInThePartnerSystem() {
        val config = ClientConfig.parse(there().toString())
        assertEquals("b.test", config.domain)
        assertEquals("sip:visitor@b.test", config.sip.publicUserId)
        // From `partners.b.test`: no document gives the SIP core's address and the credential.
        assertEquals("sip.b.test" to 5071, config.sip.proxy to config.sip.proxyPort)
        assertEquals("visitor" to "p", config.sip.privateUserId to config.sip.password)
        assertEquals("https://idms.b.test" to "mcx-ue", config.idms.issuer to config.idms.clientId)
        assertNull(config.idms.username)
        assertNull(config.idms.password)
        assertEquals("https://cms.b.test" to "https://gms.b.test", config.cms to config.gms)
        assertNull(config.mcdata)
        assertNull(config.mcvideo)
        val mcptt = config.mcptt!!
        assertEquals(visitor to "sip:mcptt@b.test", mcptt.userId to mcptt.psi)
        assertTrue(mcptt.groups.isEmpty())
        assertEquals("sip:gms@b.test", mcptt.gmsSubscriptionPsi)
        assertEquals(ClientConfig.Migration("b.test", alice, 3, "the MCVideo user profile does not allow it",
            "the MCData user profile does not allow it"), mcptt.migration)
        // Nothing of the user's own system goes along: no password, no other partner, no address override.
        val text = there().toString()
        for (own in listOf("secret", "\"partners\"", "10.0.0.2", "10.0.0.1", "proxy.mcx.test", "https://lms")) assertFalse(own, own in text)
        assertEquals("""{"idms.b.test":"10.1.0.2"}""", there()["endpoints"].toString())
        assertNull(ClientConfig.parse(home.toString()).mcptt!!.migration)
    }

    /** TS 24.281 §7A: MCVideo there too when its user profile names the partner system and the ID token the user's MCVideo ID. */
    @Test
    fun theProvisioningWithMcvideo() {
        val config = ClientConfig.parse(thereWithVideo().toString())
        val video = config.mcvideo!!
        assertEquals(videoVisitor to "sip:mcvideo@b.test", video.userId to video.psi)
        assertTrue(video.groups.isEmpty())
        assertEquals(ClientConfig.Migration("b.test", videoAlice, 2), video.migration)
        assertEquals(ClientConfig.Migration("b.test", alice, 3, withoutMcdata = "the MCData user profile does not allow it"), config.mcptt!!.migration)
        val without = ClientConfig.parse(Migration.configuration(home, partner(), tokens(), 3,
            McvideoProfile.parse(videoPartnerProfile()).migratablePartners.single()).toString())
        assertNull(without.mcvideo)
        assertEquals("no MCVideo ID in the partner system", without.mcptt!!.migration!!.withoutMcvideo)
    }

    @Test
    fun theInfoBodyOfMcvideo() {
        val register = McvideoInfo(accessToken = "PARTNER", requestUri = videoAlice, selectedProfileIndex = 2)
        assertEquals(register, McvideoInfo.parse(register.encode()))
        assertEquals(videoVisitor, McvideoInfo.parse(McvideoInfo(requestUri = videoAlice, forwardingTarget = videoVisitor).encode()).forwardingTarget)
    }

    /** TS 24.281 §7A.2.1: a REGISTER of its own after MCPTT's authorisation, in the same registration, then the PUBLISH. */
    @Test
    fun registerForMcvideoAfterMcptt() = runBlocking {
        val cores = CopyOnWriteArrayList<FakeSipCore>()
        val client = client(cores, thereWithVideo())
        waitFor("ready") { client.status.value.phase == "ready" }
        val sent = cores.single().requests.toList()
        val (mcptt, video) = sent.filter(::isMigration)
        assertEquals(alice, info(mcptt).requestUri)
        assertEquals(McvideoInfo(accessToken = "PARTNER", requestUri = videoAlice, selectedProfileIndex = 2), videoInfo(video))
        assertEquals(mcptt.callId, video.callId)
        val publishes = sent.filter { it.method == "PUBLISH" && it.headers["Event"] == "poc-settings" }
        assertTrue(sent.indexOf(publishes[0]) < sent.indexOf(video) && sent.indexOf(video) < sent.indexOf(publishes[1]))
        assertTrue(client.status.value.mcvideo.authorised)
        assertNull(client.status.value.migrationWithoutMcvideo)
        client.stop()
    }

    /** MCVideo alone refused: the user stays there with MCPTT and is told. */
    @Test
    fun mcvideoRefusedThere() = runBlocking {
        for ((refused, reason) in listOf<Pair<(SipRequest) -> Int?, String>>(
                { r: SipRequest -> if (isMigration(r) && videoInfo(r) != null) 403 else null } to "REGISTER for migration: 403",
                { r: SipRequest -> if (r.method == "PUBLISH" && videoInfo(r) != null) 403 else null } to "service authorization: 403")) {
            val client = client(CopyOnWriteArrayList(), thereWithVideo(), statusFor = refused)
            waitFor("told") { client.status.value.migrationWithoutMcvideo != null }
            assertTrue(client.status.value.migrationWithoutMcvideo, client.status.value.migrationWithoutMcvideo!!.startsWith(reason))
            waitFor("ready") { client.status.value.phase == "ready" }
            assertTrue(client.status.value.mcptt.authorised)
            assertFalse(client.status.value.mcvideo.authorised)
            assertFalse(client.refusal.isCompleted)
            client.stop()
        }
    }

    /** TS 24.281 §7A.2.3: MCVideo's notification ends that service only. */
    @Test
    fun mcvideoDeauthorisedByTheOwnSystem() = runBlocking {
        val cores = CopyOnWriteArrayList<FakeSipCore>()
        val client = client(cores, thereWithVideo())
        waitFor("ready") { client.status.value.phase == "ready" }
        val core = cores.single()
        core.answers.clear()
        fun notice(primary: String) = McvideoInfo(reqType = "migration-service-deauthorization-notification", partnerId = videoVisitor,
            primaryId = primary).encode()
        core.message(McvideoInfo.CONTENT_TYPE, notice("sip:bob.mcvideo@mcx.test"), "sip:mcvideo@b.test")
        assertEquals(403, core.answer().status)
        core.message(McvideoInfo.CONTENT_TYPE, notice(videoAlice), "sip:mcvideo@b.test")
        assertEquals(200, core.answer().status)
        waitFor("MCVideo ended") { !client.status.value.mcvideo.authorised }
        assertTrue(client.status.value.mcvideoMigrationDeauthorised)
        assertTrue(client.status.value.mcptt.authorised)
        assertFalse(client.status.value.loggedOff)
        client.stop()
    }

    private val dataVisitor = "sip:visitor.mcdata@b.test"
    private val dataAlice = "sip:alice.mcdata@mcx.test"
    private fun thereWithData() = Migration.configuration(home, partner(), tokens().copy(mcdataId = dataVisitor), 3,
        data = McdataProfile.parse(dataPartnerProfile()).migratablePartners.single(), dataProfileIndex = 2)
    private fun dataInfo(request: SipRequest) = Multipart.parse(request.contentType, request.body)
        .firstOrNull { it.mediaType == McdataInfo.CONTENT_TYPE }?.let { McdataInfo.parse(it.text) }

    /** TS 24.282 §7A: MCData there too when its user profile names the partner system and the ID token the user's MCData ID. */
    @Test
    fun theProvisioningWithMcdata() {
        val config = ClientConfig.parse(thereWithData().toString())
        val data = config.mcdata!!
        assertEquals(dataVisitor to "sip:mcdata@b.test", data.userId to data.psi)
        assertEquals(ClientConfig.Migration("b.test", dataAlice, 2), data.migration)
        assertNull(config.mcptt!!.migration!!.withoutMcdata)
        assertEquals(listOf("sip:g@b.test"), McdataProfile.parse(dataPartnerProfile(listOf("sip:g@b.test"))).groups)
        val without = ClientConfig.parse(Migration.configuration(home, partner(), tokens(), 3,
            data = McdataProfile.parse(dataPartnerProfile()).migratablePartners.single()).toString())
        assertNull(without.mcdata)
        assertEquals("no MCData ID in the partner system", without.mcptt!!.migration!!.withoutMcdata)
        // The message store there comes from `partners.b.test`, and is left out with the service.
        val sip = Migration.overrides(home, "b.test")
        val store = JsonObject(home + ("partners" to JsonObject(mapOf("b.test" to JsonObject(sip +
            ("mcdata" to JsonObject(mapOf("msgstore" to JsonPrimitive("https://store.b.test")))))))))
        fun stored(id: String?) = ClientConfig.parse(Migration.configuration(store, partner(), tokens().copy(mcdataId = id), 3,
            data = McdataProfile.parse(dataPartnerProfile()).migratablePartners.single()).toString()).mcdata
        assertEquals("https://store.b.test", stored(dataVisitor)!!.msgstore)
        assertNull(stored(null))
        val body = McdataInfo(accessToken = "PARTNER", requestUri = dataAlice, selectedProfileIndex = 2, partnerId = dataVisitor,
            primaryId = dataAlice, forwardingReason = "migrated", forwardingTarget = dataVisitor)
        assertEquals(body, McdataInfo.parse(body.encode()))
    }

    /** TS 24.282 §7A.2.1 and §7A.2.3: a REGISTER of its own, then the PUBLISH; its notification ends MCData only. */
    @Test
    fun mcdataThereAndItsEnd() = runBlocking {
        val cores = CopyOnWriteArrayList<FakeSipCore>()
        val client = client(cores, thereWithData())
        waitFor("ready") { client.status.value.phase == "ready" }
        val core = cores.single()
        val sent = core.requests.toList()
        val register = sent.filter(::isMigration)[1]
        assertEquals(McdataInfo(accessToken = "PARTNER", requestUri = dataAlice, selectedProfileIndex = 2), dataInfo(register))
        assertTrue(sent.indexOf(register) < sent.indexOfFirst { it.method == "PUBLISH" && dataInfo(it) != null })
        assertTrue(client.status.value.mcdata.authorised)
        core.answers.clear()
        fun notice(primary: String) = McdataInfo(requestType = "migration-service-deauthorization-notification", partnerId = dataVisitor,
            primaryId = primary).encode()
        core.message(McdataInfo.CONTENT_TYPE, notice("sip:bob.mcdata@mcx.test"), "sip:mcdata@b.test")
        assertEquals(403, core.answer().status)
        core.message(McdataInfo.CONTENT_TYPE, notice(dataAlice), "sip:mcdata@b.test")
        assertEquals(200, core.answer().status)
        // §24.2.8: a participant of an ad hoc group who has migrated.
        val sds = org.openmcx.client.mcdata.McdataService(client)
        client.handlers.add(sds)
        core.message(McdataInfo.CONTENT_TYPE, McdataInfo(callingGroupId = "sip:adhoc@b.test", primaryId = "sip:bob.mcdata@b.test",
            forwardingReason = "migrated", forwardingTarget = "sip:bob@a.test").encode(), "sip:mcdata@b.test")
        assertEquals(200, core.answer().status)
        assertEquals(listOf(org.openmcx.client.mcdata.McdataRedirection("sip:adhoc@b.test", "sip:bob.mcdata@b.test", "sip:bob@a.test")),
            sds.redirections.value)
        waitFor("MCData ended") { !client.status.value.mcdata.authorised }
        assertTrue(client.status.value.mcdataMigrationDeauthorised && client.status.value.mcptt.authorised)
        client.stop()
    }

    /** MCData alone refused: the user stays there without it and is told. */
    @Test
    fun mcdataRefusedThere() = runBlocking {
        val client = client(CopyOnWriteArrayList(), thereWithData(), statusFor = { r -> if (isMigration(r) && dataInfo(r) != null) 403 else null })
        waitFor("told") { client.status.value.migrationWithoutMcdata != null }
        assertTrue(client.status.value.migrationWithoutMcdata!!.startsWith("REGISTER for migration: 403"))
        waitFor("ready") { client.status.value.phase == "ready" }
        assertTrue(client.status.value.mcptt.authorised && !client.status.value.mcdata.authorised)
        client.stop()
    }

    @Test
    fun theLocalOverrideIsAMergePatch() {
        fun json(text: String) = Json.parseToJsonElement(text).jsonObject
        assertEquals(json("""{"a":{"b":1,"d":4},"e":[3]}"""), Migration.merge(json("""{"a":{"b":1,"c":2},"e":[1,2],"f":5}"""),
            json("""{"a":{"c":null,"d":4},"e":[3],"f":null}""")))
        assertTrue(Migration.overrides(home, "c.test").isEmpty())
        for (bad in listOf("", "..", "a/b", "../x", ".b", "b.")) assertFalse(bad, Migration.validDomain(bad))
        assertTrue(Migration.validDomain("b.test"))
        // The ID token must name the user in the partner system.
        assertThrows(ConfigError::class.java) { Migration.configuration(home, partner(), tokens().copy(mcpttId = null), 3) }
    }

    /** What the app keeps of a stay: read back as written, and only for the user of the profile installed. */
    @Test
    fun theStoredStay() {
        val stay = Migration.Stay(there(), StoredSession.encode(tokens().copy(mcpttId = alice), "https://idms:8443", "mcx-lab-client"), null)
        assertEquals(stay, Migration.Stay.decode(stay.encode()))
        assertEquals("RT", StoredSession.decode(stay.homeSession!!, "https://idms:8443", "mcx-lab-client")!!.refreshToken)
        assertTrue(stay.of(ClientConfig.parse(home.toString())))
        assertFalse(stay.of(ClientConfig.parse(home.toString().replace(alice, "sip:bob.mcptt@mcx.test"))))
        assertThrows(ConfigError::class.java) { Migration.Stay.decode("{}") }
    }

    /** The user profile read in the user's own system decides; the tokens come while the user is still there. */
    @Test
    fun thePartnersTokensBeforeTheLogOff() = runBlocking {
        val own = FakeIdms()
        val other = FakeIdms(issuer = "https://idms.b.test").apply { audience = "\"mcx-ue\"" }
        val profile = object : HttpClient {
            override suspend fun request(method: String, url: String, headers: Map<String, String>, body: ByteArray?) =
                if ("mcptt-user-profile-3" in url) HttpResponse(200, emptyMap(),
                    partnerProfile(partnerEntry()).replace("user-profile-index=\"1\"><Common", "user-profile-index=\"3\"><Common").toByteArray())
                else HttpResponse(404, emptyMap(), ByteArray(0))
        }
        val cores = CopyOnWriteArrayList<FakeSipCore>()
        val client = client(cores, home, session = null, http = profile, idms = own)
        waitFor("authorised") { client.status.value.mcptt.authorised }
        assertEquals(listOf("b.test"), client.status.value.migratableSystems)
        assertNull(client.migration)
        assertFalse(cores.flatMap { it.requests }.any(::isMigration))
        assertEquals("the user profile does not allow migration to c.test",
            assertThrows(IllegalStateException::class.java) { client.migratablePartner("c.test") }.message)
        val target = client.migratablePartner("b.test")
        // Refused by the partner's IdMS: the user stays, registered and authorised.
        other.refuseGrants = "invalid_grant"
        assertEquals("the IdMS refused the token request: HTTP 400 invalid_grant",
            runCatching { client.partnerTokens(target, other) }.exceptionOrNull()?.message)
        assertTrue(client.status.value.mcptt.authorised)
        other.refuseGrants = null
        val got = client.partnerTokens(target, other)
        assertEquals("PARTNER" to visitor, got.accessToken to got.mcpttId)
        assertEquals("https://idms.b.test/token", own.grants.last()["resource"])
        // Without MCVideo and MCData unless their user profiles name the partner system.
        assertTrue(other.grants.last()["scope"]!!.let { "ptt" in it && "data" !in it && "video" !in it })
        client.partnerTokens(target, other, video = true)
        assertTrue(other.grants.last()["scope"]!!.let { "ptt" in it && "data" !in it && "video" in it })
        client.partnerTokens(target, other, data = true)
        assertTrue(other.grants.last()["scope"]!!.let { "ptt" in it && "data" in it && "video" !in it })
        assertFalse(client.status.value.loggedOff)
        client.stop()
    }

    /** §7A.2.1, then §7.2.2: the REGISTER with the token, the primary MCPTT ID and the profile index, then the PUBLISH. */
    @Test
    fun registerForMigrationBeforeTheAuthorisation() = runBlocking {
        val cores = CopyOnWriteArrayList<FakeSipCore>()
        val client = client(cores)
        waitFor("ready") { client.status.value.phase == "ready" }
        val sent = cores.single().requests.toList()
        val register = sent.single(::isMigration)
        val publish = sent.first { it.method == "PUBLISH" && it.headers["Event"] == "poc-settings" }
        assertTrue(sent.indexOf(register) < sent.indexOf(publish))
        assertEquals(sent.first { it.method == "REGISTER" }.callId, register.callId)
        assertEquals(McpttInfo(accessToken = "PARTNER", requestUri = alice, selectedProfileIndex = 3), info(register).copy(extra = emptyMap()))
        assertEquals("PARTNER", info(publish).accessToken)
        assertTrue(client.status.value.mcptt.authorised)
        assertFalse(client.refusal.isCompleted)
        assertThrows(IllegalStateException::class.java) { client.migratablePartner("b.test") }
        client.stop()
    }

    /** The provisioning there names no groups: the group keys asked for and the group selected are the user profile's. */
    @Test
    fun theGroupsOfTheUserProfileThere() {
        val client = client(CopyOnWriteArrayList())
        client.profile = UserProfile.parse(partnerProfile("")).copy(groups = listOf("sip:g1@b.test", "sip:g2@b.test"))
        val service = McpttService(client, codecs, silence)
        assertEquals(listOf("sip:g1@b.test", "sip:g2@b.test"), service.wantedKeyGroups().toList())
        waitFor("the first group selected") { service.services.state.value.selectedGroup == "sip:g1@b.test" }
        client.stop()
    }

    @Test
    fun refusedByThePartnerSystem() = runBlocking {
        for ((what, reason, refused) in listOf(
                Triple("the REGISTER for migration", "registration: 403 Refused", { r: SipRequest -> if (isMigration(r)) 403 else null }),
                Triple("the registration", "registration: 404 Refused", { r: SipRequest -> if (r.method == "REGISTER") 404 else null }),
                Triple("the service authorisation", "service authorization: 403",
                    { r: SipRequest -> if (r.method == "PUBLISH") 403 else null }))) {
            val cores = CopyOnWriteArrayList<FakeSipCore>()
            val client = client(cores, statusFor = refused)
            assertEquals(what, reason, withTimeout(10_000) { client.refusal.await() })
            assertFalse(client.status.value.mcptt.authorised)
            client.stop()
        }
    }

    /** No sign-in in the partner system: a session its IdMS no longer renews ends the stay, no password or browser. */
    @Test
    fun aSessionThePartnerNoLongerRenews() = runBlocking {
        val idms = FakeIdms(issuer = "https://idms.b.test").apply { refresh = 7 }
        val cores = CopyOnWriteArrayList<FakeSipCore>()
        val client = client(cores, session = tokens(expiresIn = 0), idms = idms)
        assertEquals("sign-in: the IdMS refused the refresh token", withTimeout(10_000) { client.refusal.await() })
        client.stop()
        val without = client(cores, session = tokens(expiresIn = 0, refresh = null), idms = idms)
        assertEquals("sign-in: no valid token", withTimeout(10_000) { without.refusal.await() })
        without.stop()
    }

    /** §7A.2.3: 403 when the notification names someone else; else 200 and the log-off. */
    @Test
    fun deauthorisedByTheOwnSystem() = runBlocking {
        val cores = CopyOnWriteArrayList<FakeSipCore>()
        val client = client(cores)
        waitFor("ready") { client.status.value.phase == "ready" }
        val core = cores.single()
        core.answers.clear()
        fun notice(partner: String, primary: String) = McpttInfo(reqType = "migration-service-deauthorization-notification",
            partnerMcpttId = partner, primaryMcpttId = primary).encode()
        core.message(McpttInfo.CONTENT_TYPE, notice(visitor, "sip:bob.mcptt@mcx.test"), "sip:mcptt@b.test")
        assertEquals(403, core.answer().status)
        core.message(McpttInfo.CONTENT_TYPE, notice("sip:other.mcptt@b.test", alice), "sip:mcptt@b.test")
        assertEquals(403, core.answer().status)
        assertFalse(client.status.value.migrationDeauthorised)
        core.message(McpttInfo.CONTENT_TYPE, notice(visitor, alice), "sip:mcptt@b.test")
        assertEquals(200, core.answer().status)
        waitFor("logged off") { client.status.value.loggedOff }
        assertTrue(client.status.value.migrationDeauthorised)
        client.stop()
    }
}
