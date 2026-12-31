//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.client

import org.openmcx.client.sip.ImsAkaConfig
import org.openmcx.client.sip.ImsAkaPlatform
import org.openmcx.client.sip.ImsAkaRegistrar
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import org.openmcx.client.body.Affiliation
import org.openmcx.client.body.McService
import org.openmcx.client.body.Multipart
import org.openmcx.client.body.Part
import org.openmcx.client.body.PocSettings
import org.openmcx.client.body.RegInfo
import org.openmcx.client.body.SimpleFilter
import org.openmcx.client.documents.DocumentClient
import org.openmcx.client.documents.DocumentError
import org.openmcx.client.documents.DocumentSubscriptions
import org.openmcx.client.body.ResourceLists
import org.openmcx.client.documents.GroupDocument
import org.openmcx.client.documents.MigratablePartner
import org.openmcx.client.documents.ServiceCallSettings
import org.openmcx.client.documents.ServiceConfig
import org.openmcx.client.documents.UserProfile
import org.openmcx.client.http.HttpClient
import org.openmcx.client.idms.IdmsClient
import org.openmcx.client.idms.IdmsRefused
import org.openmcx.client.security.UserTransportKeys
import org.openmcx.client.security.KeyClient
import org.openmcx.client.security.KeyError
import org.openmcx.client.security.KeyMessage
import org.openmcx.client.security.Mikey
import org.openmcx.client.idms.LoopbackRedirect
import org.openmcx.client.idms.SessionStore
import org.openmcx.client.idms.StoredSession
import org.openmcx.client.idms.Tokens
import org.openmcx.client.mcdata.IpConn
import org.openmcx.client.mcdata.McdataInfo
import org.openmcx.client.mcptt.FunctionalAliasPidf
import org.openmcx.client.mcptt.FunctionalAliasRules
import org.openmcx.client.mcptt.FunctionalAliasState
import org.openmcx.client.mcptt.McpttInfo
import org.openmcx.client.mcvideo.McvideoInfo
import org.openmcx.client.sip.Connector
import org.openmcx.client.sip.Dialog
import org.openmcx.client.sip.NameAddr
import org.openmcx.client.sip.ServerTransaction
import org.openmcx.client.sip.SipFlow
import org.openmcx.client.sip.SipMessage
import org.openmcx.client.sip.SipRequest
import org.openmcx.client.sip.SipResponse
import org.openmcx.client.sip.UaIdentity
import org.openmcx.client.sip.UserAgent
import java.math.BigInteger
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** ICSIs and feature tags (TS 24.379 §7.2.1, TS 24.282 §7.2.1). */
object Icsi {
    const val MCPTT = "urn:urn-7:3gpp-service.ims.icsi.mcptt"
    const val MCDATA = "urn:urn-7:3gpp-service.ims.icsi.mcdata"
    const val MCDATA_SDS = "urn:urn-7:3gpp-service.ims.icsi.mcdata.sds"
    const val MCDATA_FD = "urn:urn-7:3gpp-service.ims.icsi.mcdata.fd"
    const val MCDATA_IPCONN = IpConn.ICSI
    const val MCVIDEO = "urn:urn-7:3gpp-service.ims.icsi.mcvideo"

    /** An ICSI as a feature tag value: percent-encoded with upper-case hex, as the servers match it. */
    fun encoded(icsi: String) = icsi.replace(":", "%3A")

    val mcpttContactTags = ";+g.3gpp.mcptt;+g.3gpp.icsi-ref=\"${encoded(MCPTT)}\""
    val mcvideoContactTags = ";+g.3gpp.mcvideo;+g.3gpp.icsi-ref=\"${encoded(MCVIDEO)}\""
    val mcdataContactTags = ";+g.3gpp.mcdata.sds;+g.3gpp.mcdata.fd;+g.3gpp.icsi-ref=\"${encoded(MCDATA)},${encoded(MCDATA_SDS)},${encoded(MCDATA_FD)}\""
}

/**
 * The REGISTER Contact's header field parameters after the URI, but the RFC 3840 media feature tags: +sip.instance,
 * reg-id, then the tag of each MC service and sub-service [config] enables and one g.3gpp.icsi-ref with their ICSIs.
 * TS 24.379 §7.2.1: the MCPTT tag and ICSI. TS 24.282 §7.2.1 with MCData: 1) the MCData ICSI; 2) SDS and 3) FD, which
 * every configured MCData client serves; 4) IPCONN when `mcdata.ipconn.address` is set (§20.2.0a step 1; without an
 * address the client refuses every IP connectivity session, §20.2.2). TS 24.281 §7.2.1: the MCVideo tag and ICSI.
 */
fun registerContactParams(config: ClientConfig): String {
    val tags = mutableListOf("+g.3gpp.mcptt")
    val icsis = mutableListOf(Icsi.MCPTT)
    config.mcdata?.let { mcdata ->
        tags += listOf("+g.3gpp.mcdata.sds", "+g.3gpp.mcdata.fd")
        icsis += listOf(Icsi.MCDATA, Icsi.MCDATA_SDS, Icsi.MCDATA_FD)
        if (!mcdata.ipconnAddress.isNullOrEmpty()) { tags += IpConn.FEATURE; icsis += Icsi.MCDATA_IPCONN }
    }
    if (config.mcvideo != null) { tags += "+g.3gpp.mcvideo"; icsis += Icsi.MCVIDEO }
    return ";+sip.instance=\"<${config.clientId}>\";reg-id=1;" + tags.joinToString(";") +
        ";+g.3gpp.icsi-ref=\"" + icsis.joinToString(",") { Icsi.encoded(it) } + "\""
}

/**
 * The MC service a request belongs to: by its ICSI (P-Preferred-Service, P-Asserted-Service) or the MC service's media
 * feature tags in its Accept-Contact (TS 24.379, TS 24.281 and TS 24.282 clause 6.2 and the request procedures). Null
 * for a request of no single MC service (REGISTER) and for requests inside a dialog, which carry neither.
 */
fun mcServiceOf(request: SipRequest): McService? {
    val icsis = listOfNotNull(request.headers["P-Preferred-Service"], request.headers["P-Asserted-Service"]).map { it.trim() }
    val accept = request.headers.all("Accept-Contact").joinToString(";")
    val tags = Regex("""g\.3gpp\.(mcptt|mcvideo|mcdata)(?![\w-])""").findAll(accept).map { it.groupValues[1] }.toSet()
    return when {
        Icsi.MCPTT in icsis || accept.contains(Icsi.encoded(Icsi.MCPTT)) || "mcptt" in tags -> McService.MCPTT
        Icsi.MCVIDEO in icsis || accept.contains(Icsi.encoded(Icsi.MCVIDEO)) || "mcvideo" in tags -> McService.MCVIDEO
        icsis.any { it.startsWith(Icsi.MCDATA) } || accept.contains(Icsi.encoded(Icsi.MCDATA)) || "mcdata" in tags -> McService.MCDATA
        else -> null
    }
}

/** Opens a URL in the user's browser, for the interactive login (TS 24.482, RFC 8252). */
fun interface BrowserLauncher {
    fun open(url: String)
}

/** Handles the requests of one MC service; returns false when a request is not its own. */
interface ServiceHandler {
    suspend fun handle(tx: ServerTransaction): Boolean
    /** The flow was replaced: calls and transfers on the old one are gone. */
    suspend fun flowLost() {}
    /** The user logs off (TS 24.379 §7.2.1A step 4): end the service's calls while the flow is still up. */
    suspend fun logOff() {}
    /**
     * The CSK of [service] changed (a key download, TS 33.180 clause 9.2.1.4, or this client's upload of a new one in a
     * service authorisation, TS 24.379 clause 7.2.2 step 3): the floor or transmission control of the service's calls in
     * progress goes on under [csk] ([org.openmcx.client.mcvideo.CallProtection.rekeyControl]).
     */
    fun cskChanged(service: McService, csk: KeyMessage) {}
    /** The access token expired without a new one: the service's GMKs and PCKs are wiped ([McxClient.deleteKeys]). */
    fun accessEnded() {}
}

/**
 * [refused]: why the service is not authorised: the client does not start it (the system requires what the client does
 * not support), or its key management or its service authorisation failed, in which case [nextRetryAt] (seconds since
 * the epoch) is when the client tries it again on the same registration.
 */
data class ServiceState(val authorised: Boolean = false, val affiliations: Map<String, String> = emptyMap(),
    val refused: String? = null, val nextRetryAt: Long? = null,
    /** Successful service authorisations, so each new one (a new registration's) can be followed (pre-established sessions). */
    val authorisations: Int = 0,
    /** The last authorisation was by REGISTER (TS 24.379 §7.2.1, `mcptt.authorise_by_register`), not by PUBLISH (§7.2.2). */
    val byRegister: Boolean = false)

/** What the client reports: its start-up phase and the state of each service. */
data class ClientStatus(
    val phase: String = "idle",
    val registered: Boolean = false,
    val mcptt: ServiceState = ServiceState(),
    val mcdata: ServiceState = ServiceState(),
    val mcvideo: ServiceState = ServiceState(),
    val tokenExpiresAt: Long = 0,
    /** Access tokens obtained with the refresh token (TS 33.180 B.6), and with the password. */
    val tokenRefreshes: Int = 0,
    val passwordLogins: Int = 0,
    val lastError: String? = null,
    /** After [McxClient.logOff], until [McxClient.logOn]: the servers' answers to the log-off, and the de-REGISTER's. */
    val loggedOff: Boolean = false,
    val logOff: Map<String, Int> = emptyMap(),
    val deregistered: Int? = null,
    /** Since when (seconds since the epoch) the client has had no service, and when it tries again; null when up. */
    val offlineSince: Long? = null,
    val nextRetryAt: Long? = null,
    /** Why IdMS signed the user out (it refused the refresh token, and there is no password): null when signed in. */
    val signedOut: String? = null,
    /** TS 33.180 §5.1.1: registered, but the user is not (yet) signed in, so no MC service is authorised. */
    val limitedService: Boolean = false,
    /**
     * TS 24.229 §5.1.1.7: the network deregistered this client ("unregistered", "rejected" or "deactivated" in its reg
     * event), until it registers again ("deactivated": at once) or the user logs on.
     */
    val networkDeregistered: String? = null,
    /** TS 24.229 §5.1.1.3: the client holds its reg event subscription. */
    val regSubscribed: Boolean = false,
    /** TS 24.484 §6.3.13.2.2: the final answer to the configuration management SUBSCRIBE, and its NOTIFYs so far. */
    val configurationSubscription: Int? = null,
    val configurationNotifications: Int = 0,
    /** The NOTIFYs that brought a changed MCPTT user profile (its entity tag), as the Linux client's "refreshes". */
    val configurationRefreshes: Int = 0,
    /** TS 24.481 §6.3.13.2.1: the final answer to the group document SUBSCRIBE, and its NOTIFYs so far. */
    val groupDocumentSubscription: Int? = null,
    val groupDocumentNotifications: Int = 0,
    /** The domains of the partner systems the user profile lets the user migrate to (TS 24.484 §8.3.2.1 item 10 g) xii)). */
    val migratableSystems: List<String> = emptyList(),
    /** TS 24.379 §7A.2.3: the user's own system no longer counts the user as migrated: logged off in this one. */
    val migrationDeauthorised: Boolean = false,
    /** As [migratableSystems], of the MCVideo user profile (TS 24.484 §9.3.2.1). */
    val mcvideoMigratableSystems: List<String> = emptyList(),
    /** In a partner system: why the user is there without MCVideo; null when it is in service or not used. */
    val migrationWithoutMcvideo: String? = null,
    /** TS 24.281 §7A.2.3: as [migrationDeauthorised], for MCVideo: that service has ended here. */
    val mcvideoMigrationDeauthorised: Boolean = false,
    /** The same three of MCData (TS 24.484 §10.3.2.1, TS 24.282 §7A.2). */
    val mcdataMigratableSystems: List<String> = emptyList(),
    val migrationWithoutMcdata: String? = null,
    val mcdataMigrationDeauthorised: Boolean = false,
)

/**
 * How the client reaches the SIP core at its next initial registration, decided then (TS 33.180 clause 6.2.1): SIP
 * digest over the configured connection, IMS AKA through the P-CSCF with the card, or no registration (e.g. mobile
 * data without a usable card, where SIP digest "shall not apply", TS 33.203 clauses N.1 and O.1.1), with the reason.
 */
sealed interface SipAccess {
    data object Digest : SipAccess
    class ImsAka(val platform: ImsAkaPlatform, val config: ImsAkaConfig) : SipAccess
    class Refused(val reason: String) : SipAccess
}

/**
 * The MC UE's signalling engine: identity, documents, one outbound flow and its
 * registration, service authorisation and affiliation for MCPTT and MCData, and every
 * refresh that keeps them (docs/android/wire/phase1-startup.md).
 */
class McxClient(
    parent: CoroutineScope,
    val config: ClientConfig,
    private val http: HttpClient,
    private val connector: Connector,
    private val log: EventLog = EventLog(),
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
    private val keepaliveMs: Long = 25_000,
    private val browser: BrowserLauncher? = null,
    /** The MCPTT functional aliases of the last user profile this user had, shown until the profile is read again. */
    knownAliases: List<String> = emptyList(),
    /** HTTP to IdMS, which may trust more CAs than the other servers ([http] by default). */
    idmsHttp: HttpClient = http,
    /**
     * HTTP to the KMS: direct, also with a home HTTP proxy ([http] by default). TS 24.482 annex A.2.1.2
     * sends every request but the IdMS's through the proxy, TS 33.180 §5.3.2 lets a KMS be used without
     * it, and nothing configured tells the UE which applies: a spec conflict, direct by default (through the proxy
     * with security.kms_via_proxy, the test system's reading: [ClientConfig.Security.kmsViaProxy]).
     */
    private val kmsHttp: HttpClient = http,
    /** The SIP core access of each initial registration ([SipAccess]); SIP digest unless the app decides otherwise. */
    private val access: suspend () -> SipAccess = { SipAccess.Digest },
    /**
     * TS 33.180 clause 5.3.2: the pre-provisioned TrK and InK of an MC service user ID (null without), looked up for
     * each KMS exchange; the app's are held in the Android Keystore.
     */
    private val transportKeys: (String) -> UserTransportKeys? = { null },
    /** The stored sign-in of a user who signs in in the browser ([SessionStore]); null: none is stored. */
    private val sessions: SessionStore? = null,
    /**
     * The user's tokens to begin with: a partner system's after the token exchange, or those of the user's own system
     * kept for the return ([Migration]); null: the stored sign-in, or a new one.
     */
    private val session: Tokens? = null,
) {
    val scope = CoroutineScope(parent.coroutineContext + SupervisorJob())
    private val _status = MutableStateFlow(ClientStatus(migrationWithoutMcvideo = config.mcptt?.migration?.withoutMcvideo,
        migrationWithoutMcdata = config.mcptt?.migration?.withoutMcdata))
    val status: StateFlow<ClientStatus> = _status

    val ua = UserAgent(scope, UaIdentity(config.sip.publicUserId, config.sip.privateUserId, config.sip.password,
        config.domain, config.clientId))
    private val idms = IdmsClient(idmsHttp, config.idms.issuer, config.idms.clientId, config.idms.redirectUri,
        // TS 33.180 5.3 and table B.4.2.2-1: a client with key management also asks for the key management service of
        // each configured service (as the Linux client): MCData keys as its MCData ID (TS 24.282 clause 6.6).
        scope = IdmsClient.scope(
            listOfNotNull("ptt".takeIf { config.mcptt != null }, "data".takeIf { config.mcdata != null },
                "video".takeIf { config.mcvideo != null }),
            if (config.security == null) emptyList()
            else listOfNotNull("ptt".takeIf { config.mcptt != null }, "data".takeIf { config.mcdata != null },
                "video".takeIf { config.mcvideo != null }),
            location = config.lms != null),
        clock = clock, endpoints = config.idms.endpoints)

    /**
     * The key management client of each service that uses one (TS 33.180 5.3; TS 24.281 4.7 for MCVideo): it keys as
     * the service's MC service ID; its CSK, uploaded with the service authorisation (TS 24.379 clause 7.2.2 step 3,
     * TS 24.281 clause 7.2.5), protects floor or transmission control (TS 33.180 clause 9.4).
     */
    private val keyClients = java.util.concurrent.ConcurrentHashMap<McService, KeyClient>()
    private val csks = java.util.concurrent.ConcurrentHashMap<McService, KeyMessage>()
    private val cskUploads = java.util.concurrent.ConcurrentHashMap<McService, String>()
    /**
     * TS 24.379 clause 7.2.2 step 3 (TS 24.281 likewise): the CSK that the upload in a renewed service authorisation
     * replaces, until the server answers it: still accepted for received XML (the server's requests protected under it
     * before it held the new CSK can arrive after the upload went out), never used to send. A key download (TS 33.180
     * clause 9.2.1.4) puts the CSK it replaces here likewise. As the Linux client's csk_replaced_. The MCData one (TS
     * 24.282 clause 7.2.2 step 3) stays a little longer after the server's 200 (OK), until [cskReplacedUntil] (Unix
     * seconds, [ClientRules.replacedCskAccepted]), also for MCData signalling: an MSRP SEND of the server is not ordered
     * with its SIP response.
     */
    private val cskReplaced = java.util.concurrent.ConcurrentHashMap<McService, KeyMessage>()
    private val cskReplacedUntil = java.util.concurrent.ConcurrentHashMap<McService, Long>()
    /** When the client's own CSK renewal ([renewDueCsks]) may be tried again after a failure, Unix seconds. */
    @Volatile private var cskRenewalRetryAt = 0L
    /** The services whose authorisation could not be renewed with the renewed token, and when they are tried again. */
    @Volatile private var renewalsDue: Set<McService> = emptySet()
    @Volatile private var renewalRetryAt = 0L

    fun keysOf(service: McService): KeyClient? = keyClients[service]
    fun cskOf(service: McService): KeyMessage? = csks[service]
    /** The CSK of [service] a renewal's upload or a key download replaced, while it is still accepted ([cskReplaced]). */
    fun replacedCskOf(service: McService): KeyMessage? =
        cskReplaced[service]?.takeIf { ClientRules.replacedCskAccepted(cskReplacedUntil[service], clock()) }
    val videoKeys: KeyClient? get() = keyClients[McService.MCVIDEO]
    val videoCsk: KeyMessage? get() = csks[McService.MCVIDEO]

    /**
     * Whether [service] has key management: MCVideo whenever the configuration names a KMS (as before); MCPTT when it
     * protects media or floor control, or leaves floor control to the group documents, or its service configuration asks for XML protection (TS 24.379 clause 7.2.2
     * step 3: the CSK with the service authorisation "if either confidentiality protection is enabled ... or integrity
     * protection is enabled", as the Linux client); MCData when it protects payloads, signalling or authenticates
     * payloads, or its service configuration asks for XML protection (TS 24.282 clause 6.6: the MCData client signs and
     * receives PCKs as its MCData ID).
     */
    private fun keyed(service: McService): Boolean {
        val security = config.security ?: return false
        return when (service) {
            McService.MCVIDEO -> config.mcvideo != null
            McService.MCPTT -> config.mcptt != null && (security.protectMedia || security.protectFloor != false || protection.required(service))
            McService.MCDATA -> config.mcdata?.let { it.protectPayload || it.protectSignalling || it.authenticatePayload } == true ||
                (config.mcdata != null && protection.required(service))
        }
    }

    /**
     * The keys of [service] before its authorisation. Where only a group document could ask for them (MCPTT with nothing
     * but `protect_floor` left open), a KMS that fails does not keep the user from the service: it is authorised without a
     * CSK, and a call on a group whose floor control is protected is refused.
     */
    private suspend fun provisionOwnKeys(service: McService, token: String) {
        val security = config.security
        val required = service != McService.MCPTT || security == null || security.protectMedia || security.protectFloor == true || protection.required(service)
        if (required) return provisionKeys(service, token)
        try { provisionKeys(service, token) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            event("${service.name}: no keys, groups with protected floor control cannot be called: ${e.message}")
        }
    }

    /**
     * Whether [service] uploads a CSK with its service authorisation: MCPTT and MCVideo whenever keyed (as the Linux
     * client); MCData, TS 24.282 clause 7.2.2 step 3, "if either confidentiality protection is enabled as specified in
     * clause 6.5.2.3.1 or integrity protection is enabled as specified in clause 6.5.3.3.1", and for signalling
     * protection (clause 6.6), which uses it as well.
     */
    private fun uploadsCsk(service: McService): Boolean = when (service) {
        McService.MCDATA -> config.mcdata?.protectSignalling == true || protection.required(service)
        else -> true
    }

    /**
     * Application signalling security (TS 33.180 clause 9.3): XML confidentiality and integrity under each service's
     * CSK, and MCData signalling under the MCData CSK, on every message the user agent sends and receives.
     */
    val protection = SignallingProtection(config, { serviceProtection[it] }, { csks[it] },
        // A renewal's upload (a replaced CSK) does not stop XML protection: the new CSK protects what is sent from now on.
        { csks[it] != null && (cskUploads[it] == null || cskReplaced[it] != null) }, clock, { replacedCskOf(it) },
        { callId, receiving -> configCsk?.takeIf { it.first == callId }?.second
            ?: configCskReplaced?.takeIf { receiving && it.first == callId }?.second ?: groupSubscriptionCsks[callId] })

    /** The GMKs of the MCPTT groups (the MCPTT service's, TS 33.180 clause 5.7), which also protect MCData payloads. */
    @Volatile var mcpttGroupKeys: org.openmcx.client.security.GroupKeys? = null

    /**
     * The GMK of a group, subscribed to (TS 24.481 §6.3.13.2.1) unless held or subscribed already, and awaited: the MCPTT
     * service's, which holds the GMKs MCData payloads use too (the preconfigured group of an MCData ad hoc group, TS 24.282
     * §24.1).
     */
    @Volatile var mcpttGroupKeyFetch: (suspend (String) -> org.openmcx.client.security.KeyMessage)? = null

    /** MCData payload protection (TS 24.282 clause 6.6.3, TS 33.180 clause 8.5), when MCData is configured. */
    val mcdataProtection: org.openmcx.client.mcdata.McdataProtection? = config.mcdata?.let {
        org.openmcx.client.mcdata.McdataProtection(it, config.security?.wireProfile, { keyClients[McService.MCDATA] },
            { mcpttGroupKeys }, clock, { group -> mcpttGroupKeyFetch?.invoke(group) })
    }

    private suspend fun provisionKeys(service: McService, token: String) {
        val security = config.security ?: return
        val keys = identityKeys(service, token) ?: return
        if (csks[service] == null && uploadsCsk(service)) {
            val (csk, upload) = keys.makeCsk(psi(service))
            cskUploads[service] = upload
            useCsk(service, csk)
            event("${service.name} keys: KMS ${security.kmsUri}, CSK %08x".format(csk.csbId) +
                if (keys.signedExchange) ", signed KMS exchange" else "")
        }
    }

    /** TS 33.180 §5.3.3: the key management client of [service]'s ID, its identity keys provisioned with [token]. */
    private suspend fun identityKeys(service: McService, token: String): KeyClient? {
        val security = config.security ?: return null
        val userId = ownId(service)
        val account = config.mcptt?.userId ?: userId
        val keys = keyClients[service] ?: KeyClient(kmsHttp, security.kmsUri, userId, account,
            security.wireProfile,
            security.mikeyClockSkewS, { event(it) }, security.kmsId, { transportKeys(userId) },
            accountTransportKeys = { transportKeys(account) }, viaProxy = security.kmsViaProxy)
            .also { keyClients[service] = it }
        keys.provision(token)
        return keys
    }

    /**
     * TS 24.379, TS 24.281 and TS 24.282 clause 7.2.2 step 3 and clause 7.2.1: each service authorisation, the renewals
     * with a renewed access token as well, carries "an application/mikey MIME body with the CSK" when confidentiality or
     * integrity protection is enabled (the MCPTT and MCVideo services keyed, [keyed]; MCData as [uploadsCsk]). TS 33.180 clause 9.2.1.2: the
     * client generates the CSK; a new one each time (an I_MESSAGE is accepted once, RFC 3830 section 5.4, and the server
     * refuses a CSK-ID it holds), one that outlives [outliveUnix] (the Expiry time of the CSK it replaces,
     * [KeyClient.makeCsk]). The new CSK protects what is sent from now on, the renewal request included, and
     * the floor or transmission control of the calls in progress goes on under it ([useCsk]); the CSK it replaces is
     * still accepted for received XML until the server answers ([cskReplaced]). As the Linux client's new_csk_upload
     * and, for MCData, its mcdata_authorize.
     */
    private suspend fun renewalCsk(service: McService, outliveUnix: Long) {
        val keys = keyClients[service] ?: return
        val (csk, upload) = keys.makeCsk(psi(service), outliveUnix)
        csks[service]?.let { cskReplaced[service] = it }
        cskReplacedUntil.remove(service)
        cskUploads[service] = upload
        useCsk(service, csk)
        event("${service.name} new CSK %08x with the service authorisation".format(csk.csbId))
    }

    /**
     * [csk] becomes the CSK of [service], for the XML and floor or transmission control protection sent from now on
     * (TS 33.180 clause 9.2.1.4: "use the new CSK for uplink signaling"); the calls in progress go on under it
     * ([ServiceHandler.cskChanged], RFC 3711 section 3.4).
     */
    private fun useCsk(service: McService, csk: KeyMessage) {
        csks[service] = csk
        handlers.forEach { runCatching { it.cskChanged(service, csk) } }
    }

    /** The CSKs go (TS 33.180 9.2.1: a new one with the next service authorisation). */
    private fun dropCsks() { csks.clear(); cskUploads.clear(); cskReplaced.clear(); cskReplacedUntil.clear() }

    /**
     * TS 33.180 clause 5.11.2: "When an access token expires because the IdMS cannot or will not refresh the existing
     * access token for technical or authentication reasons, the following [...] keys shall be securely deleted from the
     * UE; CSK(s), GMK(s), MuSiK, MKFC, MSCCK, KFC, DPPK, PCK, and identity based tokens". Called once the flow and its
     * calls are gone ([start]). The KMS key material is not in the list and stays. A refresh token that IdMS refused is
     * gone already ([refreshTokens]); one that could not be tried, IdMS being unreachable, is kept, so that the client
     * comes back by itself (the clause makes no such distinction). As the Linux client's access_ended.
     */
    private fun deleteKeys() {
        val held = csks.size + cskReplaced.size
        (csks.values + cskReplaced.values).forEach { it.key.fill(0) }
        dropCsks()
        handlers.forEach { runCatching { it.accessEnded() } }
        mcdataProtection?.accessEnded()
        keyClients.values.forEach { it.accessEnded() }
        tokens?.let { if (it.accessToken.isNotEmpty()) tokens = it.copy(accessToken = "") }
        if (held > 0) event("the access ended: CSKs, GMKs, PCKs and the access token deleted")
    }

    /** Whether there is no valid access token any more. */
    private fun accessOver() = (tokens?.expiresAt ?: 0) <= clock()

    /**
     * The server answered the service authorisation of [service]: the CSK its upload replaced is no longer accepted for
     * received XML; the MCData one, after a success, for [ClientRules.CSK_REPLACED_GRACE_S] more ([cskReplacedUntil]).
     */
    private fun authorisationAnswered(service: McService, success: Boolean) {
        if (success && service == McService.MCDATA && cskReplaced[service] != null)
            cskReplacedUntil[service] = clock() + ClientRules.CSK_REPLACED_GRACE_S
        else { cskReplaced.remove(service); cskReplacedUntil.remove(service) }
    }

    internal val documents = DocumentClient(http, config.cms, config.gms)
    /** The UE configuration documents and what the client takes from them (TS 24.484 §7.2, §8.2, §9.2, §10.2). */
    val configuration = ConfigurationProcedures(this)
    /** The user profiles the user selected ([selectProfile]); without one, the index of the activation. */
    private val selectedProfiles = ConcurrentHashMap<McService, Int>()

    /** The index of the user profile of [service] in use. */
    fun profileIndexOf(service: McService): Int = selectedProfiles[service] ?: config.mcptt?.profileIndex ?: 1

    /** The selected profile of [service] is gone: back to the one of the activation. False when none was selected. */
    internal fun dropSelectedProfile(service: McService): Boolean = (selectedProfiles.remove(service) != null).also {
        if (it) event("${service.name} user profile: the selected one is not available, the activation's is used") }

    internal fun requireToken(): String = tokens?.accessToken?.ifEmpty { null } ?: throw IllegalStateException("not signed in")

    @Volatile var tokens: Tokens? = session
        internal set // set by the module's tests too
    @Volatile var profile: UserProfile? = null
    /** The Resource-Priority values of the service configuration documents, by service and level (TS 24.484 §8.4). */
    @Volatile var serviceResourcePriorities: Map<String, Map<String, String>> = emptyMap()
    /** The signalling protection (confidentiality, integrity) of each service configuration document read. */
    @Volatile var serviceProtection: Map<String, Pair<Boolean, Boolean>> = emptyMap()
        internal set // set by the module's tests too
    /**
     * TS 24.484 §10.4.2.1 item 2: the `<tx-and-rx-control>` limits of the MCData service configuration document (null
     * until it is read: the provisioning's signalling-plane limit applies meanwhile).
     */
    @Volatile var mcdataTxLimits: org.openmcx.client.mcdata.McdataTxLimits? = null
        internal set // set by the module's tests too
    /** TS 24.484 §10.3: the MCData user profile read at the login (null: not read, the server then decides). */
    @Volatile var mcdataProfile: org.openmcx.client.mcdata.McdataProfile? = null
        internal set // set by the module's tests too
    /** The MCVideo user profile read (TS 24.484 §9.3), when MCVideo is provisioned. */
    internal fun videoProfile() = handlers.filterIsInstance<org.openmcx.client.mcvideo.McvideoService>().firstOrNull()?.profile
    /**
     * TS 24.282 §16.2.1.1 p3: the group of this client's most recent MCData group communication or affiliation request since
     * it last acquired the MCData service; null: none.
     */
    @Volatile var mcdataLastGroup: String? = null

    /** TS 24.282 §23.2.1.3 3): the constituent groups of an MCData regroup the user was told of (McdataRegroups); null for none. */
    @Volatile var mcdataRegroupGroups: (String) -> List<String>? = { null }
    /** TS 24.282 §24.2.2.1.1 p1: whether the MCData service configuration allows ad hoc group communications (null: not read). */
    @Volatile var mcdataAdhocSupported: Boolean? = null
        internal set
    /** The MCPTT service configuration has a floor request queue (TS 24.484 §8.4.2.1 `<floor-control-queue>`). */
    @Volatile var mcpttFloorQueue: Boolean = false
        private set
    /** TS 24.379 §17.2.2.1.1 p1: whether the MCPTT service configuration allows ad hoc group calls (null: not read). */
    @Volatile var mcpttAdhocSupported: Boolean? = null

    /**
     * TS 24.379 §17.2.2.1.1 p1 (§17.2.5.1.1, the rejoin, follows it; §17.2.2.2.1 p1 over the session): whether ad hoc
     * group calls are allowed, from the MCPTT service configuration read at login, else read now; one that cannot be
     * read allows none (as the Linux client, and this client's MCVideo).
     */
    suspend fun mcpttAdhocSupport(): Boolean {
        if (mcpttAdhocSupported == null) tokens?.accessToken?.let { readServiceConfiguration("mcptt", it) }
        return mcpttAdhocSupported ?: false
    }
    /** The GMS group documents fetched at login, by group ID. */
    @Volatile var groupDocuments: Map<String, GroupDocument> = emptyMap()
        private set

    val handlers = mutableListOf<ServiceHandler>()

    /**
     * The MCPTT service settings and the affiliation procedures towards other users (TS 24.379 §7.2.3, §7.2.4,
     * §9.2.1.2 to §9.2.1.6); null without MCPTT.
     */
    val procedures: ServiceProcedures? by lazy { config.mcptt?.let { ServiceProcedures(this, McService.MCPTT) } }

    /**
     * The same procedures of MCVideo (TS 24.281 §7.2.3, §7.2.4, §8.2.1.2 to §8.2.1.6), another instance with the
     * mcvideo-info, the MCVideo PSI and the MCVideo affiliation command; null without MCVideo.
     */
    val videoProcedures: ServiceProcedures? by lazy { config.mcvideo?.let { ServiceProcedures(this, McService.MCVIDEO) } }

    /** Those of MCData the client has: the subscription to a group's dynamic data (TS 24.282 §8.2.7); null without MCData. */
    val dataProcedures: ServiceProcedures? by lazy { config.mcdata?.let { ServiceProcedures(this, McService.MCDATA) } }

    /** The procedures of [service], when it has them all (MCPTT and MCVideo). */
    fun proceduresOf(service: McService): ServiceProcedures? = when (service) {
        McService.MCPTT -> procedures; McService.MCVIDEO -> videoProcedures; McService.MCDATA -> null
    }

    private val allProcedures: List<ServiceProcedures> get() = listOfNotNull(procedures, videoProcedures, dataProcedures)
    /** Location based functional aliases and rules based affiliation (TS 24.379 §9A.2.1.4, §9.2.1.7; TS 24.282 §22.2.1.4, §8.2.6.2). */
    val locationRules: LocationRuleProcedures by lazy { LocationRuleProcedures(this) }
    /** The SEAL location management client (TS 24.545), reporting the position the location rules last had. */
    val seal: SealLocationClient by lazy { SealLocationClient(this, http, config.lms) { locationRules.position } }
    private var registration: SipRequest? = null
    /** The IMS AKA registration of this life of the client, when it registered with IMS AKA. */
    @Volatile var imsAka: ImsAkaRegistrar? = null
        private set
    /** The duration granted to the last registration, seconds (TS 24.229 §5.1.1.4.1 "the previous registration was for"). */
    @Volatile private var registrationDurationS = 0L

    /**
     * The reg event subscription (TS 24.229 §5.1.1.3): its SUBSCRIBE (by Call-ID: a NOTIFY may beat the 2xx), its dialog
     * once answered, the version of the last document (RFC 3680 §5.2), the duration of the initial subscription, whether
     * a NOTIFY gave the expiry since the last SUBSCRIBE, and until when it is valid (seconds since the epoch).
     */
    private class RegSubscription(val request: SipRequest) {
        @Volatile var dialog: Dialog? = null
        @Volatile var version: BigInteger? = null
        @Volatile var durationS = 0L
        @Volatile var notifyExpiry = false
        @Volatile var validUntil = 0L
        @Volatile var refreshToken = 0L
        @Volatile var refresh: Job? = null
    }
    @Volatile private var regSubscription: RegSubscription? = null
    /**
     * The Call-IDs of subscriptions this client ended (its unsubscribes at log-off, those dropped at a network
     * deregistration): their final NOTIFY is answered 200 (RFC 6665 §4.1.2.3: the subscription lasts until it). Cleared
     * with each new flow, which no NOTIFY of them reaches.
     */
    private val endingSubscriptions: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * A subscription to configuration management documents (TS 24.484 §6.3.13.2.2) or group documents (TS 24.481
     * §6.3.13.2.1): its initial SUBSCRIBE (known by Call-ID before the 2xx, RFC 6665 §4.1.2.4: a NOTIFY may come
     * first), its dialog once accepted, and when it expires (seconds of [clock], 0: none known). No refresh timer: the
     * next initial registration subscribes anew (as the Linux client).
     */
    private class DocumentSubscription(val request: SipRequest, entries: List<String> = emptyList()) {
        /** The documents subscribed to: those of the initial SUBSCRIBE, then of the last re-SUBSCRIBE (§6.3.13.2.2 p3). */
        @Volatile var entries: List<String> = entries
        @Volatile var dialog: Dialog? = null
        @Volatile var expiresAt: Long = 0
    }
    @Volatile private var configSubscription: DocumentSubscription? = null
    /**
     * TS 24.484 §6.3.13.2.2 p1 d) 2) (identity hiding, [ClientConfig.Mcptt.cmsIdentityHiding]): the Call-ID of the
     * configuration subscription and the CSK its initial SUBSCRIBE carries, under which its requests are protected and
     * its NOTIFYs opened ([SignallingProtection]); and those of the subscription a new one replaced, for its last
     * NOTIFYs only. As the Linux client's config_subscription_csk_.
     */
    @Volatile private var configCsk: Pair<String, KeyMessage>? = null
    @Volatile private var configCskReplaced: Pair<String, KeyMessage>? = null
    private val groupDocSubscriptions = ConcurrentHashMap<String, DocumentSubscription>()
    /**
     * TS 24.481 §6.3.13.2.1 p2 d) (identity hiding, [ClientConfig.Mcptt.gmsIdentityHiding]): the CSK of each group
     * document and GKTP subscription by the Call-ID of its dialog, the one its initial SUBSCRIBE carries in an
     * application/mikey body, under which its requests are protected (d) 1), p5 b)) and its NOTIFYs opened (p3 1))
     * ([SignallingProtection]). As the Linux client's gm_hidden_.
     */
    private val groupSubscriptionCsks = ConcurrentHashMap<String, KeyMessage>()
    /** With `documents_on_notify`: completed once the documents of the first configuration NOTIFY have been read. */
    @Volatile private var configurationRead: CompletableDeferred<Unit>? = null
    private val subscriptions = ConcurrentHashMap<McService, Subscription>()
    private val authEtags = ConcurrentHashMap<McService, String>()
    private val affiliationEtags = ConcurrentHashMap<McService, String>()
    private var housekeeping: Job? = null

    /**
     * Functional aliases (TS 24.379 §9A.2.1, TS 24.282 §22.2.1, TS 24.281 §20.2.1), one channel per service: the aliases
     * the user may use, the status subscription and the last status change.
     */
    private inner class AliasChannel(val service: McService, available: List<String>) {
        val state = MutableStateFlow(FunctionalAliasState(available = available))
        @Volatile var request: SipRequest? = null
        @Volatile var dialog: Dialog? = null
        @Volatile var publish: FunctionalAliasRules.Change? = null
        /** The whole set the last PUBLISH listed, while its NOTIFY is awaited (the base of the next change). */
        @Volatile var wanted: Set<String>? = null
        /** Aliases the user asked to take over that the server has not offered yet (§9A.2.1.2 step 6 d, NOTE 4). */
        val takeOverWanted: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** One status subscription at a time: the one after the service authorisation, or a change asked for first. */
        val subscribing = kotlinx.coroutines.sync.Mutex()
    }
    private val aliasChannels: Map<McService, AliasChannel> = buildMap {
        config.mcptt?.let { put(McService.MCPTT, AliasChannel(McService.MCPTT, it.functionalAliases.ifEmpty { knownAliases })) }
        config.mcdata?.let { put(McService.MCDATA, AliasChannel(McService.MCDATA, it.functionalAliases)) }
        config.mcvideo?.let { put(McService.MCVIDEO, AliasChannel(McService.MCVIDEO, it.functionalAliases)) }
    }
    private val noAliases = MutableStateFlow(FunctionalAliasState())
    /** The MCPTT functional aliases; [aliasesOf] for the other services. */
    val aliases: StateFlow<FunctionalAliasState> get() = aliasesOf(McService.MCPTT)
    fun aliasesOf(service: McService): StateFlow<FunctionalAliasState> = aliasChannels[service]?.state ?: noAliases

    private class Subscription(val service: McService, val request: SipRequest) {
        @Volatile var dialog: Dialog? = null
        val firstNotify = CompletableDeferred<Unit>()
        @Volatile var affiliations: Map<String, String> = emptyMap()
        @Volatile var changed = CompletableDeferred<Unit>()
    }

    fun event(text: String) = log.add(text)

    /** An error the user is to see: logged, and the status's last error. */
    fun reportError(message: String) {
        event(message)
        _status.update { it.copy(lastError = message) }
    }

    private fun setPhase(phase: String) { _status.update { it.copy(phase = phase) }; event("phase $phase") }

    /** Start and keep the client up: on any failure, back off and start again. */
    fun start() {
        restoreSession()
        locationRules.start()
        scope.launch {
            var backoff = config.recovery.firstRetryMs
            while (isActive) {
                // Logged off: nothing starts again until the user logs on. Signed out by IdMS: until the user signs in.
                if (loggedOff) {
                    // The tokens and keys kept through a log-off go when the access token expires (clause 5.11.2).
                    val left = ((tokens?.expiresAt ?: 0) - clock()).coerceAtLeast(0)
                    if (withTimeoutOrNull(left * 1000) { logOnRequest.await() } == null) {
                        if (accessOver()) deleteKeys()
                        logOnRequest.await()
                    }
                }
                if (signedOut) signInRequest.await()
                try {
                    run()
                    backoff = config.recovery.firstRetryMs
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (accessOver()) deleteKeys()
                    if (loggedOff) { setPhase("logged-off"); continue }
                    if (signedOut) { regCancel(); setPhase("signed-out"); continue }
                    event("start-up failed: ${e.message}")
                    // No service: the client keeps trying (a mission critical client recovers by itself when the
                    // network or the servers come back); the user sees since when and when the next attempt is.
                    val now = clock()
                    _status.update { it.copy(lastError = e.message, registered = false, offlineSince = it.offlineSince ?: now,
                        nextRetryAt = now + backoff / 1000) }
                    ua.flow?.close(e)
                    imsAka?.close()
                    // TS 24.229 §5.1.1.3: the next initial registration subscribes anew; the subscription of this one
                    // goes with its flow (a start-up that failed after the registration left it in place).
                    regCancel()
                    dropDocumentSubscriptions()
                    allProcedures.forEach { it.drop() }
                    // Back off, unless told to reconnect now (a new network, or the user's Retry now).
                    if (!reconnectNow.isCompleted) withTimeoutOrNull(backoff) { reconnectNow.await() }
                    backoff = nextBackoff(backoff)
                    reconnectNow = CompletableDeferred()
                }
            }
        }
    }

    fun stop() {
        ua.flow?.close()
        imsAka?.close()
        scope.cancel()
    }

    @Volatile private var reconnectNow = CompletableDeferred<Unit>()
    @Volatile private var loggedOff = false
    @Volatile private var logOnRequest = CompletableDeferred<Unit>()
    @Volatile private var signedOut = false
    @Volatile private var signInRequest = CompletableDeferred<Unit>()

    /** Try to reach the servers now instead of at the end of the back-off (the user's Retry now), and the refused services. */
    fun retryNow() {
        reconnectNow.complete(Unit)
        val waiting = serviceRetryNow
        serviceRetryNow = CompletableDeferred()
        waiting.complete(Unit)
    }

    /** Completed by [retryNow]: the refused services' retries ([retryService]) go at once. */
    @Volatile private var serviceRetryNow = CompletableDeferred<Unit>()

    /** The retries of the services refused in the current start-up ([refuseService]); they end with it. */
    private val serviceRetries = java.util.concurrent.ConcurrentHashMap<McService, kotlinx.coroutines.Job>()

    /**
     * IdMS refused the refresh token (account suspended, devices revoked, a system that no longer knows the device) and
     * there is no password: the client stops trying and waits for the user to sign in again ([signIn]), instead of
     * opening IdMS's page at every attempt.
     */
    private fun signedOutByIdms(reason: String) {
        signedOut = true
        signInRequest = CompletableDeferred()
        tokens = null
        forgetSession()
        housekeeping?.cancel()
        _status.update { it.copy(signedOut = reason, registered = false, offlineSince = null, nextRetryAt = null) }
        setPhase("signed-out")
        ua.flow?.close()
    }

    /** The stored sign-in, taken at the start: its refresh token gives an access token without the browser ([authenticateUser]). */
    private fun restoreSession() {
        val store = sessions ?: return
        if (tokens != null || config.idms.username != null || migration != null) return
        val stored = runCatching { store.load()?.let { StoredSession.decode(it, config.idms.issuer, config.idms.clientId) } }
            .onFailure { event("stored sign-in not usable: ${it.message}"); forgetSession() }.getOrNull() ?: return
        tokens = stored
        event("stored sign-in found")
    }

    /** Store the sign-in with its current refresh token: IdMS may replace it at each refresh (TS 33.180 B.5). */
    private fun storeSession() {
        val store = sessions ?: return
        if (config.idms.username != null || loggedOff) return
        val text = tokens?.let { StoredSession.encode(it, config.idms.issuer, config.idms.clientId) } ?: return
        runCatching { store.save(text) }.onFailure { event("sign-in not stored: ${it.message}") }
    }

    private fun forgetSession() { sessions?.let { store -> runCatching { store.clear() }.onFailure { event("stored sign-in not deleted: ${it.message}") } } }

    /** Sign in (again) after [signedOutByIdms] or a failed sign-in in the browser: IdMS's page opens once. */
    fun signIn() {
        if (!signedOut) throw IllegalStateException("not signed out")
        signedOut = false
        _status.update { it.copy(signedOut = null) }
        event("signing in again")
        signInRequest.complete(Unit)
    }

    /** TS 24.379 §6.2.4.1 step 4), §6.2.4.2 step 9): the user leaves the calls to migrate to a partner system. */
    @Volatile internal var leavingToMigrate = false
        private set

    /**
     * Log off every MC service (TS 24.379, TS 24.281 and TS 24.282 §7.2.1A step 4 and NOTE 3): the calls end and the
     * subscriptions held with the authorisations end (RFC 6665 §4.1.2.3, SUBSCRIBE with Expires 0); each server is
     * sent a PUBLISH for poc-settings with Expires 0 that names the publication in SIP-If-Match and has no body
     * (RFC 3903 §4.5), and removes the affiliations and the binding (§7.3.5). Then the dynamic keys go (the MCVideo CSK,
     * TS 33.180 §9; tokens and KMS key material stay), the client de-registers (no MC service is left, TS 24.229
     * §5.1.1.6) and the flow closes. Nothing authorises a service again before [logOn]. [migrating]: the user goes to a
     * partner system, which the calls left say ([leavingToMigrate]).
     */
    suspend fun logOff(migrating: Boolean = false) {
        if (loggedOff) throw IllegalStateException("already logged off")
        loggedOff = true
        leavingToMigrate = migrating
        forgetSession() // the user leaves: a restart of the app does not sign them in again
        logOnRequest = CompletableDeferred()
        housekeeping?.cancel()
        setPhase("logging-off")
        handlers.forEach { runCatching { it.logOff() } }
        allProcedures.forEach { runCatching { it.logOff() } }
        for (channel in aliasChannels.values) {
            channel.request?.callId?.let(endingSubscriptions::add)
            channel.dialog?.let { unsubscribe(it, channel.service, FunctionalAliasPidf.CONTENT_TYPE) }
            channel.dialog = null; channel.request = null
            channel.state.update { it.copy(subscribed = false) }
        }
        for ((service, subscription) in subscriptions) {
            endingSubscriptions.add(subscription.request.callId)
            subscription.dialog?.let { unsubscribe(it, service, Affiliation.CONTENT_TYPE) }
        }
        subscriptions.clear()
        endDocumentSubscriptions(send = true)
        val answers = mutableMapOf<String, Int>()
        for (service in listOf(McService.MCVIDEO, McService.MCDATA, McService.MCPTT)) {
            val etag = authEtags.remove(service)
            if (etag == null) {
                // Authorised by REGISTER with no publication (MCData, §7.2.1): the de-registration below is its log-off
                // (the SIP core's third-party REGISTER with Expires 0, TS 24.282 §7.3.2).
                if (serviceState(service).byRegister) updateService(service) { ServiceState() }
                continue
            }
            val request = ua.newRequest("PUBLISH", psi(service), NameAddr(psi(service)))
            request.headers.add("P-Preferred-Service", icsi(service)).add("Event", "poc-settings")
                .add("Expires", "0").add("SIP-If-Match", etag)
            // RFC 3261 §17.1.2.2: the transaction ends with its final response or at Timer F (64*T1), as every request
            // of UserAgent; no other limit is set.
            val status = runCatching { ua.send(request).status }.getOrNull() ?: 0
            answers[service.name.lowercase()] = status
            updateService(service) { ServiceState() }
            event("${service.name} MC log-off (PUBLISH Expires 0): $status")
        }
        affiliationEtags.clear()
        dropCsks()
        admitted = false
        videoAdmitted = false
        dataAdmitted = false
        // The SIP de-REGISTER ends likewise with its final response or at Timer F (RFC 3261 §17.1.2.2).
        val deregistered = runCatching { deregister() }.getOrNull()
        event("SIP de-REGISTER (REGISTER Expires 0): $deregistered")
        // TS 24.229 §5.1.1.6.1: with the de-registration the reg event subscription is "considered cancelled".
        regCancel()
        registration = null
        _status.update { it.copy(loggedOff = true, logOff = answers, deregistered = deregistered, registered = false,
            offlineSince = null, nextRetryAt = null) }
        event("logged off")
        ua.flow?.close()
        setPhase("logged-off")
    }

    /** After [logOff]: register again and authorise the services with the tokens kept (new CSKs), as at start-up. */
    fun logOn() {
        if (!loggedOff) throw IllegalStateException("not logged off")
        loggedOff = false
        _status.update { it.copy(loggedOff = false, logOff = emptyMap(), deregistered = null, networkDeregistered = null,
            migrationDeauthorised = false, mcvideoMigrationDeauthorised = false, mcdataMigrationDeauthorised = false) }
        event("logging on")
        storeSession()
        logOnRequest.complete(Unit)
    }

    /** RFC 6665 §4.1.2.3: end a subscription with a SUBSCRIBE in its dialog, Expires 0. */
    private suspend fun unsubscribe(dialog: Dialog, service: McService, accept: String) {
        val request = ua.inDialog(dialog, "SUBSCRIBE")
        request.headers.add("Contact", contactFor(service)).add("Event", "presence").add("Accept", accept).add("Expires", "0")
        runCatching { withTimeoutOrNull(5_000) { ua.send(request, dialog) } }
    }

    /** Drop the flow and start again at once (a network change, or a test). */
    fun reconnect(reason: String) {
        event("reconnect: $reason")
        reconnectNow.complete(Unit)
        ua.flow?.close(IllegalStateException(reason))
    }

    /** One keepalive on the current flow now; false (and a reconnect under way) when it is dead. */
    suspend fun probeFlow(): Boolean = ua.flow?.probe() ?: false

    /** The protection of the SIP flow's own connection (e.g. "TLS 1.3"), null without one or for plain TCP. */
    val sipConnectionSecurity: String? get() = ua.flow?.connection?.security

    /**
     * Run a refresh now instead of at its timer: `register`, `subscription` (MCPTT's own affiliation subscription),
     * `video-subscription` (MCVideo's, TS 24.281 §8.2.1.3) or `token`.
     */
    suspend fun refreshNow(what: String) {
        when (what) {
            "register" -> register(registerExpires())
            "subscription" -> refreshSubscription(McService.MCPTT)
            "video-subscription" -> refreshSubscription(McService.MCVIDEO)
            "token" -> upkeepLock.withLock { renewToken(throwServiceFailure = true); restoreServices() }
            else -> throw IllegalArgumentException("refresh register|subscription|video-subscription|token")
        }
        settled()
    }

    /**
     * The access token renewed, then the authorised services' authorisations with it. A service's failed renewal is
     * thrown with [throwServiceFailure] (the debug command), else reported in the last error: the housekeeping goes on.
     */
    private suspend fun renewToken(throwServiceFailure: Boolean = false) {
        event("renewing the access token")
        refreshTokens()
        // A refused service is not authorised again here: its retry ([retryService]) takes the new token. One service's
        // failure does not keep the others from their renewal (each with a new CSK); the first is thrown.
        renewAuthorisations(listOf(McService.MCPTT, McService.MCDATA, McService.MCVIDEO))
            ?.let { if (throwServiceFailure) throw it else _status.update { s -> s.copy(lastError = it.message) } }
    }

    /**
     * The authorisations of [services], those authorised, again with the access token held; returns the first failure.
     * A failed one (no new CSK while the KMS cannot be reached, for example) is tried again after
     * [ClientRules.CSK_RENEWAL_RETRY_S] ([housekeeping]): the server ends an authorisation with the token it holds. As
     * the Linux client's renew_authorizations.
     */
    private suspend fun renewAuthorisations(services: Collection<McService>): Exception? {
        var failure: Exception? = null
        val failed = mutableSetOf<McService>()
        for (service in services) {
            if (!serviceState(service).authorised) continue
            try {
                authorise(service)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                event("${service.name} service authorisation renewal failed: ${e.message}")
                failed += service
                if (failure == null) failure = IllegalStateException("${service.name} service authorisation renewal: ${e.message}", e)
            }
        }
        renewalsDue = failed
        renewalRetryAt = clock() + ClientRules.CSK_RENEWAL_RETRY_S
        return failure
    }

    private suspend fun refreshTokens() {
        // TS 33.180 B.6: with the refresh token, not the password. The password sign-in is
        // the fallback when IdMS refuses the refresh token and the profile has a password.
        val refreshed = tokens?.let { current ->
            current.refreshToken?.let {
                try {
                    idms.refresh(current)
                } catch (e: IdmsRefused) {
                    event("IdMS refused the refresh token")
                    if (migration != null) { notAdmitted("sign-in: the IdMS refused the refresh token"); throw e }
                    if (config.idms.username == null || config.idms.password.isNullOrEmpty()) {
                        signedOutByIdms("IdMS refused the refresh token: sign in again")
                        throw e
                    }
                    // TS 33.180 clause 5.11.2: a refused refresh token is not kept, also when the password fails too.
                    tokens = current.copy(refreshToken = null)
                    null
                }
            }
        }
        if (refreshed != null) {
            adopt(refreshed)
            if (!documentsRead) readDocuments(refreshed) // a stored sign-in: nothing read since the start
            _status.update { it.copy(tokenRefreshes = it.tokenRefreshes + 1) }
            event("access token renewed with the refresh token; expires in ${refreshed.expiresAt - clock()} s")
        } else {
            login()
        }
    }

    /**
     * One life of the client: up to "ready", then held until the flow fails. TS 33.180 §5.1.3.2.1: "During initial SIP
     * registration, the SIP REGISTER message shall not be delayed for lack of an access token" (this client's
     * REGISTER carries none; the services are authorised by PUBLISH, TS 24.379 §7.2.2): the registration comes first,
     * then the user authentication ([authenticateUser]).
     */
    private suspend fun run() {
        setPhase("connecting")
        endingSubscriptions.clear()
        bindingsLost.clear()
        val lifeline: CompletableDeferred<Throwable?>
        when (val chosen = access()) {
            is SipAccess.Refused -> {
                event("no SIP registration: ${chosen.reason}")
                throw IllegalStateException(chosen.reason)
            }
            is SipAccess.ImsAka -> {
                val registrar = ImsAkaRegistrar(scope, ua, chosen.config, chosen.platform, ::contactParams,
                    { dir, m -> trace(dir, m) }, ::event, keepaliveMs)
                imsAka = registrar
                lifeline = registrar.closed
                // TS 24.229 §5.1.1.2.1: the UE asks for 600 000 seconds.
                register(IMS_AKA_REGISTER_EXPIRES)
            }
            SipAccess.Digest -> {
                imsAka = null
                val connection = connector.connect(config.sip.proxy, config.sip.proxyPort)
                val flow = SipFlow(scope, connection, ::receive, { dir, m -> trace(dir, m) }, keepaliveMs = keepaliveMs)
                ua.flow = flow
                flow.start()
                event("flow ${connection.localHost}:${connection.localPort} → ${config.sip.proxy}:${config.sip.proxyPort} ${connection.transport}")
                lifeline = flow.closed
                register(config.sip.registerExpires)
            }
        }
        _status.update { it.copy(registered = true, networkDeregistered = null) }
        // TS 24.229 §5.1.1.3: subscribe "upon receipt of a 2xx response to the initial registration" (and on a new
        // flow, whose registration binds a new flow, the subscription of the old one being gone); not awaited.
        scope.launch { regSubscribe() }
        authenticateUser(lifeline)
        if (documentsOnNotify()) configureFromNotify(lifeline)
        try {
            config.mcptt?.let { bringUp(McService.MCPTT, wantedGroups(McService.MCPTT), lifeline) }
            config.mcdata?.let { bringUp(McService.MCDATA, it.groups, lifeline) }
            config.mcvideo?.let { bringUp(McService.MCVIDEO, wantedGroups(McService.MCVIDEO), lifeline) }
            servicesSettled()
            _status.update { it.copy(offlineSince = null, nextRetryAt = null) }
            housekeeping?.cancel()
            housekeeping = scope.launch { housekeeping() }
            lifeline.await()
        } finally {
            // The refused services' retries belong to this registration: a new start-up brings every service up again.
            serviceRetries.values.forEach { it.cancel() }
            serviceRetries.clear()
        }
        val cause = lifeline.await()
        housekeeping?.cancel()
        _status.update { it.copy(registered = false) }
        setPhase("flow-lost")
        regCancel()
        dropDocumentSubscriptions()
        subscriptions.clear()
        allProcedures.forEach { it.drop() }
        handlers.forEach { runCatching { it.flowLost() } }
        throw IllegalStateException("flow closed: ${cause?.message ?: "locally"}")
    }

    /** When the registration is next refreshed (TS 24.229 §5.1.1.4.1, set by [register]), seconds since the epoch. */
    @Volatile private var nextRegisterAt = 0L

    /**
     * TS 33.180 §5.1.3.1 step A once registered, with the tokens kept or by refresh or password ([login]). Until it
     * succeeds the client is in the "limited service" state of §5.1.1: registered, no MC service authorised. A failed
     * attempt is made again after the same growing delay as a failed start-up ([start]), or at once on the user's
     * Retry now; the registration is kept and refreshed meanwhile. A lost flow, a log-off or IdMS's sign-out ends the
     * attempts ([start] takes over).
     */
    private suspend fun authenticateUser(lifeline: CompletableDeferred<Throwable?>) {
        var backoff = config.recovery.firstRetryMs
        while (true) {
            val refresher = scope.launch { keepRegistered() }
            try {
                when {
                    tokens == null -> login()
                    // A partner system's token without a refresh token cannot be replaced: used until it expires.
                    tokens!!.expiresAt - clock() < (if (migration != null && tokens!!.refreshToken == null) 1 else config.idms.tokenRefreshBeforeS) -> refreshTokens()
                    // Tokens the client began with: nothing read with them yet.
                    session != null && !documentsRead -> { adopt(tokens!!); readDocuments(tokens!!) }
                }
                _status.update { it.copy(limitedService = false) }
                return
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (loggedOff || signedOut) throw e
                if (e is BrowserLoginFailed) {
                    // The user closed the page, or it failed: opening it again and again would only be in the user's way.
                    event("sign-in failed: ${e.message}")
                    signInRequest = CompletableDeferred()
                    signedOut = true
                    _status.update { it.copy(signedOut = e.message, limitedService = true, lastError = e.message) }
                    setPhase("limited-service")
                    select<Unit> { signInRequest.onAwait {}; lifeline.onAwait {} }
                    if (lifeline.isCompleted) throw IllegalStateException("flow closed in the limited service state", e)
                    continue
                }
                if (lifeline.isCompleted) throw e
                event("limited service: sign-in failed: ${e.message}")
                _status.update { it.copy(limitedService = true, lastError = e.message, nextRetryAt = clock() + backoff / 1000) }
                setPhase("limited-service")
                withTimeoutOrNull(backoff) { select<Unit> { reconnectNow.onAwait {}; lifeline.onAwait {} } }
                if (lifeline.isCompleted) throw IllegalStateException("flow closed in the limited service state", e)
                backoff = nextBackoff(backoff)
                if (reconnectNow.isCompleted) reconnectNow = CompletableDeferred()
                _status.update { it.copy(nextRetryAt = null) }
            } finally {
                refresher.cancel()
            }
        }
    }

    /**
     * RFC 3261 §10.2.4: the registration refreshed at [nextRegisterAt] while the user authentication runs (polled every
     * 5 s, as [housekeeping] does); a failed refresh closes the flow, so that [start] connects again.
     */
    private suspend fun keepRegistered() {
        while (scope.isActive) {
            delay(5_000)
            if (clock() < nextRegisterAt) continue
            try {
                register(registerExpires())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                event("registration refresh failed: ${e.message}")
                ua.flow?.close(e)
                imsAka?.close()
                return
            }
        }
    }

    private fun trace(direction: String, message: SipMessage) {
        val line = message.startLine()
        val cseq = message.headers["CSeq"] ?: ""
        event("sip $direction $line ($cseq)")
        log.trace(direction, message)
    }

    // Identity and documents (TS 24.482, TS 24.484, TS 24.481).

    private suspend fun login() {
        // The user has no sign-in of their own in a partner system (TS 33.180 §5.1.4.2): new tokens come by a new migration.
        if (migration != null) {
            notAdmitted("sign-in: no valid token")
            throw IllegalStateException("no valid token for the partner system")
        }
        setPhase("login")
        val username = config.idms.username
        val t = if (username != null) idms.loginDirect(username, config.idms.password ?: "") else interactiveLogin()
        adopt(t)
        _status.update { it.copy(passwordLogins = it.passwordLogins + 1) }
        event("logged in; token expires in ${t.expiresAt - clock()} s")
        readDocuments(t)
    }

    /** The documents of a sign-in were read ([readDocuments]). */
    @Volatile private var documentsRead = false

    /** The documents the client reads once the user is signed in (TS 24.484, TS 24.481), with the access token of [t]. */
    private suspend fun readDocuments(t: Tokens) {
        // With documents_on_notify the MCPTT documents are read when their NOTIFY comes (TS 24.484 §6.3.13.2.2,
        // TS 24.481 §6.3.13.2.1), not now: the user profile, the MCPTT service configuration and the group documents.
        val onNotify = documentsOnNotify()
        if (!onNotify) config.mcptt?.let {
            if (readUserProfile(it, t.accessToken) != null && dropSelectedProfile(McService.MCPTT)) readUserProfile(it, t.accessToken)
        }
        // TS 24.379, TS 24.281 and TS 24.282 §6.2.8.1.15: the Resource-Priority values of each service's service
        // configuration document; without them the requests go without the header field.
        for (service in listOfNotNull("mcptt".takeIf { config.mcptt != null && !onNotify }, "mcvideo".takeIf { config.mcvideo != null },
                "mcdata".takeIf { config.mcdata != null })) readServiceConfiguration(service, t.accessToken)
        config.mcdata?.let {
            readMcdataProfile(it.userId, t.accessToken)
            if (mcdataProfile == null && dropSelectedProfile(McService.MCDATA)) readMcdataProfile(it.userId, t.accessToken)
        }
        // TS 24.484 §7.4.1.2: the location user configuration data document the profiles read refer to.
        configuration.readLocation(t.accessToken)
        val subscribedGroups = if (onNotify && groupDocumentsSubscribed()) baseGroups(McService.MCPTT).toSet() else emptySet()
        for (group in (baseGroups(McService.MCPTT) + baseGroups(McService.MCDATA)).distinct() - subscribedGroups)
            readGroupDocument(group, t.accessToken)
        documentsRead = true
    }

    /** TS 24.484 §8.3.1A: the user profile; the functional aliases from it unless the provisioning names them. Null, or why
     * the profile of [index] could not be read, which changes nothing. */
    private suspend fun readUserProfile(mcptt: ClientConfig.Mcptt, token: String, index: Int = profileIndexOf(McService.MCPTT)): Throwable? =
        runCatching { documents.userProfile(mcptt.userId, index, token).also {
            if (it.index != null && it.index != index) throw DocumentError("user profile of index ${it.index}, not $index") } }
            .onSuccess { up ->
                profile = up
                up.migratablePartnersError?.let { event("user profile: MigratablePartnerMCPTTSystemInfo: $it") }
                _status.update { it.copy(migratableSystems = up.migratablePartners.map { p -> p.domain }) }
                event("user profile: groups ${up.groups}, private call targets ${up.privateCallTargets}, functional aliases ${up.functionalAliases}")
                // The provisioning names the aliases, or else the CMS user profile does (TS 24.484 §8.3.2.1 <FunctionalAliasList>):
                // the profile read now replaces the one remembered from before.
                aliasChannels[McService.MCPTT]?.let { channel ->
                    if (mcptt.functionalAliases.isEmpty()) channel.state.update { it.copy(available = up.functionalAliases) }
                }
            }
            .onFailure { event("user profile: ${it.message}") }.exceptionOrNull()

    /**
     * TS 23.280 §10.1.1.1: "The active MC service user profile can be changed by the MC service user to a different MC
     * service user profile during MC service": reads the user's profile document of [index] (TS 24.484 §8.3.1A, §9.3.1A,
     * §10.3.1A), whose rights the client then applies, and tells the server with the PUBLISH for the service settings only
     * (§7.2.3 of TS 24.379 and TS 24.281; MCData's goes with the user's next settings PUBLISH, as the Linux client). An
     * MCPTT or MCVideo profile that cannot be read changes nothing; the MCData server, told of an index it has no profile
     * for, applies the pre-selected one.
     */
    suspend fun selectProfile(service: McService, index: Int) {
        require(index in 0..255) { "user profile index 0 to 255" }
        val token = requireToken()
        when (service) {
            McService.MCPTT -> {
                val mcptt = config.mcptt ?: throw IllegalStateException("MCPTT not provisioned")
                check(handlers.filterIsInstance<org.openmcx.client.mcptt.McpttService>().all { it.active == null }) { "a user profile is selected in the idle state" }
                readUserProfile(mcptt, token, index)?.let { throw IllegalStateException("user profile $index: ${it.message}", it) }
                selectedProfiles[service] = index
                if (status.value.mcptt.authorised) procedures?.settingsPublish()
                configuration.readLocation(token)
                followSelectedProfile(token)
            }
            McService.MCVIDEO -> {
                val video = handlers.filterIsInstance<org.openmcx.client.mcvideo.McvideoService>().firstOrNull()
                    ?: throw IllegalStateException("MCVideo not provisioned")
                val before = selectedProfiles.put(service, index)
                if (video.readProfile() == null) {
                    if (before == null) selectedProfiles.remove(service) else selectedProfiles[service] = before
                    throw IllegalStateException("MCVideo user profile $index not available")
                }
                if (status.value.mcvideo.authorised) videoProcedures?.settingsPublish()
            }
            McService.MCDATA -> {
                val mcdata = config.mcdata ?: throw IllegalStateException("MCData not provisioned")
                val before = mcdataProfile
                selectedProfiles[service] = index
                readMcdataProfile(mcdata.userId, token)
                if (mcdataProfile == null) mcdataProfile = before
            }
        }
        // TS 24.484 §7.4.1.1: the location user configuration data document of the active profiles (MCPTT: read before
        // the subscription that follows the selected profile, which names it).
        if (service != McService.MCPTT) configuration.readLocation(token)
        event("${service.name} user profile $index selected")
        locationRules.reload(service)
    }

    /**
     * TS 24.484 §6.3.13.2.2 p3: the configuration subscription names the user profile document in use (and the location
     * user configuration data document of the active profiles): the modified list goes in a re-SUBSCRIBE in its dialog
     * ([resubscribeConfiguration]). Not while the start-up waits for the first NOTIFY of the subscription.
     */
    private suspend fun followSelectedProfile(token: String) {
        val subscription = configSubscription ?: return
        if (configurationRead != null) return
        resubscribeConfiguration(subscription, token)
    }

    /**
     * TS 24.484 §6.3.13.2.2 p3: "In order to re-subscribe to notification of changes of a modified list of one or more
     * configuration management documents; a CMC shall send a SIP re-SUBSCRIBE request" (RFC 6665 §4.1.2.2: in the dialog
     * of the subscription), b) 1) with "an application/resource-lists+xml MIME body" of "one <entry> element for each
     * document", its "uri" a relative path (RFC 5875), d) the g.3gpp.icsi-ref media feature tag with the MCPTT ICSI in the
     * Contact, and c) with identity hiding the resource list protected "using the CSK included in the initial SIP
     * SUBSCRIBE request" ([SignallingProtection], by the dialog's Call-ID: [configCsk] kept). The CMS answers with a
     * NOTIFY of the full state of the new list (RFC 5875 §4.7). A re-SUBSCRIBE answered with a code that terminates the
     * subscription (RFC 6665 §4.1.2.2), or that cannot be sent, leaves no dialog: a new initial SUBSCRIBE names the list;
     * any other failure leaves the old subscription with the old list, which ends (Expires 0) before the new one. As the
     * Linux client's resubscribe_configuration.
     */
    private suspend fun resubscribeConfiguration(subscription: DocumentSubscription, token: String) {
        val entries = configurationEntries() ?: return
        val dialog = subscription.dialog
        var status: Int? = null
        if (dialog != null) {
            val request = ua.inDialog(dialog, "SUBSCRIBE")
            request.headers.add("Contact", contactFor(McService.MCPTT)).add("P-Preferred-Service", icsi(McService.MCPTT))
                .add("Event", DocumentSubscriptions.EVENT).add("Accept", DocumentSubscriptions.ACCEPT)
                .add("Expires", DocumentSubscriptions.EXPIRES_SECONDS.toString()).add("Content-Type", ResourceLists.CONTENT_TYPE)
            // The list is the subscription's from now on (a NOTIFY that comes before the 2xx does not ask for another).
            val before = subscription.entries
            subscription.entries = entries
            val response = runCatching {
                ua.send(SipRequest(request.method, request.uri, request.headers, DocumentSubscriptions.resourceList(entries).toByteArray()), dialog)
            }.getOrNull()
            if (configSubscription !== subscription) return
            status = response?.status
            event("configuration re-subscription with the modified list: $status")
            if (response != null && response.isSuccess) {
                val granted = response.headers["Expires"]?.trim()?.toLongOrNull() ?: DocumentSubscriptions.EXPIRES_SECONDS
                subscription.expiresAt = if (granted > 0) clock() + granted else 0
                _status.update { it.copy(configurationSubscription = response.status) }
                return
            }
            subscription.entries = before
        }
        configSubscription = null
        val terminated = status == null || status in TERMINATING_SUBSCRIBE_STATUS
        endDocumentSubscription(subscription, send = !terminated)
        subscribeConfiguration(token)
    }

    /** The documents of the configuration subscription (§6.3.13.2.2 p1 b) 1) and p3 b) 1)): of the profile in use. */
    private fun configurationEntries(): List<String>? {
        val mcptt = config.mcptt ?: return null
        return DocumentSubscriptions.configurationEntries(mcptt.userId, mcptt.ueId ?: config.clientId,
            profileIndexOf(McService.MCPTT), configuration.subscribedEntries())
    }

    /** TS 24.484 §10.3.1A: the MCData user profile, for TS 24.282 §6.2.8.1.6 to §6.2.8.3.1; one of another user is not taken. */
    internal suspend fun readMcdataProfile(userId: String, token: String) {
        mcdataProfile = runCatching {
            org.openmcx.client.mcdata.McdataProfile.parse(documents.serviceProfile("mcdata", userId, profileIndexOf(McService.MCDATA), token))
                .also { check(it.userId == null || it.userId == userId) { "profile of ${it.userId}" } }
        }.onFailure { event("MCData user profile: ${it.message}") }.getOrNull()
        mcdataProfile?.let { read -> _status.update { it.copy(mcdataMigratableSystems = read.migratablePartners.map { p -> p.domain }) } }
    }

    /** A CMS document by its path under the XCAP root, with the current access token (the MCVideo user profile). */
    suspend fun cmsDocument(path: String): String =
        documents.cmsDocument(path, tokens?.accessToken ?: throw IllegalStateException("not logged in"))

    /** A service configuration document: the floor queue (MCPTT), signalling protection, Resource-Priority values. */
    private suspend fun readServiceConfiguration(service: String, token: String) {
        runCatching { documents.serviceConfiguration(service, token) }
            .mapCatching { text ->
                if (service == "mcptt") mcpttAdhocSupported = ServiceConfig.adhocSupport(text)
                if (service == "mcptt") mcpttFloorQueue = ServiceConfig.floorQueue(text)
                if (service != "mcdata") configuration.calls = configuration.calls + (service to ServiceCallSettings.parse(text))
                serviceProtection = serviceProtection + (service to ServiceConfig.signallingProtection(text))
                if (service == "mcdata") mcdataAdhocSupported = ServiceConfig.mcdataAdhocSupport(text)
                if (service == "mcdata") mcdataTxLimits = runCatching { org.openmcx.client.mcdata.McdataTxLimits.parse(text) }
                    .onFailure { event("service configuration mcdata: <tx-and-rx-control>: ${it.message}") }.getOrNull()
                ServiceConfig.resourcePriorities(text)
            }
            .onSuccess { serviceResourcePriorities = serviceResourcePriorities + (service to it)
                event("service configuration $service: $it" + if (service == "mcptt") ", floor queue $mcpttFloorQueue" else "") }
            .onFailure { event("service configuration $service: ${it.message}") }
    }

    /**
     * The group document of [group] as the GMS has it now (TS 24.481 §6.3.3), for the MCData transmission control of
     * TS 24.282 §11.1, which a document changed since the login must govern; null when it cannot be read (the server then
     * decides, as the Linux client).
     */
    suspend fun groupDocumentText(group: String): String? {
        val token = tokens?.accessToken ?: return null
        return runCatching { documents.groupText(group, token) }.onFailure { event("group $group: ${it.message}") }.getOrNull()
    }

    /** Read [group]'s document now (a regroup's preconfigured group, a temporary group: TS 24.379 §16.1, TS 24.481 §6.3.14). */
    suspend fun refreshGroupDocument(group: String): GroupDocument? {
        val token = tokens?.accessToken ?: return null
        readGroupDocument(group, token)
        return groupDocuments[group]
    }

    /**
     * TS 24.481 §6.3.16.2: [group]'s document without its members. Its settings are kept as those of a whole one, with
     * the members known from before. Null when refused.
     */
    suspend fun fetchGroupWithoutMembers(group: String): GroupDocument? {
        val response = documents.groupWithoutMembers(group, requireToken())
        val type = response.header("Content-Type")
        if (response.status !in 200..299 || type?.startsWith("application/vnd.oma.poc.groups+xml") != true) {
            event("group $group without members: ${response.status} $type"); return null
        }
        val document = GroupDocument.parse(response.text)
        val known = groupDocuments[group]
        groupDocuments = groupDocuments + (group to document.copy(members = known?.members.orEmpty(), userPriorities = known?.userPriorities.orEmpty()))
        event("group $group without members: ${response.body.size} bytes")
        return document
    }

    /** A request to this user's tree of the GMS (TS 24.481 §6.3.14.2, §6.3.15.2), with the access token. */
    suspend fun gmsUserRequest(method: String, document: String, contentType: String? = null, body: ByteArray? = null) =
        documents.gmsUserRequest(method, config.mcptt?.userId ?: throw IllegalStateException("MCPTT not provisioned"), document,
            tokens?.accessToken ?: throw IllegalStateException("not signed in"), contentType, body)

    /** Told of each group document read (MCPTT: the temporary group formed from the group, TS 24.380 §13.3.3 2. A)). */
    @Volatile var groupDocumentRead: ((GroupDocument) -> Unit)? = null
    /** Told of each group whose changed document the GMS refuses (403) or no longer has (404). */
    @Volatile var groupAccessLost: ((String) -> Unit)? = null
    /** Told of each group whose changed document the GMS gives this user, who may have been added back to it. */
    val groupAccessGiven = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()

    /** The temporary group [uri] is torn down (TS 24.481 §6.3.15): no group document held says so any more. */
    internal fun temporaryGroupRemoved(uri: String) {
        groupDocuments = groupDocuments.mapValues { (_, d) -> if (uri in d.regroupedInto) d.copy(regroupedInto = d.regroupedInto - uri) else d }
    }

    private suspend fun readGroupDocument(group: String, token: String, changed: Boolean = false) {
        runCatching { documents.group(group, token) }
            .onSuccess {
                groupDocuments = groupDocuments + (group to it)
                groupDocumentRead?.invoke(it)
                event("group $group: services ${it.services.map { s -> s.substringAfterLast('.') }}")
                if (changed) groupAccessGiven.forEach { told -> told(group) }
            }
            .onFailure {
                event("group $group: ${it.message}")
                // TS 33.180 clause 5.7.3: no member any more, or no such group (as the Linux client).
                if (changed && (it as? org.openmcx.client.documents.DocumentError)?.status in listOf(403, 404)) groupAccessLost?.invoke(group)
            }
    }

    /** Take new tokens, once they name this client and user. */
    private fun adopt(t: Tokens) {
        if (t.clientId != null && t.clientId != config.clientId) throw IllegalStateException("token client_id ${t.clientId} is not ${config.clientId}")
        config.mcptt?.let { if (t.mcpttId != null && t.mcpttId != it.userId) throw IllegalStateException("token MCPTT ID ${t.mcpttId}") }
        config.mcdata?.let { if (t.mcdataId != null && t.mcdataId != it.userId) throw IllegalStateException("token MCData ID ${t.mcdataId}") }
        config.mcvideo?.let { if (t.mcvideoId != null && t.mcvideoId != it.userId) throw IllegalStateException("token MCVideo ID ${t.mcvideoId}") }
        tokens = t
        keyClients.values.forEach { it.setAccessToken(t.accessToken) }
        storeSession()
        tokenLifetime = (t.expiresAt - clock()).coerceAtLeast(0)
        _status.update { it.copy(tokenExpiresAt = t.expiresAt) }
    }

    /** The lifetime of the current access token when it was issued, seconds. */
    private var tokenLifetime = 0L

    /**
     * Renew `idms.token_renewal_lead_s` before expiry (5 minutes), or halfway for a token that lives less than twice
     * that (TS 33.180 annex B.5.1 leaves the time to the client; default pending maintainer choice (no spec value)).
     */
    private fun renewalLead(): Long = minOf(config.idms.tokenRenewalLeadS, tokenLifetime / 2)

    /**
     * The user signs in in the browser; the IdMS redirects to the loopback redirect URI
     * (RFC 8252 §7.3), where this client receives the authorization code.
     */
    private suspend fun interactiveLogin(): Tokens {
        val launcher = browser ?: throw ConfigError("no IdMS credentials and no browser for an interactive login")
        return LoopbackRedirect(config.idms.redirectUri).use { loopback ->
            val request = idms.authorizationUrl()
            setPhase("login-browser")
            try {
                launcher.open(request.url)
                loopback.receive(request.state) { idms.complete(request, it) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                throw BrowserLoginFailed("sign-in failed: ${e.message ?: e}", e)
            }
        }
    }

    /** A sign-in that failed once the browser was opened for it: the user decides when it is opened again ([signIn]). */
    private class BrowserLoginFailed(message: String, cause: Throwable) : Exception(message, cause)

    // Registration (TS 24.379 §7.2.1, TS 24.282 §7.2.1, RFC 5626).

    private fun registerContact(): String = "<${ua.contactUri()}>" + contactParams() + mediaFeatureTags

    /**
     * TS 24.229 §5.1.1.2.1 c), §5.1.3.1 and §5.1.4.1: "The UE shall include the media feature tags defined in RFC 3840
     * [62] and RFC 5688 [120] for all supported streaming media types" in the REGISTER Contact, the initial INVITE and
     * the responses to it other than 100 (Trying). RFC 3840 §10 ties each tag to an SDP media type (RFC 4566 §5.14):
     * "audio" for MCPTT speech, "video" with MCVideo, "application" for the floor control stream ("m=application ... udp
     * MCPTT", TS 24.380 §12.1.1) and the MCVideo transmission control stream (TS 24.581); base tags in a Contact (RFC
     * 3840 §9). Not "control" (the RFC 2327 media type, removed by RFC 4566 §8.2.1) and not "+sip.message" for MCData's
     * MSRP (RFC 4569, which TS 24.229 does not cite). The same tags as the Linux client.
     */
    private val mediaFeatureTags: String get() = if (config.mcvideo != null) ";audio;video;application" else ";audio;application"

    /** The Contact of an initial INVITE and of the 18x and 2xx answering one: [contactFor] with the media feature tags. */
    fun sessionContact(service: McService) = contactFor(service) + mediaFeatureTags

    /** The expiry a REGISTER asks for: TS 24.229 §5.1.1.2.1's 600 000 s with IMS AKA, else the configured one. */
    private fun registerExpires(): Int = if (imsAka != null) IMS_AKA_REGISTER_EXPIRES else config.sip.registerExpires

    /**
     * The Contact's header field parameters: +sip.instance, reg-id and the MC feature tags (TS 24.379 §7.2.1, TS 24.281
     * §7.2.1). TS 24.282 §7.2.1: an MCData client registers the MCData ICSI (1)) and, for each MCData service it
     * supports, its tag and ICSI: SDS (2)) and FD (3)) whenever MCData is configured, IPCONN (4)) when the client has an
     * IP connectivity address (`mcdata.ipconn.address`, §20.2.0a step 1; without one [IpconService] refuses every
     * session). Without MCData none of them (NOTE 1). The same tags as the Linux client.
     */
    private fun contactParams(): String = registerContactParams(config)

    private suspend fun register(expires: Int): Int {
        setPhase("registering")
        imsAka?.let { aka ->
            val granted = registerLock.withLock { aka.register(expires) }
            registrationDurationS = granted.toLong()
            nextRegisterAt = clock() + RegEventRules.refreshDelayS(granted.toLong(), granted.toLong())
            event("registered with IMS AKA for $granted s, P-Associated-URI ${aka.associatedUris.joinToString(", ")}")
            return granted
        }
        val (request, response) = sendRegister(expires, null)
        if (!response.isSuccess) {
            if (migration != null && !admitted) notAdmitted("registration: ${response.status} ${response.reason}")
            throw IllegalStateException("REGISTER: ${response.status} ${response.reason}")
        }
        return registered(request, response, expires)
    }

    /**
     * One REGISTER at a time ([register], [deregister], the service authorisation by REGISTER): the reregistrations of the
     * housekeeping and a service's retried authorisation share the registration's Call-ID and CSeq.
     */
    private val registerLock = kotlinx.coroutines.sync.Mutex()

    /**
     * A REGISTER on this client's registration (a new one when there is none): RFC 3261 §10.2.4 the same Call-ID, the
     * next CSeq; with [parts] as its body (TS 24.379, TS 24.281, TS 24.282 §7.2.1: the service authorisation).
     */
    private suspend fun sendRegister(expires: Int, parts: List<Part>?): Pair<SipRequest, SipResponse> = registerLock.withLock {
        val previous = registration
        val request = if (previous == null) ua.newRequest("REGISTER", "sip:${config.domain}", NameAddr(config.sip.publicUserId))
        else ua.newRequest("REGISTER", "sip:${config.domain}", NameAddr(config.sip.publicUserId), from = previous.from,
            callId = previous.callId, cseq = (ua.lastSent[previous.callId] ?: previous).cseq.number + 1)
        request.headers.add("Contact", registerContact())
            .add("Supported", "outbound, path")
            .add("Expires", expires.toString())
        val sent = if (parts == null) request else {
            val (type, body) = Multipart.encode(parts)
            request.headers.add("Content-Type", type)
            SipRequest(request.method, request.uri, request.headers, body)
        }
        sent to ua.send(sent)
    }

    /** A REGISTER answered 2xx: the registration kept, its expiry and the time of the next reregistration; the expiry. */
    private fun registered(request: SipRequest, response: SipResponse, expires: Int): Int {
        registration = request
        val mine = response.headers.values("Contact").map(NameAddr::parse)
            .firstOrNull { it.params["+sip.instance"]?.contains(config.clientId) == true }
        val granted = mine?.params?.get("expires")?.toIntOrNull() ?: response.headers["Expires"]?.toIntOrNull() ?: expires
        // TS 24.229 §5.1.1.4.1: reregister "600 seconds before the expiration time if the previous registration was for
        // greater than 1200 seconds, or when half of the time has expired if the previous registration was for 1200
        // seconds or less" (keepRegistered and housekeeping poll the time every 5 s).
        registrationDurationS = granted.toLong()
        nextRegisterAt = clock() + RegEventRules.refreshDelayS(granted.toLong(), granted.toLong())
        event("registered for $granted s")
        return granted
    }

    /** RFC 3261 §10.2.2: remove this registration (its Contact, Expires 0); the final status. */
    private suspend fun deregister(): Int? = registerLock.withLock {
        imsAka?.let { return@withLock it.deregister() }
        val previous = registration ?: return@withLock null
        val request = ua.newRequest("REGISTER", "sip:${config.domain}", NameAddr(config.sip.publicUserId), from = previous.from,
            callId = previous.callId, cseq = (ua.lastSent[previous.callId] ?: previous).cseq.number + 1)
        request.headers.add("Contact", registerContact()).add("Expires", "0")
        ua.send(request).status
    }

    // The reg event package (TS 24.229 §5.1.1.3, §5.1.1.5A, §5.1.1.7; RFC 3680, RFC 6665).

    /** The event package of a request: its Event header field without parameters. */
    private fun eventPackage(request: SipRequest) = request.headers["Event"]?.substringBefore(';')?.trim()

    /**
     * TS 24.229 §5.1.1.3: subscribe to the reg event package for the default public user identity (this client has
     * one): Request-URI, From and To that identity, Event "reg", Expires 600 000 (items a) to e)), and Accept
     * application/reginfo+xml (RFC 3680 §4.3). A refused SUBSCRIBE leaves the client without the subscription until its
     * next initial registration (no retry is given).
     */
    private suspend fun regSubscribe() {
        if (regSubscription != null || loggedOff) return
        val aor = config.sip.publicUserId
        val request = runCatching { ua.newRequest("SUBSCRIBE", aor, NameAddr(aor)) }.getOrNull() ?: return
        request.headers.add("Contact", "<${ua.contactUri()}>").add("Event", RegEventRules.EVENT)
            .add("Accept", RegInfo.CONTENT_TYPE).add("Expires", RegEventRules.SUBSCRIPTION_EXPIRES_S.toString())
        val subscription = RegSubscription(request)
        regSubscription = subscription
        event("reg event subscription: SUBSCRIBE Expires ${RegEventRules.SUBSCRIPTION_EXPIRES_S}")
        val response = runCatching { ua.send(request) }.getOrElse {
            if (regSubscription === subscription) regSubscription = null
            event("reg event subscription: ${it.message}")
            return
        }
        if (regSubscription !== subscription) return
        if (!response.isSuccess) {
            regSubscription = null
            event("reg event subscription refused: ${response.status} ${response.reason}")
            return
        }
        subscription.dialog = Dialog.fromResponse(ua.lastSent[request.callId] ?: request, response)
        _status.update { it.copy(regSubscribed = true) }
        regGranted(subscription, response)
    }

    /**
     * TS 24.229 §5.1.1.3 item 2): the expiration time "as indicated in the "expires" header field parameter of the
     * Subscription-State header field, if present, of the NOTIFY request. Otherwise the expiration time is retrieved
     * from the Expires header field of the 2xx response": the 2xx counts only when no NOTIFY gave the time since the
     * SUBSCRIBE went out (the NOTIFY may come first).
     */
    private fun regGranted(subscription: RegSubscription, response: SipResponse) {
        val expires = response.headers["Expires"]?.trim()?.toLongOrNull() ?: return
        event("reg event subscription granted for $expires s")
        if (expires > 0 && !subscription.notifyExpiry) regScheduleRefresh(subscription, expires)
    }

    /**
     * TS 24.229 §5.1.1.3: the refresh, replacing any refresh scheduled before: "600 seconds before the expiration time
     * if the initial subscription was for greater than 1200 seconds, or when half of the time has expired if the initial
     * subscription was for 1200 seconds or less" ([RegEventRules.refreshDelayS]); the initial subscription's duration is
     * its first known expiry.
     */
    private fun regScheduleRefresh(subscription: RegSubscription, expires: Long) {
        if (subscription.durationS == 0L) subscription.durationS = expires
        subscription.validUntil = clock() + expires
        val token = ++subscription.refreshToken
        val delayS = RegEventRules.refreshDelayS(subscription.durationS, expires)
        subscription.refresh?.cancel()
        subscription.refresh = scope.launch {
            delay(delayS * 1000)
            if (token == subscription.refreshToken && regSubscription === subscription) regRefresh(subscription)
        }
    }

    /**
     * TS 24.229 §5.1.1.3: the refresh in the subscription's dialog. "If a SUBSCRIBE request to refresh a subscription
     * fails with a non-481 response, the UE shall still consider the original subscription valid for the duration of the
     * most recently known "Expires" value according to RFC 6665. Otherwise, the UE shall consider the subscription
     * invalid and start a new initial subscription"; no answer (RFC 3261 Timer F) is not a 481 either. Nothing once
     * logged off.
     */
    private suspend fun regRefresh(subscription: RegSubscription) {
        if (regSubscription !== subscription || loggedOff) return
        val dialog = subscription.dialog ?: return
        subscription.notifyExpiry = false
        val request = ua.inDialog(dialog, "SUBSCRIBE")
        request.headers.add("Contact", "<${ua.contactUri()}>").add("Event", RegEventRules.EVENT)
            .add("Accept", RegInfo.CONTENT_TYPE).add("Expires", RegEventRules.SUBSCRIPTION_EXPIRES_S.toString())
        val response = runCatching { ua.send(request, dialog) }.getOrNull()
        if (regSubscription !== subscription) return
        if (response != null && response.isSuccess) {
            event("reg event subscription refreshed")
            regGranted(subscription, response)
            return
        }
        event("reg event subscription refresh failed: ${response?.status ?: "no answer"}")
        if (response?.status == 481) {
            regSubscription = null
            _status.update { it.copy(regSubscribed = false) }
            regSubscribe()
            return
        }
        // Valid until its last known expiry; then a new initial subscription.
        val token = ++subscription.refreshToken
        val leftS = (subscription.validUntil - clock()).coerceAtLeast(0)
        subscription.refresh = scope.launch {
            delay(leftS * 1000)
            if (token != subscription.refreshToken || regSubscription !== subscription) return@launch
            regSubscription = null
            _status.update { it.copy(regSubscribed = false) }
            regSubscribe()
        }
    }

    /**
     * TS 24.229 §5.1.1.6.1: "If all public user identities are deregistered and all security association or TLS session
     * is removed, then the UE shall consider subscription to the reg event package cancelled": with the client's own
     * de-registration (log-off), the network's, or a lost flow. A final NOTIFY on its dialog is answered 200
     * ([endingSubscriptions]).
     */
    private fun regCancel() {
        val subscription = regSubscription ?: return
        regSubscription = null
        subscription.refreshToken++
        subscription.refresh?.cancel()
        endingSubscriptions.add(subscription.request.callId)
        _status.update { it.copy(regSubscribed = false) }
    }

    /**
     * A NOTIFY of the reg event (RFC 6665 §4.1.3, RFC 3680 §4.8 and §5.2): 200, or 400 for a document that is not a
     * reginfo document, or 481 for no subscription of this client. Then, after the response: the expiry of
     * Subscription-State, the document in version order (a version gap asks for a refresh, RFC 3680 §5.2) and what it
     * asks of this client ([regDocument]), and the end of the subscription.
     */
    private suspend fun regNotify(tx: ServerTransaction) {
        val request = tx.request
        val state = request.headers["Subscription-State"]?.trim() ?: ""
        val subscription = regSubscription?.takeIf { it.request.callId == request.callId }
        if (subscription == null) {
            val ended = request.callId in endingSubscriptions
            tx.respond(if (ended) 200 else 481)
            if (ended && state.startsWith("terminated")) endingSubscriptions.remove(request.callId)
            return
        }
        val text = if (request.body.isEmpty()) null else
            Multipart.parse(request.contentType, request.body).firstOrNull { it.mediaType == RegInfo.CONTENT_TYPE }?.text
        val info = text?.let { body ->
            runCatching { RegInfo.parse(body) }.getOrElse {
                event("reg event NOTIFY refused: ${it.message}")
                tx.respond(400)
                return
            }
        }
        val expires = RegEventRules.stateExpires(state)
        if (expires != null) subscription.notifyExpiry = true
        tx.respond(200)
        if (info != null) {
            if (!RegEventRules.versionNew(subscription.version, info.version)) {
                event("reg event document discarded: version ${info.version}, local ${subscription.version}")
            } else {
                val gap = RegEventRules.versionGap(subscription.version, info.version)
                subscription.version = info.version
                if (gap) {
                    event("reg event version gap at ${info.version}: refresh")
                    scope.launch { regRefresh(subscription) }
                }
                regDocument(info)
            }
        }
        if (regSubscription !== subscription) return
        if (state.startsWith("terminated")) {
            // RFC 6665 §4.1.3: the subscriber "MUST consider the subscription terminated".
            regSubscription = null
            subscription.refreshToken++
            subscription.refresh?.cancel()
            _status.update { it.copy(regSubscribed = false) }
            event("reg event subscription ended: $state")
            return
        }
        if (expires != null) regScheduleRefresh(subscription, expires)
    }

    /**
     * TS 24.229 §5.1.1.5A and §5.1.1.7: what a reginfo document asks of this client's own contact
     * ([RegEventRules.action]). A shortened registration is renewed "at the appropriate time ... by initiating a
     * reregistration as described in subclause 5.1.1.4": at the §5.1.1.4.1 time for the adjusted expiration time, from
     * the duration of the registration before (the "previous registration"). Nothing during the client's own log-off,
     * whose de-REGISTER ends the registration.
     */
    private suspend fun regDocument(info: RegInfo) {
        if (loggedOff) return
        val own = runCatching { RegEventRules.contactAddress(ua.contactUri()) }.getOrNull() ?: return
        when (val action = RegEventRules.action(info, config.sip.publicUserId, own, registration?.callId) ?: return) {
            is RegEventRules.Action.Shortened -> {
                val delayS = RegEventRules.refreshDelayS(registrationDurationS, action.expires)
                nextRegisterAt = clock() + delayS
                event("registration shortened to ${action.expires} s: reregistration in $delayS s")
            }
            is RegEventRules.Action.Deregistered -> networkDeregistration(action.event)
        }
    }

    /**
     * TS 24.229 §5.1.1.7: the network deregistered this client's public user identity: "the UE shall remove all
     * registration details relating to the respective public user identity" (the next REGISTER is an initial one, with
     * a new Call-ID), and the reg event subscription ends with it. "In case of a "rejected" event attribute, the UE
     * shall release all dialogs related to those public user identities": the calls end ([ServiceHandler.logOff]) while
     * the flow still carries their requests. The subscriptions and the service state go locally: the MC servers removed
     * the binding with the deregistration (TS 24.229 §5.4.1.7 f)). "The UE shall delete all security associations or
     * TLS sessions towards the P-CSCF ... after the server transaction ... pertaining to the received NOTIFY request
     * terminates": the flow closes, the NOTIFY already answered. "In case of a "deactivated" event attribute, the UE
     * shall start the initial registration procedure as described in subclause 5.1.1.2": at once, on a new flow
     * ([start]). After "rejected" or "unregistered" the client stays off until the user logs on ([logOn]).
     */
    private suspend fun networkDeregistration(reason: String) {
        event("deregistered by the network: $reason")
        housekeeping?.cancel()
        registration = null
        regCancel()
        val staysOff = reason != "deactivated"
        if (staysOff) {
            loggedOff = true
            logOnRequest = CompletableDeferred()
        }
        if (reason == "rejected") handlers.forEach { runCatching { it.logOff() } }
        dropServiceState()
        _status.update { it.copy(registered = false, networkDeregistered = reason, loggedOff = staysOff || it.loggedOff,
            offlineSince = null, nextRetryAt = null) }
        if (!staysOff) reconnectNow.complete(Unit)
        ua.flow?.close(IllegalStateException("deregistered by the network ($reason)"))
    }

    /**
     * The subscriptions and service state the MC servers dropped with a network deregistration: ended locally (their
     * final NOTIFYs answered 200), the publications forgotten (a new service authorisation follows a new
     * registration), the MCVideo CSK with them (TS 33.180 §9: a new CSK with the new authorisation).
     */
    private fun dropServiceState() {
        for (channel in aliasChannels.values) {
            channel.request?.callId?.let(endingSubscriptions::add)
            channel.dialog = null; channel.request = null
            channel.state.update { it.copy(subscribed = false) }
        }
        for (subscription in subscriptions.values) endingSubscriptions.add(subscription.request.callId)
        subscriptions.clear()
        allProcedures.forEach { it.drop() }
        dropDocumentSubscriptions()
        authEtags.clear(); affiliationEtags.clear()
        dropCsks()
        for (service in McService.entries) updateService(service) { ServiceState() }
        admitted = false
        videoAdmitted = false
        dataAdmitted = false
    }

    // Migration (TS 24.379 §7A.2, TS 33.180 §5.1.4.2), as the Linux client's core/migration.cpp.

    /** The partner system this client is in, away from the user's own; null in the user's own system. */
    val migration: ClientConfig.Migration? get() = config.mcptt?.migration

    /** The partner system authorised the user, since the last log-off: no REGISTER for migration is due. */
    @Volatile private var admitted = false
    /** The same for MCVideo (TS 24.281 §7A.2.1), which has a REGISTER of its own after MCPTT's. */
    @Volatile private var videoAdmitted = false
    /** And for MCData (TS 24.282 §7A.2.1). */
    @Volatile private var dataAdmitted = false
    private val _refusal = CompletableDeferred<String>()
    /** Completed with the reason when the partner system does not admit the user: the app then returns to the user's own. */
    val refusal: Deferred<String> get() = _refusal

    private fun notAdmitted(reason: String) { if (_refusal.complete(reason)) event("not admitted by ${migration?.domain}: $reason") }

    /** The partner system [domain] of the user profile, which must let the user migrate there; throws the reason if not. */
    fun migratablePartner(domain: String): MigratablePartner {
        if (migration != null) throw IllegalStateException("the user has migrated: return first")
        val partner = profile?.migratablePartners?.firstOrNull { it.domain == domain }
            ?: throw IllegalStateException("the user profile does not allow migration to $domain")
        if (!partner.complete) throw IllegalStateException("the partner system's configuration is incomplete")
        return partner
    }

    /**
     * TS 33.180 §5.1.4.2: a security token of the user's own IdMS for the partner's, and with it the partner's tokens,
     * for MCPTT and, with [video] and [data], MCVideo and MCData; [http] reaches the partner's IdMS. The user is still in their own system.
     */
    suspend fun partnerTokens(partner: MigratablePartner, http: HttpClient, video: Boolean = false, data: Boolean = false): Tokens {
        val services = listOfNotNull("ptt", "video".takeIf { video }, "data".takeIf { data })
        val there = IdmsClient(http, partner.issuer, partner.clientId, config.idms.redirectUri,
            IdmsClient.scope(services, if (config.security == null) emptyList() else services), clock)
        return there.partnerTokens(idms.securityToken(requireToken(), "${partner.issuer}/token"))
    }

    /** [authorise], in a partner system after the REGISTER for migration; there a refusal ends the attempts ([refusal]). */
    private suspend fun admit(service: McService): Boolean {
        if (service == McService.MCVIDEO && config.mcvideo?.migration != null && !videoAdmitted) return admitBeside(service)
        if (service == McService.MCDATA && config.mcdata?.migration != null && !dataAdmitted) return admitBeside(service)
        if (migration == null || service != McService.MCPTT || admitted) return authorise(service)
        if (notStarted(service) == null) registerForMigration()
        try {
            return authorise(service).also { if (it) admitted = true }
        } catch (e: AuthorisationRefused) {
            notAdmitted("service authorization: ${e.status}" + (e.warning?.let { " ($it)" } ?: ""))
            throw e
        }
    }

    /**
     * TS 24.281 §7A.2.1 and TS 24.282 §7A.2.1: as [admit], for MCVideo or MCData: a refusal leaves the user in the partner
     * system without that service, who is told why ([ClientStatus.migrationWithoutMcvideo],
     * [ClientStatus.migrationWithoutMcdata]); it is tried again as any service ([retryService]).
     */
    private suspend fun admitBeside(service: McService): Boolean {
        val video = service == McService.MCVIDEO
        if (if (video) _status.value.mcvideoMigrationDeauthorised else _status.value.mcdataMigrationDeauthorised) return false
        fun without(reason: String?) = _status.update { if (video) it.copy(migrationWithoutMcvideo = reason) else it.copy(migrationWithoutMcdata = reason) }
        try {
            if (notStarted(service) == null) registerForMigration(service)
            return authorise(service).also { if (it) {
                if (video) videoAdmitted = true else dataAdmitted = true
                without(null)
            } }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = if (e is AuthorisationRefused) "service authorization: ${e.status}" + (e.warning?.let { " ($it)" } ?: "") else e.message ?: "$e"
            event("migration without ${if (video) "MCVideo" else "MCData"}: $reason")
            without(reason)
            throw e
        }
    }

    /**
     * TS 24.379 §7A.2.1, TS 24.281 §7A.2.1 and TS 24.282 §7A.2.1: the REGISTER for migration service authorisation: the
     * partner IdMS's access token, the user's ID of the service in their own system and the index of the profile selected there, with the CSK when protection is used
     * (encrypted and signed under it, [SignallingProtection]). The service authorisation that follows (§7.2.2) waits in
     * the server for the user's own system, and carries a CSK of its own (an I_MESSAGE is accepted once).
     */
    private suspend fun registerForMigration(service: McService = McService.MCPTT) {
        val own = service == McService.MCPTT
        val migration = when (service) {
            McService.MCPTT -> migration; McService.MCVIDEO -> config.mcvideo?.migration; McService.MCDATA -> config.mcdata?.migration
        } ?: return
        if (imsAka != null) {
            // The registrar's reregistrations carry no body ([authorisesByRegister]).
            if (own) notAdmitted("registration: migration needs SIP digest, not IMS AKA")
            throw IllegalStateException("no REGISTER for migration with IMS AKA")
        }
        setPhase("registering-for-migration")
        val token = requireToken()
        dropCsk(service)
        if (keyed(service)) provisionOwnKeys(service, token)
        val primary = migration.primaryId
        val index = migration.profileIndex
        val info = when (service) {
            McService.MCPTT -> Part(McpttInfo.CONTENT_TYPE,
                McpttInfo(accessToken = token, requestUri = primary, selectedProfileIndex = index).encode().toByteArray())
            McService.MCVIDEO -> Part(McvideoInfo.CONTENT_TYPE,
                McvideoInfo(accessToken = token, requestUri = primary, selectedProfileIndex = index).encode().toByteArray())
            McService.MCDATA -> Part(McdataInfo.CONTENT_TYPE,
                McdataInfo(accessToken = token, requestUri = primary, selectedProfileIndex = index).encode().toByteArray())
        }
        val (request, response) = sendRegister(registerExpires(), listOfNotNull(info,
            cskUploads[service]?.let { Part("application/mikey", it.toByteArray()) }))
        dropCsk(service)
        if (!response.isSuccess) {
            if (own) notAdmitted("registration: ${response.status} ${response.reason}")
            throw IllegalStateException("REGISTER for migration: ${response.status} ${response.reason}")
        }
        registered(request, response, registerExpires())
        event("registered for migration to ${migration.domain} (${service.name})")
    }

    private fun dropCsk(service: McService) { csks.remove(service); cskUploads.remove(service) }

    /**
     * TS 24.379 §7A.2.3: the user's own system no longer counts the user as migrated (signed in there on another device,
     * for example): the client is deauthorised here, and logs off. 403 when it names someone else. False: another MESSAGE.
     */
    private suspend fun migrationDeauthorisation(tx: ServerTransaction): Boolean {
        if (videoMigrationDeauthorisation(tx) || dataMigrationDeauthorisation(tx)) return true
        val info = Multipart.parse(tx.request.contentType, tx.request.body).firstOrNull { it.mediaType == McpttInfo.CONTENT_TYPE }
            ?.let { runCatching { McpttInfo.parse(it.text) }.getOrNull() }
        if (info?.reqType != MIGRATION_DEAUTHORISATION) return false
        val migration = migration
        if (migration == null || info.partnerMcpttId != config.mcptt?.userId || info.primaryMcpttId != migration.primaryId) {
            tx.respond(403)
            return true
        }
        tx.respond(200)
        event("deauthorised from migration service by the user's own system")
        _status.update { it.copy(migrationDeauthorised = true) }
        scope.launch { if (!loggedOff) runCatching { logOff() }.onFailure { event("log-off: ${it.message}") } }
        return true
    }

    /** TS 24.281 §7A.2.3: the same for MCVideo: that service ends here; MCPTT has a notification of its own. */
    private suspend fun videoMigrationDeauthorisation(tx: ServerTransaction): Boolean {
        val info = Multipart.parse(tx.request.contentType, tx.request.body).firstOrNull { it.mediaType == McvideoInfo.CONTENT_TYPE }
            ?.let { runCatching { McvideoInfo.parse(it.text) }.getOrNull() }
        if (info?.reqType?.trim() != MIGRATION_DEAUTHORISATION) return false
        val migration = config.mcvideo?.migration
        if (migration == null || info.partnerId != config.mcvideo?.userId || info.primaryId != migration.primaryId) {
            tx.respond(403)
            return true
        }
        tx.respond(200)
        event("deauthorised from MCVideo migration service by the user's own system")
        videoAdmitted = false
        _status.update { it.copy(mcvideoMigrationDeauthorised = true) }
        scope.launch {
            if (loggedOff) return@launch
            videoService?.leaveCalls()
            authEtags.remove(McService.MCVIDEO); affiliationEtags.remove(McService.MCVIDEO)
            updateService(McService.MCVIDEO) { ServiceState(refused = "MCVIDEO not authorised: the user's own system ended the migration") }
        }
        return true
    }

    /** TS 24.282 §7A.2.3: the same for MCData. */
    private suspend fun dataMigrationDeauthorisation(tx: ServerTransaction): Boolean {
        val info = Multipart.parse(tx.request.contentType, tx.request.body).firstOrNull { it.mediaType == McdataInfo.CONTENT_TYPE }
            ?.let { runCatching { McdataInfo.parse(it.text) }.getOrNull() }
        if (info?.requestType?.trim() != MIGRATION_DEAUTHORISATION) return false
        val migration = config.mcdata?.migration
        if (migration == null || info.partnerId != config.mcdata?.userId || info.primaryId != migration.primaryId) {
            tx.respond(403)
            return true
        }
        tx.respond(200)
        event("deauthorised from MCData migration service by the user's own system")
        dataAdmitted = false
        _status.update { it.copy(mcdataMigrationDeauthorised = true) }
        scope.launch {
            if (loggedOff) return@launch
            for (handler in handlers) runCatching {
                when (handler) {
                    is org.openmcx.client.mcdata.McdataMediaService -> handler.close()
                    is org.openmcx.client.mcdata.IpconService -> handler.close()
                }
            }
            authEtags.remove(McService.MCDATA); affiliationEtags.remove(McService.MCDATA)
            updateService(McService.MCDATA) { ServiceState(refused = "MCDATA not authorised: the user's own system ended the migration") }
        }
        return true
    }

    /** The user's profiles of [service] other than the active one that name partner systems, with their indexes. */
    private suspend fun otherProfiles(service: McService): List<Pair<Int, List<MigratablePartner>>> {
        val user = when (service) {
            McService.MCPTT -> config.mcptt?.userId
            McService.MCVIDEO -> config.mcvideo?.userId
            McService.MCDATA -> config.mcdata?.userId
        } ?: return emptyList()
        val token = requireToken()
        // No document lists the user's profiles: they are asked for by their index (TS 24.484 §8.3.1A).
        return (1..8).filter { it != profileIndexOf(service) }.mapNotNull { index ->
            runCatching {
                MigratablePartner.ofProfile(org.openmcx.client.body.Xml.parse(documents.serviceProfile(service.name.lowercase(), user, index, token)), service)
            }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { index to it }
        }
    }

    /** The partner systems of the active MCPTT user profile, then, with [others], those of the user's other ones, for [MigrationChoice]. */
    suspend fun partnerSystems(others: Boolean): List<MigrationChoice.System> =
        (profile?.migratablePartners.orEmpty() + if (others) otherProfiles(McService.MCPTT).flatMap { it.second } else emptyList())
            .groupBy { it.domain }.map { (domain, entries) -> MigrationChoice.System(domain, entries.flatMap { it.configuration.networks }.distinct()) }

    /**
     * TS 24.484 §4.2.2.1.2.3: the user profile that permits migration to the partner system [domain]: the active one, else
     * the first of the user's others, which is selected; its index goes into the request for migration. The same for
     * MCVideo and MCData; without such a profile the user migrates without the service.
     */
    suspend fun selectProfilesFor(domain: String) {
        suspend fun select(service: McService, active: List<MigratablePartner>?) {
            if (active.orEmpty().any { it.domain == domain }) return
            otherProfiles(service).firstOrNull { (_, partners) -> partners.any { it.domain == domain } }?.let { selectProfile(service, it.first) }
        }
        select(McService.MCPTT, profile?.migratablePartners)
        if (profile?.migratablePartners.orEmpty().none { it.domain == domain }) return
        for ((service, active) in listOf(McService.MCVIDEO to videoService?.profile?.migratablePartners, McService.MCDATA to mcdataProfile?.migratablePartners))
            if (if (service == McService.MCVIDEO) videoService != null else config.mcdata != null)
                runCatching { select(service, active) }.onFailure { event("${service.name} user profile for $domain: ${it.message}") }
    }

    /** The partner system [domain] of the MCData user profile, or null: the user migrates without MCData. */
    fun dataMigratablePartner(domain: String): MigratablePartner? = mcdataProfile?.migratablePartners?.firstOrNull { it.domain == domain }

    private val videoService get() = handlers.filterIsInstance<org.openmcx.client.mcvideo.McvideoService>().firstOrNull()

    /** The partner system [domain] of the MCVideo user profile, or null: the user migrates without MCVideo. */
    fun videoMigratablePartner(domain: String): MigratablePartner? = videoService?.profile?.migratablePartners?.firstOrNull { it.domain == domain }

    internal fun videoMigratable(partners: List<MigratablePartner>) = _status.update { it.copy(mcvideoMigratableSystems = partners.map { p -> p.domain }) }

    // Service authorisation: PUBLISH poc-settings (TS 24.379 §7.2.2, TS 24.282 §7.2.2).

    internal fun psi(service: McService) = when (service) {
        McService.MCPTT -> config.mcptt!!.psi; McService.MCDATA -> config.mcdata!!.psi; McService.MCVIDEO -> config.mcvideo!!.psi
    }
    internal fun icsi(service: McService) = when (service) { McService.MCPTT -> Icsi.MCPTT; McService.MCDATA -> Icsi.MCDATA; McService.MCVIDEO -> Icsi.MCVIDEO }
    internal fun ownId(service: McService) = when (service) {
        McService.MCPTT -> config.mcptt!!.userId; McService.MCDATA -> config.mcdata!!.userId; McService.MCVIDEO -> config.mcvideo!!.userId
    }
    fun contactFor(service: McService) = "<${ua.contactUri()}>" + when (service) {
        McService.MCPTT -> Icsi.mcpttContactTags; McService.MCDATA -> Icsi.mcdataContactTags; McService.MCVIDEO -> Icsi.mcvideoContactTags
    }

    internal fun infoPart(service: McService, token: String? = null, requestUri: String? = null, withClientId: Boolean = true): Part {
        val clientId = if (withClientId) config.clientId else null
        return when (service) {
            McService.MCPTT -> Part(McpttInfo.CONTENT_TYPE, McpttInfo(accessToken = token, requestUri = requestUri, clientId = clientId).encode().toByteArray())
            McService.MCDATA -> Part(McdataInfo.CONTENT_TYPE, McdataInfo(accessToken = token, requestUri = requestUri, clientId = clientId).encode().toByteArray())
            McService.MCVIDEO -> Part(McvideoInfo.CONTENT_TYPE, McvideoInfo(accessToken = token, requestUri = requestUri, clientId = clientId).encode().toByteArray())
        }
    }

    internal fun serviceRequest(service: McService, method: String, event: String, parts: List<Part>): SipRequest {
        val request = ua.newRequest(method, psi(service), NameAddr(psi(service)))
        val (type, body) = Multipart.encode(parts)
        request.headers.add("P-Preferred-Service", icsi(service)).add("Event", event)
        request.headers.add("Content-Type", type)
        return SipRequest(request.method, request.uri, request.headers, body)
    }

    /**
     * TS 33.180 clause 5.3.2: through the home HTTP proxy "the TrK shall be used" (`kms_via_proxy`): a keyed service whose
     * MC service user ID has no TrK cannot get its keys, so it is not started (the others are), with the reason.
     */
    private fun transportKeyRefusal(service: McService): String? {
        val security = config.security ?: return null
        if (!security.kmsViaProxy || !keyed(service) || transportKeys(ownId(service))?.trk != null) return null
        return "${service.name} not started: its key management server is reached through the HTTP proxy, which needs a " +
            "transport key this app does not hold for ${ownId(service)}"
    }

    /**
     * Why [service] is not started (its service configuration unknown, protection without key management, or no TrK
     * for a KMS through the proxy); null if it may.
     */
    private fun notStarted(service: McService): String? = configurationRefusal(service) ?: transportKeyRefusal(service)

    /**
     * TS 24.379 §6.6.2.3.1 and §6.6.3.3.1 (TS 24.281 the same, TS 24.282 §6.5.2.3.1 and §6.5.3.3.1): the service
     * configuration document decides the signalling protection; one that could not be read leaves it unknown, and no
     * XML body of the service may go out then ([SignallingProtection]): the service is not started. One that asks for
     * protection needs the service's CSK, so a client configured without a key management server does not start it.
     */
    private fun configurationRefusal(service: McService): String? {
        serviceProtection[service.name.lowercase()] ?: return "${service.name} not started: its service configuration could not be read"
        if (config.security == null && protection.required(service))
            return "${service.name} not started: the system requires signalling protection, and no key management server is configured"
        return null
    }

    /**
     * The service authorisation; false (and the reason in the service's state) when the service is not started. A
     * renewal (the service authorised, its publication held) carries a new CSK ([renewalCsk]),
     * one that outlives [cskOutliveUnix] for the client's renewal of a CSK before its Expiry time ([renewDueCsks]).
     */
    private suspend fun authorise(service: McService, cskOutliveUnix: Long = 0): Boolean {
        notStarted(service)?.let { reason ->
            updateService(service) { it.copy(authorised = false, refused = reason) }
            event(reason)
            return false
        }
        setPhase("authorising-${service.name.lowercase()}")
        val token = tokens?.accessToken ?: throw IllegalStateException("no access token")
        val answerMode = answerModeOf(service)
        if (keyed(service)) provisionOwnKeys(service, token)
        // TS 24.379, TS 24.281 and TS 24.282 clause 7.2.2 step 3: the CSK goes to the server with each authorisation,
        // in application/mikey, a renewal's a new one ([renewalCsk]).
        val renewal = serviceState(service).authorised && (authEtags[service] != null || serviceState(service).byRegister)
        if (renewal && keyed(service) && csks[service] != null && cskUploads[service] == null)
            // Never one that expires before the CSK it replaces (a token renewal near the end of the key period
            // would otherwise get a CSK the server renews again at once).
            renewalCsk(service, maxOf(cskOutliveUnix, csks[service]?.properties?.expiry ?: 0))
        if (authorisesByRegister()) return authoriseByRegister(service, token, renewal)
        val parts = { listOfNotNull(infoPart(service, token = token), Part(PocSettings.CONTENT_TYPE, pocSettings(service, answerMode).toByteArray()),
            cskUploads[service]?.let { Part("application/mikey", it.toByteArray()) }) }
        var request = serviceRequest(service, "PUBLISH", "poc-settings", parts()).also { it.headers.add("Expires", "4294967295") }
        authEtags[service]?.let { request.headers.add("SIP-If-Match", it) }
        var response = ua.send(request)
        if (response.status == 412) {
            // The server lost our publication (a restart): authorise afresh, then everything after it again. Its CSK
            // went with it, and an I_MESSAGE is accepted once only (RFC 3830 replay protection): upload a new CSK.
            event("${service.name}: the server no longer holds this client's service authorisation (412)")
            authEtags.remove(service)
            bindingLost(service)
            if (keyed(service)) { csks.remove(service); cskUploads.remove(service); provisionOwnKeys(service, token) }
            request = serviceRequest(service, "PUBLISH", "poc-settings", parts()).also { it.headers.add("Expires", "4294967295") }
            response = ua.send(request)
        }
        // The server answered: the CSK the upload replaced is no longer accepted for received XML (MCData: soon).
        authorisationAnswered(service, response.isSuccess)
        // §7.2.2: not authorised; this service is tried again after a growing delay, on the same registration
        // ([refuseService]). A 486 (§7.3.3 steps 3a and 3b,
        // warning 164, MCVideo 166, MCData 228) means the user is authorised on another client: the retry succeeds
        // once that one logs off or its authorisation ends. A refused request may still have spent its CSK upload (the
        // server opens it first): the retry uploads a new CSK.
        if (!response.isSuccess && cskUploads[service] != null) csks.remove(service)
        if (!response.isSuccess) throw AuthorisationRefused("${service.name} service authorisation: ${response.status} ${response.reason}" +
            (response.headers["Warning"]?.let { " ($it)" } ?: ""), response.status, response.headers["Retry-After"], response.headers["Warning"])
        response.headers["SIP-ETag"]?.let { authEtags[service] = it }
        cskUploads.remove(service) // the server has the CSK
        if (service == McService.MCDATA && !renewal) mcdataLastGroup = null
        updateService(service) { it.copy(authorised = true, refused = null, authorisations = it.authorisations + 1) }
        event("${service.name} authorised")
        return true
    }

    /**
     * Services whose affiliation status subscription, affiliation or functional alias subscription the server no longer
     * holds, to be made again ([restoreServices]): the client is not "ready" before that.
     */
    private val bindingsLost: MutableSet<McService> = ConcurrentHashMap.newKeySet()
    @Volatile private var restoreRetryAt = 0L

    /**
     * The server lost what it held of [service] for this client (its restart, or the end of the authorisation, TS 24.379
     * §7.3.5): with the publication went the affiliation and its status subscription (§9.2.1), and the alias one.
     */
    private fun bindingLost(service: McService) {
        bindingsLost += service
        restoreRetryAt = 0
        affiliationEtags.remove(service)
        subscriptions.remove(service)?.let { endingSubscriptions.add(it.request.callId) }
        updateService(service) { it.copy(affiliations = emptyMap()) }
        aliasChannels[service]?.let { channel ->
            channel.request?.callId?.let(endingSubscriptions::add)
            channel.dialog = null; channel.request = null
            channel.state.update { it.copy(subscribed = false) }
        }
    }

    /**
     * The subscription and the affiliation of the services in [bindingsLost], once authorised again, as after the first
     * authorisation ([bringUpAuthorised]; as the Linux client's authorization_lost). A failure is shown and tried again
     * after [ClientRules.CSK_RENEWAL_RETRY_S].
     */
    private suspend fun restoreServices() {
        if (loggedOff || signedOut || clock() < restoreRetryAt) return
        for (service in bindingsLost.toList()) {
            if (!serviceState(service).authorised) continue // its retry brings all of it up ([retryService])
            try {
                bringUpAuthorised(service, wantedGroups(service))
                event("${service.name} affiliation restored")
                if (bindingsLost.isEmpty()) _status.update { it.copy(lastError = null) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError("${service.name} affiliation not restored: ${e.message}")
                restoreRetryAt = clock() + ClientRules.CSK_RENEWAL_RETRY_S
            }
        }
    }

    /** "ready", unless a service's affiliation is still to be restored. */
    private fun settled() = setPhase(bindingsLost.firstOrNull { serviceState(it).authorised }?.let { "restoring-${it.name.lowercase()}" } ?: "ready")

    /**
     * TS 24.379 §7.1 ("based on implementation"), as the Linux client's `mcptt.authorise_by_register`: the services are
     * authorised in a REGISTER (`mcptt.authorise_by_register`, off by default). Not with IMS AKA, whose reregistrations
     * the registrar challenges over the security associations ([ImsAkaRegistrar]) without a body: there the PUBLISH.
     */
    private fun authorisesByRegister(): Boolean = config.mcptt?.authoriseByRegister == true && imsAka == null

    /**
     * TS 24.379, TS 24.281 and TS 24.282 §7.2.1 (the SIP core passes the body to the server in a third-party REGISTER,
     * §7.3.2): a REGISTER on the existing registration whose body is the service's info with the access token and the
     * client ID (steps 1), 2); with protection enabled encrypted and signed under the CSK, [SignallingProtection]) and
     * the CSK upload (application/mikey, protection step 1)), one REGISTER per service as the Linux client (§7.1 asks for
     * a single REGISTER with a body per service; the services are authorised one after the other here). A REGISTER
     * carries no service settings: after the first authorisation the MCPTT and MCVideo settings are set by the
     * settings-only PUBLISH of §7.2.3 ("to set ... the MCPTT service settings"), whose entity-tag the log-off names
     * (§7.2.1A NOTE 3); MCData has none (TS 24.282 §7.2.3 is for its settings only). A renewal (a renewed access token)
     * is a REGISTER again with a new CSK ([renewalCsk]). The 200 (OK) is the registrar's: a server that refuses the
     * third-party REGISTER cannot tell the client (TS 24.229 §5.4.1.7).
     */
    private suspend fun authoriseByRegister(service: McService, token: String, renewal: Boolean): Boolean {
        val parts = listOfNotNull(infoPart(service, token = token), cskUploads[service]?.let { Part("application/mikey", it.toByteArray()) })
        event("${service.name} service authorisation by REGISTER (§7.2.1)")
        val (request, response) = sendRegister(registerExpires(), parts)
        authorisationAnswered(service, response.isSuccess)
        if (!response.isSuccess && cskUploads[service] != null) csks.remove(service)
        if (!response.isSuccess) throw AuthorisationRefused("${service.name} service authorisation by REGISTER: ${response.status} ${response.reason}" +
            (response.headers["Warning"]?.let { " ($it)" } ?: ""), response.status, response.headers["Retry-After"])
        registered(request, response, registerExpires())
        cskUploads.remove(service)
        if (service == McService.MCDATA && !renewal) mcdataLastGroup = null
        updateService(service) { it.copy(authorised = true, refused = null, authorisations = it.authorisations + 1, byRegister = true) }
        event("${service.name} authorised by REGISTER")
        if (!renewal) proceduresOf(service)?.let { procedures ->
            // The registrar's 200 (OK) may come before the server has the third-party REGISTER: a refused PUBLISH is
            // sent again, a few times.
            for (attempt in 1..SETTINGS_AFTER_REGISTER_ATTEMPTS) {
                val outcome = procedures.settingsPublish()
                event("${service.name} service settings after the authorisation by REGISTER (§7.2.3): ${outcome.status}")
                if (outcome.status in 200..299 || attempt == SETTINGS_AFTER_REGISTER_ATTEMPTS) break
                delay(SETTINGS_AFTER_REGISTER_RETRY_MS)
            }
        }
        return true
    }

    /**
     * The current answer mode of [service] (TS 24.379 §7.2.3 4) a)): the user's ([setAnswerMode]), else the configured
     * one; null for MCData, whose settings have none.
     */
    fun answerModeOf(service: McService): String? = answerModes[service] ?: when (service) {
        McService.MCPTT -> config.mcptt?.answerMode; McService.MCVIDEO -> config.mcvideo?.answerMode; McService.MCDATA -> null
    }
    private val answerModes = ConcurrentHashMap<McService, String>()

    /** The answer mode the user chose for [service] ("automatic" or "manual"), sent with its next service settings. */
    fun setAnswerMode(service: McService, mode: String) {
        require(mode == "automatic" || mode == "manual") { "answer mode automatic|manual" }
        answerModes[service] = mode
    }

    /**
     * The poc-settings of this client for [service] (TS 24.379 §7.2.3 4), §7.2.2): the answer mode, the selected user
     * profile's "user-profile-index" ([profileIndexOf], TS 24.484 §7.2.2.1) and <multiplex-support>.
     */
    internal fun pocSettings(service: McService, answerMode: String? = answerModeOf(service)): String =
        PocSettings.encode(config.clientId, answerMode, profileIndexOf(service))

    /** RFC 3903: the entity-tag of the service's poc-settings publication (the service authorisation's, §7.2.2). */
    internal fun settingsEtag(service: McService): String? = authEtags[service]
    internal fun settingsEtag(service: McService, etag: String?) { if (etag == null) authEtags.remove(service) else authEtags[service] = etag }

    /**
     * TS 24.379 §7.2.1A NOTE 3 (§7.3.5 at the server): the removal of the service settings (a settings-only PUBLISH
     * with Expires 0) logs the client off the service, its affiliations removed with them.
     */
    internal fun settingsRemoved(service: McService) {
        authEtags.remove(service); affiliationEtags.remove(service)
        subscriptions.remove(service)?.let { endingSubscriptions.add(it.request.callId) }
        updateService(service) { ServiceState(refused = "${service.name} settings removed: logged off the service") }
        event("${service.name} service settings removed: logged off the service")
    }

    // Configuration management and group document subscriptions (TS 24.484 §6.3.13.2.2, TS 24.481 §6.3.13.2.1).

    /**
     * A request of the configuration subscription (its SUBSCRIBE, a NOTIFY or answer in its dialog) while the MCPTT
     * service configuration is not known yet: it passes the start gate ([configurationRefusal]), which would otherwise
     * stop the subscription that brings that document. The subscription is sent without XML protection
     * ([SignallingProtection]: identity hiding, TS 24.484 §6.3.13.2.2 d), is not applied, as the Linux client).
     */
    private fun configurationPending(request: SipRequest): Boolean =
        serviceProtection["mcptt"] == null && configSubscription?.request?.callId == request.callId

    /** The MCPTT documents are read when the configuration subscription's NOTIFY comes, not at sign-in. */
    private fun documentsOnNotify() = config.mcptt?.let { it.documentsOnNotify && it.subscribeConfiguration } == true

    /** The group documents of the MCPTT groups come with a group document subscription. */
    private fun groupDocumentsSubscribed() = config.mcptt?.let { it.subscribeGroupDocuments && it.gmsSubscriptionPsi != null } == true

    /**
     * The initial SUBSCRIBE to [uri] for [entries] (TS 24.484 §6.3.13.2.2, TS 24.481 §6.3.13.2.1, both "according
     * to ... IETF RFC 5875"): items b) 1) / a) the resource list, c) the mcptt-info body with the access token, e) the
     * MCPTT ICSI in P-Preferred-Service, f) the MCPTT ICSI in the Contact. Event xcap-diff, Expires of RFC 5875 §4.5.
     * Item d) 2) (identity hiding of the configuration subscription): the CSK's I_MESSAGE [mikey] in an
     * application/mikey body; the protection of item d) 1) is applied as the request is sent ([SignallingProtection]).
     * The group document subscription is sent without identity hiding, as the Linux client's.
     */
    private fun documentSubscription(uri: String, entries: List<String>, token: String, mikey: String? = null): DocumentSubscription {
        val request = ua.newRequest("SUBSCRIBE", uri, NameAddr(uri))
        val (type, body) = Multipart.encode(listOfNotNull(infoPart(McService.MCPTT, token = token),
            Part(ResourceLists.CONTENT_TYPE, DocumentSubscriptions.resourceList(entries).toByteArray()),
            mikey?.let { Part("application/mikey", it.toByteArray()) }))
        request.headers.add("P-Preferred-Service", icsi(McService.MCPTT)).add("Event", DocumentSubscriptions.EVENT)
            .add("Accept", DocumentSubscriptions.ACCEPT).add("Contact", contactFor(McService.MCPTT))
            .add("Expires", DocumentSubscriptions.EXPIRES_SECONDS.toString()).add("Content-Type", type)
        return DocumentSubscription(SipRequest(request.method, request.uri, request.headers, body), entries)
    }

    /**
     * Sends [subscription]'s SUBSCRIBE; the final status, the dialog and the expiry (RFC 6665 §4.1.2.1: the 2xx's
     * Expires, else the one asked for). A refused SUBSCRIBE creates no subscription (§4.1.2.1).
     */
    private suspend fun send(subscription: DocumentSubscription, what: String): Int {
        val response = runCatching { ua.send(subscription.request) }.getOrElse { event("$what: ${it.message}"); return 0 }
        if (!response.isSuccess) { event("$what refused: ${response.status} ${response.reason}"); return response.status }
        subscription.dialog = runCatching { Dialog.fromResponse(ua.lastSent[subscription.request.callId] ?: subscription.request, response) }.getOrNull()
        val granted = response.headers["Expires"]?.trim()?.toLongOrNull() ?: DocumentSubscriptions.EXPIRES_SECONDS
        subscription.expiresAt = if (granted > 0) clock() + granted else 0
        event("$what: ${response.status}, $granted s")
        return response.status
    }

    /**
     * TS 24.484 §6.3.13.2.2: one SUBSCRIBE for the user's UE configuration, user profile and MCPTT service configuration,
     * to the CMS subscription proxy PSI (b) 2), configured, else the MCPTT server's PSI). True when accepted.
     */
    private suspend fun subscribeConfiguration(token: String): Boolean {
        val mcptt = config.mcptt ?: return false
        val entries = configurationEntries() ?: return false
        // Item d) 2): with identity hiding, "an application/mikey MIME body with the CSK as specified in 3GPP TS 24.379"
        // (TS 24.379 §7.2.2 step 3: the MIKEY-SAKKE I_MESSAGE of TS 33.180 §5.4), a CSK of this subscription, to the
        // MCPTT server whose PSI fronts the CMS and whose identity opens it. No CSK without the identity keys of the
        // MCPTT ID: the subscription is not sent then, never with the access token and the documents in the clear.
        var hiding: Pair<KeyMessage, String>? = null
        if (mcptt.cmsIdentityHiding) {
            hiding = runCatching { identityKeys(McService.MCPTT, token)?.makeCsk(mcptt.psi) }.getOrElse {
                event("configuration subscription with identity hiding: ${it.message}"); return false
            } ?: run { event("configuration subscription with identity hiding: no key management configured"); return false }
        }
        val subscription = documentSubscription(mcptt.cmsSubscriptionPsi ?: mcptt.psi, entries, token, hiding?.second)
        configCsk?.let { configCskReplaced = it }
        configCsk = hiding?.let { subscription.request.callId to it.first }
        hiding?.let { event("configuration subscription with identity hiding: CSK %08x".format(it.first.csbId)) }
        configSubscription = subscription
        val status = send(subscription, "configuration subscription")
        _status.update { it.copy(configurationSubscription = status) }
        val accepted = status in 200..299
        if (!accepted && configSubscription === subscription) configSubscription = null
        return accepted
    }

    /**
     * TS 24.481 §6.3.13.2.1: one SUBSCRIBE for the group documents of the MCPTT groups, to the GMS-URI (b)); with
     * identity hiding (d)) a CSK of its own ([groupSubscriptionCsk]), or none sent.
     */
    private suspend fun subscribeGroupDocuments(token: String) {
        val mcptt = config.mcptt ?: return
        val uri = mcptt.gmsSubscriptionPsi ?: run { event("group document subscription: no GMS-URI configured"); return }
        val groups = mcptt.groups.ifEmpty { profile?.groups ?: emptyList() }.distinct()
        if (groups.isEmpty()) return
        val hiding = runCatching { groupSubscriptionCsk(token) }.getOrElse {
            event("group document subscription with identity hiding: ${it.message}"); return
        }
        val subscription = documentSubscription(uri, DocumentSubscriptions.groupEntries(groups), token, hiding?.second)
        hiding?.let { holdGroupSubscriptionCsk(subscription.request.callId, it.first) }
        groupDocSubscriptions[subscription.request.callId] = subscription
        val status = send(subscription, "group document subscription for $groups")
        _status.update { it.copy(groupDocumentSubscription = status) }
        if (status !in 200..299) {
            groupDocSubscriptions.remove(subscription.request.callId)
            groupSubscriptionCsks.remove(subscription.request.callId)
        }
    }

    /**
     * TS 24.481 §6.3.13.2.1 p2 d) "if identity hiding is required" ([ClientConfig.Mcptt.gmsIdentityHiding]): "2) shall
     * include an application/mikey MIME body with the CSK as specified in 3GPP TS 24.379" (TS 24.379 §7.2.2 step 3: the
     * MIKEY-SAKKE I_MESSAGE of TS 33.180 §5.4), a CSK for the initial SUBSCRIBE of a group document or GKTP subscription,
     * to the MCPTT server whose identity opens it for the GMS subscription proxy function, as the configuration
     * subscription's: the CSK and the base64 I_MESSAGE; null without identity hiding. "1)": the mcptt-info and
     * resource-lists are protected under it as they are sent, once it is held for the Call-ID
     * ([holdGroupSubscriptionCsk], [SignallingProtection]). Throws without the identity keys of the MCPTT ID: the
     * SUBSCRIBE is then not sent, never with the access token and the group IDs in the clear.
     */
    internal suspend fun groupSubscriptionCsk(token: String): Pair<KeyMessage, String>? {
        val mcptt = config.mcptt ?: return null
        if (!mcptt.gmsIdentityHiding) return null
        return identityKeys(McService.MCPTT, token)?.makeCsk(mcptt.psi) ?: throw KeyError("no key management configured")
    }

    /** The CSK of a group document or GKTP subscription with identity hiding, held for its dialog's Call-ID. */
    internal fun holdGroupSubscriptionCsk(callId: String, csk: KeyMessage) {
        groupSubscriptionCsks[callId] = csk
        event("group subscription with identity hiding: CSK %08x".format(csk.csbId))
    }

    /** A refused GKTP subscription's CSK (RFC 6665 §4.1.2.1: no subscription). */
    internal fun dropGroupSubscriptionCsk(callId: String) { groupSubscriptionCsks.remove(callId) }

    /**
     * With `documents_on_notify`: the configuration subscription, then its first NOTIFY and the documents it names,
     * before the service authorisation (TS 37.579-1 table 5.3.2.5.1-1 NOTE 1: the PUBLISH follows the user profile).
     * A refusal fails the start-up, which is tried again ([start]).
     */
    private suspend fun configureFromNotify(lifeline: CompletableDeferred<Throwable?>) {
        val token = tokens?.accessToken ?: throw IllegalStateException("no access token")
        val read = CompletableDeferred<Unit>()
        configurationRead = read
        try {
            setPhase("configuring")
            if (!subscribeConfiguration(token)) throw IllegalStateException("configuration subscription not accepted")
            select<Unit> { read.onAwait {}; lifeline.onAwait {} }
            if (lifeline.isCompleted && !read.isCompleted) throw IllegalStateException("flow closed while waiting for the configuration")
        } finally {
            configurationRead = null
        }
    }

    /** After the service authorisation: the subscriptions that are not made before it. */
    private suspend fun subscribeDocuments() {
        val mcptt = config.mcptt ?: return
        val token = tokens?.accessToken ?: return
        if (mcptt.subscribeConfiguration && configSubscription == null) subscribeConfiguration(token)
        if (mcptt.subscribeGroupDocuments && groupDocSubscriptions.isEmpty()) subscribeGroupDocuments(token)
    }

    /**
     * TS 24.484 §6.3.13.2.2 p2 2): the CMC "shall handle the SIP NOTIFY request according to IETF RFC 5875": the xcap-diff
     * body (RFC 5875 §4.6, RFC 5874 §4) names the documents of the subscription that changed (the first NOTIFY of a
     * subscription, and the one after a re-SUBSCRIBE, all of them: RFC 5875 §4.7, the full state), and the subscriber
     * retrieves those (TS 24.484 §6.3.3.2.2; test view TS 37.579-1 table 5.3.2.6.1-1 steps 5, 7 and 9 after step 3), not
     * the others, through the home HTTP proxy when one is configured. As the Linux client's configuration_notified:
     * - org.3gpp.mcptt.ue-init-config: the MCS UE initial configuration; org.3gpp.<service>.ue-config: that service's UE
     *   configuration ([ConfigurationProcedures]);
     * - org.3gpp.mcptt.user-profile: the MCPTT user profile in use (the one the user selected, gone: the activation's),
     *   org.3gpp.mcvideo.user-profile and org.3gpp.mcdata.user-profile the MCVideo and MCData ones;
     * - org.3gpp.<service>.service-config: that service's service configuration;
     * - org.3gpp.mcs.location-user-config: the location user configuration data document, also read when a profile read
     *   now refers to another one.
     * RFC 5874 §4: a document whose "new-etag" is the entity tag of the one held at that path has not changed and is not
     * read again (the initial configuration, the UE configurations, the MCPTT user profile, the service configurations
     * and the location document, as the Linux client); a changed MCPTT user profile counts as a refresh ([ClientStatus.configurationRefreshes]).
     * A document without "new-etag" was removed: read, and its 404 handled as each reader does. A NOTIFY without an
     * xcap-diff body, one that is not an xcap-diff document, or one that names no document of this subscription, has
     * them all read. With identity hiding the selectors arrive decrypted (§6.3.13.2.2 p2 1), [SignallingProtection]).
     */
    private suspend fun configurationNotified(request: SipRequest) {
        val mcptt = config.mcptt ?: return
        val token = tokens?.accessToken ?: return
        _status.update { it.copy(configurationNotifications = it.configurationNotifications + 1) }
        val diff = runCatching { Multipart.parse(request.contentType, request.body) }.getOrDefault(emptyList())
            .firstOrNull { it.mediaType.substringBefore(';').trim() == DocumentSubscriptions.ACCEPT }?.text
        val changed = diff?.let { runCatching { DocumentSubscriptions.parse(it) }.getOrNull() }
        val named = changed.orEmpty().mapNotNull { document ->
            DocumentSubscriptions.configurationDocument(document.selector, config.cms)?.let { it to document.newEtag } }
        val profilePath = { DocumentClient.profilePath("mcptt", mcptt.userId, profileIndexOf(McService.MCPTT)) }
        suspend fun readProfile() {
            // The entity tag held before: a changed one is a refresh of the profile (the Linux client's configuration_refreshed).
            val before = documents.etag(profilePath())
            val refused = readUserProfile(mcptt, token) as? DocumentError
            val after = documents.etag(profilePath())
            if (refused == null && before != null && after != before) {
                _status.update { it.copy(configurationRefreshes = it.configurationRefreshes + 1) }
                event("user profile refreshed: $after")
            }
            if (refused?.status == 404 && dropSelectedProfile(McService.MCPTT)) {
                // The profile the user selected was deleted: back to the one of the activation.
                scope.launch { runCatching { selectProfile(McService.MCPTT, profileIndexOf(McService.MCPTT)) }.onFailure { event("user profile: ${it.message}") } }
            }
        }
        if (named.isEmpty()) {
            event("configuration NOTIFY: all documents read (" + when {
                diff == null -> "no xcap-diff body"; changed == null -> "not an xcap-diff document"; else -> "no document of the subscription named" } + ")")
            configuration.read(token)
            readProfile()
            readServiceConfiguration("mcptt", token)
            configuration.readLocation(token)
        } else {
            val read = mutableListOf<String>()
            var location = false
            for ((document, newEtag) in named) {
                val service = document.service
                // RFC 5874 §4: a document named with the entity tag of the one held has not changed: not read again.
                val held = when {
                    document.kind == "initial" -> configuration.holds("ue-init-config", document.path, newEtag)
                    document.kind == "ue-config" && configuration.servesUe(service) -> configuration.holds(service!!, document.path, newEtag)
                    document.kind == "user-profile" && service == "mcptt" -> newEtag != null && newEtag == documents.etag(profilePath()) &&
                        document.path == DocumentSubscriptions.configurationDocument(profilePath())?.path
                    document.kind == "service-config" && configuration.servesUe(service) ->
                        DocumentClient.serviceConfigurationPath(service!!).let { path ->
                            newEtag != null && newEtag == documents.etag(path) && document.path == DocumentSubscriptions.configurationDocument(path)?.path }
                    else -> false
                }
                if (held) { event("configuration NOTIFY: ${document.path} unchanged"); continue }
                when {
                    document.kind == "initial" -> configuration.readInitial(token)
                    document.kind == "ue-config" && configuration.servesUe(service) -> configuration.readUe(service!!, token)
                    document.kind == "user-profile" && service == "mcptt" -> readProfile()
                    document.kind == "user-profile" && service == "mcvideo" ->
                        handlers.filterIsInstance<org.openmcx.client.mcvideo.McvideoService>().firstOrNull()?.readProfile() ?: continue
                    document.kind == "user-profile" && service == "mcdata" -> readMcdataProfile(config.mcdata?.userId ?: continue, token)
                    document.kind == "service-config" && configuration.servesUe(service) -> readServiceConfiguration(service!!, token)
                    document.kind == "location" -> {
                        val held = configuration.locationReading?.document
                        location = location || newEtag == null || newEtag != configuration.locationEtag || document.path != held ||
                            held != configuration.locationPath()
                        if (!location) { event("configuration NOTIFY: ${document.path} unchanged"); continue }
                    }
                    else -> continue
                }
                if (document.kind != "location") read += document.path
            }
            // TS 24.484 §7.4.1.1: a profile read now may refer to another location user configuration data document.
            if (location || configuration.locationPath() != configuration.locationReading?.document) {
                configuration.readLocation(token)
                configuration.locationReading?.let { read += it.document }
            }
            event("configuration NOTIFY: read $read")
        }
        configurationRead?.complete(Unit)
        // A profile read now refers to a location user configuration data document the subscription does not name (the
        // first profile read on this NOTIFY, or one changed to another document): a subscription naming it follows, once
        // the start-up no longer waits for this one.
        val location = configuration.locationPath()
        if (location != null && configSubscription?.let { location !in it.entries } == true) scope.launch {
            repeat(100) { if (configurationRead != null) delay(50) }
            runCatching { followSelectedProfile(token) }.onFailure { event("configuration subscription: ${it.message}") }
        }
    }

    /** A NOTIFY of a group document subscription (RFC 5874): each changed group document read again. */
    private suspend fun groupDocumentsNotified(request: SipRequest) {
        val token = tokens?.accessToken ?: return
        _status.update { it.copy(groupDocumentNotifications = it.groupDocumentNotifications + 1) }
        val diff = Multipart.parse(request.contentType, request.body).firstOrNull { it.mediaType == DocumentSubscriptions.ACCEPT }?.text ?: return
        val changed = runCatching { DocumentSubscriptions.parse(diff) }.getOrElse { event("group document NOTIFY: ${it.message}"); return }
        for (document in changed) {
            val group = DocumentSubscriptions.groupOf(document.selector) ?: continue
            if (document.newEtag == null) { groupDocuments = groupDocuments - group; event("group $group: document removed"); groupAccessLost?.invoke(group); continue }
            readGroupDocument(group, token, changed = true)
        }
    }

    /**
     * The document subscriptions end: at MC log-off each one with a SUBSCRIBE Expires 0 in its dialog (RFC 6665
     * §4.1.2.3; [send] false after the registration is gone), its final NOTIFY answered 200 ([endingSubscriptions]).
     */
    private suspend fun endDocumentSubscriptions(send: Boolean) {
        val all = listOfNotNull(configSubscription) + groupDocSubscriptions.values
        configSubscription = null
        groupDocSubscriptions.clear()
        for (subscription in all) endDocumentSubscription(subscription, send)
    }

    private suspend fun endDocumentSubscription(subscription: DocumentSubscription, send: Boolean) {
        endingSubscriptions.add(subscription.request.callId)
        val dialog = subscription.dialog ?: return
        if (!send) return
        val request = ua.inDialog(dialog, "SUBSCRIBE")
        // TS 37.579-1 table 5.5.2.14-1: Accept application/xcap-diff+xml in every xcap-diff SUBSCRIBE, this one too
        // (RFC 6665 §7.2 leaves it optional; RFC 5875 makes xcap-diff the default), as the Linux client.
        request.headers.add("P-Preferred-Service", icsi(McService.MCPTT)).add("Event", DocumentSubscriptions.EVENT)
            .add("Accept", DocumentSubscriptions.ACCEPT).add("Expires", "0")
        val status = runCatching { ua.send(request).status }.getOrNull()
        event("document subscription ended (SUBSCRIBE Expires 0): $status")
    }

    /** The same without sending: the flow or the registration is gone. */
    private fun dropDocumentSubscriptions() {
        for (subscription in listOfNotNull(configSubscription) + groupDocSubscriptions.values) endingSubscriptions.add(subscription.request.callId)
        configSubscription = null
        groupDocSubscriptions.clear()
    }

    /** A subscription whose expiry passed is gone (RFC 6665 §4.1.2.2); the next initial registration subscribes anew. */
    private fun expireDocumentSubscriptions() {
        val now = clock()
        configSubscription?.let { if (it.expiresAt in 1..now) { configSubscription = null; event("configuration subscription expired") } }
        for ((callId, subscription) in groupDocSubscriptions)
            if (subscription.expiresAt in 1..now) { groupDocSubscriptions.remove(callId); event("group document subscription expired") }
    }

    // Affiliation (TS 24.379 §9.2.1, TS 24.282 §8.2).

    private suspend fun subscribe(service: McService): Subscription {
        val parts = listOf(infoPart(service, requestUri = ownId(service), withClientId = false),
            Part(SimpleFilter.CONTENT_TYPE, SimpleFilter.forClient(service, config.clientId).toByteArray()))
        val request = serviceRequest(service, "SUBSCRIBE", "presence", parts)
        request.headers.add("Contact", contactFor(service)).add("Accept", Affiliation.CONTENT_TYPE).add("Expires", "4294967295")
        val subscription = Subscription(service, request)
        subscriptions[service] = subscription
        val response = ua.send(request)
        if (!response.isSuccess) throw IllegalStateException("${service.name} SUBSCRIBE presence: ${response.status} ${response.reason}")
        subscription.dialog = Dialog.fromResponse(ua.lastSent[request.callId] ?: request, response)
        event("${service.name} affiliation status subscribed for ${response.headers["Expires"]} s")
        return subscription
    }

    private suspend fun refreshSubscription(service: McService) {
        val subscription = subscriptions[service] ?: return
        val dialog = subscription.dialog ?: return
        val request = ua.inDialog(dialog, "SUBSCRIBE")
        request.headers.add("Contact", contactFor(service)).add("Event", "presence")
            .add("Accept", Affiliation.CONTENT_TYPE).add("Expires", "4294967295")
        val response = ua.send(request, dialog)
        event("${service.name} subscription refreshed: ${response.status}")
        if (!response.isSuccess) throw IllegalStateException("subscription refresh: ${response.status}")
    }

    private suspend fun affiliate(service: McService, groups: Collection<String>) {
        setPhase("affiliating-${service.name.lowercase()}")
        val subscription = subscriptions[service]!!
        withTimeoutOrNull(5_000) { subscription.firstNotify.await() }
        val body = Affiliation.publish(service, ownId(service), config.clientId, groups)
        val parts = listOf(infoPart(service, requestUri = ownId(service)), Part(Affiliation.CONTENT_TYPE, body.toByteArray()))
        // The groups this PUBLISH gives up: affiliated now, not wanted any more.
        val leaving = subscription.affiliations.filter { (g, st) -> g !in groups && Affiliation.counts(st) }.keys
        // TS 24.282 §16.2.1.1 p3: the group newly asked for, or (the first request of all) the first one affiliated to.
        if (service == McService.MCDATA) (groups.firstOrNull { !Affiliation.counts(subscription.affiliations[it]) }
            ?: groups.firstOrNull().takeIf { mcdataLastGroup == null })?.let { mcdataLastGroup = it }
        // §9.2.1.2 steps 4 and 5: Expires 0 when no group is wanted.
        val expires = if (groups.isEmpty()) "0" else "4294967295"
        val request = serviceRequest(service, "PUBLISH", "presence", parts).also { it.headers.add("Expires", expires) }
        affiliationEtags[service]?.let { request.headers.add("SIP-If-Match", it) }
        subscription.changed = CompletableDeferred()
        var response = ua.send(request)
        if (response.status == 412) {
            affiliationEtags.remove(service)
            val retry = serviceRequest(service, "PUBLISH", "presence", parts).also { it.headers.add("Expires", expires) }
            response = ua.send(retry)
        }
        if (!response.isSuccess) throw IllegalStateException("${service.name} affiliation: ${response.status} ${response.reason}")
        response.headers["SIP-ETag"]?.let { affiliationEtags[service] = it }
        // Affiliated when a NOTIFY says so for every group (§9.2.1.3); the p-id is not reliable. A group given up is
        // waited for too (TS 24.281 §8.2.1.2: the de-affiliation from one group shows in the next NOTIFY), without
        // failing when the server does not notify it in time.
        val deadline = System.currentTimeMillis() + 10_000
        val left = { subscription.affiliations.filter { (g, st) -> g in leaving && Affiliation.counts(st) }.keys }
        while (groups.any { !Affiliation.counts(subscription.affiliations[it]) } || left().isNotEmpty()) {
            val wait = deadline - System.currentTimeMillis()
            if (wait <= 0 || withTimeoutOrNull(wait) { subscription.changed.await() } == null) break
            subscription.changed = CompletableDeferred()
        }
        val missing = groups.filter { !Affiliation.counts(subscription.affiliations[it]) }
        if (missing.isNotEmpty()) throw IllegalStateException("${service.name} not affiliated to $missing")
        event("${service.name} affiliated to $groups")
    }

    /**
     * [service] is not authorised (its key management or its service authorisation failed): the reason in its state,
     * and a retry on the same registration after the start-up's growing delay ([ClientConfig.recovery], no value of the
     * specifications: TS 33.180 C-2 and C-3 "may be repeated ... as necessary", without a timer), at once on Retry now.
     */
    private fun refuseService(service: McService, groups: List<String>, lifeline: CompletableDeferred<Throwable?>, reason: String,
                              firstDelayMs: Long = config.recovery.firstRetryMs) {
        val message = "${service.name} not authorised: $reason"
        event(message)
        updateService(service) { it.copy(authorised = false, refused = message) }
        _status.update { it.copy(lastError = message) }
        if (serviceRetries[service]?.isActive == true) return
        serviceRetries[service] = scope.launch { retryService(service, groups, lifeline, firstDelayMs) }
    }

    /**
     * The delay before the next authorisation attempt after [e]: the Retry-After of a 500 or 503 (RFC 3261 §20.33,
     * [ClientRules.authorisationRetryDelayMs]), else [backoffMs].
     */
    private fun retryDelay(e: Throwable, backoffMs: Long): Long =
        (e as? AuthorisationRefused)?.let { ClientRules.authorisationRetryDelayMs(it.status, it.retryAfter, backoffMs) } ?: backoffMs

    private suspend fun retryService(service: McService, groups: List<String>, lifeline: CompletableDeferred<Throwable?>,
                                     firstDelayMs: Long) {
        var backoff = config.recovery.firstRetryMs
        var wait = firstDelayMs
        while (true) {
            val now = serviceRetryNow
            updateService(service) { it.copy(nextRetryAt = clock() + wait / 1000) }
            withTimeoutOrNull(wait) { select<Unit> { now.onAwait {}; lifeline.onAwait {} } }
            if (lifeline.isCompleted || loggedOff || signedOut) return
            backoff = if (now.isCompleted) config.recovery.firstRetryMs else (backoff * 2).coerceAtMost(config.recovery.lastRetryMs)
            wait = backoff
            updateService(service) { it.copy(nextRetryAt = null) }
            try {
                if (admit(service)) bringUpAuthorised(service, groups)
                servicesSettled()
                return
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (lifeline.isCompleted || loggedOff || signedOut) return
                val message = "${service.name} not authorised: ${e.message ?: e}"
                wait = retryDelay(e, backoff)
                if (wait != backoff) event("${service.name}: Retry-After ${wait / 1000} s")
                event(message)
                updateService(service) { it.copy(authorised = false, refused = message) }
                _status.update { it.copy(lastError = message) }
                if (_refusal.isCompleted) return
            }
        }
    }

    /**
     * After the services were brought up or retried: "ready" while at least one MC service is authorised, otherwise the
     * "limited service" state of TS 33.180 clause 5.1.1 (registered, no MC service authorised); the last error stays
     * while a configured service is not authorised.
     */
    private fun servicesSettled() {
        val states = listOfNotNull(config.mcptt?.let { _status.value.mcptt }, config.mcdata?.let { _status.value.mcdata },
            config.mcvideo?.let { _status.value.mcvideo })
        val none = states.isNotEmpty() && states.none { it.authorised }
        _status.update { it.copy(limitedService = none, lastError = if (states.all { s -> s.authorised }) null else it.lastError) }
        if (none) setPhase("limited-service") else settled()
    }

    private suspend fun bringUp(service: McService, groups: List<String>, lifeline: CompletableDeferred<Throwable?>) {
        // TS 33.180 clause 5.1.1: the SIP registration (step A), the user authentication (B) and the MC service
        // authorisation with its key management (C, C-2 and C-3 "may be repeated ... as necessary") are separate steps;
        // TS 24.379 clause 7.2.2 (TS 24.281, TS 24.282 the same): a failed authorisation means "the MCPTT client is not
        // authorised", for that service. So a failed key management or service authorisation of one service leaves the
        // registration and the other services as they are, and that service is tried again ([refuseService]).
        val authorised = try {
            admit(service)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (loggedOff || signedOut || lifeline.isCompleted) throw e
            if (_refusal.isCompleted) {
                val message = "${service.name} not authorised: ${e.message ?: e}"
                updateService(service) { it.copy(authorised = false, refused = message) }
                _status.update { it.copy(lastError = message) }
                return
            }
            refuseService(service, groups, lifeline, e.message ?: e.toString(), retryDelay(e, config.recovery.firstRetryMs))
            return
        }
        if (!authorised) return
        bringUpAuthorised(service, groups)
    }

    /** After the service authorisation: the documents (MCPTT), the subscription, the affiliation, the aliases. */
    private suspend fun bringUpAuthorised(service: McService, groups: List<String>) {
        // Once MCPTT is authorised: the document subscriptions not made before it (as the Linux client, after the
        // service authorisation), next to the affiliation.
        if (service == McService.MCPTT)
            scope.launch { runCatching { subscribeDocuments() }.onFailure { event("document subscriptions: ${it.message}") } }
        // In a partner system the MCVideo and MCData groups are those of the user profile there, read once authorised.
        val away = service == McService.MCVIDEO && config.mcvideo?.migration != null || service == McService.MCDATA && config.mcdata?.migration != null
        if (away && service == McService.MCVIDEO && videoService?.profile == null) videoService?.readProfile()
        if (away && service == McService.MCDATA && mcdataProfile == null) readMcdataProfile(config.mcdata!!.userId, requireToken())
        val wanted = if (away) wantedGroups(service) else groups
        subscribe(service)
        if (wanted.isNotEmpty()) affiliate(service, wanted)
        bindingsLost -= service
        // §9A.2.1.1: the status determination of the aliases this user may use, before any status change.
        val channel = aliasChannels[service]
        if (channel != null && channel.state.value.available.isNotEmpty())
            runCatching { subscribeAliases(channel) }.onFailure { event("functional alias status subscription: ${it.message}") }
    }

    // Functional aliases (TS 24.379 §9A.2.1, TS 24.282 §22.2.1, TS 24.281 §20.2.1).

    /** The service's info body naming [user] in its request URI, with the <request-type> or <req-type> of [type]. */
    private fun aliasInfo(service: McService, user: String, type: String? = null): Part = when (service) {
        McService.MCPTT -> Part(McpttInfo.CONTENT_TYPE, McpttInfo(requestUri = user, clientId = config.clientId, requestType = type).encode().toByteArray())
        // TS 24.282 §22.2.1.3 step 2 b: <request-type> in <mcdata-Params>.
        McService.MCDATA -> Part(McdataInfo.CONTENT_TYPE, McdataInfo(requestUri = user, clientId = config.clientId, requestType = type).encode().toByteArray())
        // TS 24.281 §20.2.1.3 step 2: <req-type> in <anyExt>.
        McService.MCVIDEO -> Part(McvideoInfo.CONTENT_TYPE, McvideoInfo(requestUri = user, clientId = config.clientId, reqType = type).encode().toByteArray())
    }

    /**
     * §9A.2.1.3 steps 1 to 4 (TS 24.282 §22.2.1.3, TS 24.281 §20.2.1.3): subscribe to this user's functional alias
     * status: the info body names the user with `functional-alias-status-determination`, Expires 4294967295 for the
     * state and its changes.
     */
    private suspend fun subscribeAliases(channel: AliasChannel) = channel.subscribing.withLock {
        // A status change asked for while the subscription after the service authorisation is being made (6.2.14)
        // uses that subscription, not a second one whose NOTIFYs would race the first's.
        if (channel.dialog != null) return@withLock
        val service = channel.service
        val request = serviceRequest(service, "SUBSCRIBE", "presence", listOf(aliasInfo(service, ownId(service), "functional-alias-status-determination")))
        request.headers.add("Contact", contactFor(service)).add("Accept", FunctionalAliasPidf.CONTENT_TYPE).add("Expires", "4294967295")
        channel.request = request
        val response = ua.send(request)
        if (!response.isSuccess) {
            channel.request = null
            channel.state.update { it.copy(subscribed = false) }
            throw IllegalStateException("${service.name} functional alias status: ${response.status} ${response.reason}")
        }
        channel.dialog = Dialog.fromResponse(ua.lastSent[request.callId] ?: request, response)
        channel.state.update { it.copy(subscribed = true) }
        event("${service.name} functional alias status subscribed")
    }

    private suspend fun refreshAliasSubscriptions() {
        for (channel in aliasChannels.values) {
            val dialog = channel.dialog ?: continue
            val request = ua.inDialog(dialog, "SUBSCRIBE")
            request.headers.add("Contact", contactFor(channel.service)).add("Event", "presence")
                .add("Accept", FunctionalAliasPidf.CONTENT_TYPE).add("Expires", "4294967295")
            val response = runCatching { ua.send(request, dialog) }.getOrNull()
            event("${channel.service.name} functional alias subscription refreshed: ${response?.status}")
        }
    }

    /**
     * §9A.2.1.2 (TS 24.282 §22.2.1.2, TS 24.281 §20.2.1.2): the functional alias status change of [service]: [action]
     * `activate`, `takeover` or `deactivate` for [aliases]. The answer only says the request was taken; the outcome per
     * alias comes in the status NOTIFY. A take-over carries <take-over> only for the aliases offered as
     * `take-over-possible` (step 6 d); the others are asked for as activations, and taken over once the NOTIFY offers them.
     */
    /**
     * The user's own alias request ([aliasRequest]): TS 24.379 §9A.2.1.2 p3 (TS 24.282 §22.2.1.2, TS 24.281 §20.2.1.2),
     * a deactivation of an alias that a met location criterion activated and locks is suppressed, the user told.
     */
    suspend fun userAliasRequest(action: String, aliases: List<String>, service: McService = McService.MCPTT) {
        if (action == "deactivate") locationRules.checkUserDeactivation(service, aliases)
        aliasRequest(action, aliases, service)
    }

    suspend fun aliasRequest(action: String, aliases: List<String>, service: McService = McService.MCPTT) {
        require(action in setOf("activate", "takeover", "deactivate") && aliases.isNotEmpty()) { "usage: activate|takeover|deactivate <alias>..." }
        val channel = aliasChannels[service] ?: throw IllegalStateException("${service.name} not provisioned")
        if (action == "takeover" && profile?.allows("allow-takeover-functional-alias-other-user") == false && service == McService.MCPTT)
            throw IllegalStateException("the user profile does not allow taking over a functional alias")
        if (channel.dialog == null) subscribeAliases(channel) // §9A.2.1.1
        if (action != "takeover") {
            aliases.forEach { channel.takeOverWanted.remove(it) }
            publishAliases(channel, action, aliases, false)
            return
        }
        val (offered, others) = FunctionalAliasRules.splitTakeOver(aliases, channel.state.value.takeOverPossible)
        if (offered.isNotEmpty()) publishAliases(channel, action, offered, true)
        if (others.isNotEmpty()) { channel.takeOverWanted += others; publishAliases(channel, action, others, false) }
    }

    /** The aliases of [service] asked for: in the status change not yet notified, or standing (activated or activating). */
    internal fun aliasesAwaited(service: McService): Set<String> = aliasChannels[service]?.let { it.wanted ?: it.state.value.standing }.orEmpty().toSet()

    /** The alias presented on this user's outgoing requests of [service] (§11.1.1.2.1.1 step 14c), or none. */
    fun useAlias(alias: String?, service: McService = McService.MCPTT) {
        val channel = aliasChannels[service] ?: throw IllegalStateException("${service.name} not provisioned")
        // An alias whose activation is awaited (its PUBLISH answered, the NOTIFY not yet in) is kept for use once active.
        val activating = alias != null && channel.wanted?.contains(alias) == true
        var refused = false
        channel.state.update { s -> FunctionalAliasRules.use(s, alias, activating) ?: s.also { refused = true } }
        if (refused) throw IllegalStateException("$alias is not active for this user")
    }

    /**
     * The functional alias to present on a request of [service] now: the one in use while active. When the alias the
     * user chose is still being activated ([FunctionalAliasState.pendingUse]), wait up to [timeoutMs] for the NOTIFY
     * that activates it (§9A.2.1.3), so that the request carries it (TS 24.282 §10.2.4.2.1 1)b)ii), §9.2.4.2.3 8)b)iv)).
     */
    suspend fun awaitAlias(service: McService, timeoutMs: Long = 5_000): String? {
        val state = aliasesOf(service)
        if (state.value.pendingUse != null)
            kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { state.first { it.pendingUse == null } }
        return state.value.let { a -> a.inUse?.takeIf { it in a.active } }
    }

    /**
     * §9A.2.1.2 steps 4 to 6: the PUBLISH of one status change [aliases]: the per-user PIDF listing every alias wanted
     * active ([FunctionalAliasRules.wanted]), with a new <p-id-fa> and <take-over> when [takeOver]; Expires 4294967295,
     * or 0 when none is wanted.
     */
    private suspend fun publishAliases(channel: AliasChannel, action: String, aliases: List<String>, takeOver: Boolean) {
        val service = channel.service
        val user = ownId(service)
        val publishId = UUID.randomUUID().toString()
        val listed = FunctionalAliasRules.wanted(channel.wanted ?: channel.state.value.standing, action, aliases)
        channel.wanted = listed
        channel.publish = FunctionalAliasRules.Change(action, aliases, publishId)
        val parts = listOf(aliasInfo(service, user),
            Part(FunctionalAliasPidf.CONTENT_TYPE, FunctionalAliasPidf.request(user, config.clientId, listed.toList(), takeOver, publishId, service).toByteArray()))
        val request = serviceRequest(service, "PUBLISH", "presence", parts)
            .also { it.headers.add("Expires", FunctionalAliasRules.expires(listed)) }
        channel.state.update { it.copy(lastAction = action, lastStatus = null, lastWarning = null, lastOutcomes = emptyMap()) }
        event("${service.name} functional alias $action $aliases${if (takeOver) " (take-over)" else ""}")
        val response = ua.send(request)
        val warning = response.headers["Warning"]
        channel.state.update { if (channel.publish?.publishId == publishId) it.copy(lastStatus = response.status, lastWarning = warning) else it }
        if (!response.isSuccess) {
            if (channel.publish?.publishId == publishId) channel.wanted = null // the standing set again
            aliases.forEach { channel.takeOverWanted.remove(it) }
            throw IllegalStateException("${service.name} functional alias $action: ${response.status} ${response.reason}${warning?.let { " ($it)" } ?: ""}")
        }
    }

    /**
     * §9A.2.1.3 and §9A.3.1.2 (TS 24.282 §22.2.1.3, TS 24.281 §20.2.1.3): the NOTIFY of this user's functional alias
     * status. It replaces the aliases known active (`activated`, or `deactivating` while still active) and those that may
     * be taken over; the <p-id-fa> of the last status change gives its outcome per alias, and a take-over the user asked
     * for follows once it is offered.
     */
    private fun aliasNotify(channel: AliasChannel, request: SipRequest) {
        val service = channel.service
        val body = Multipart.parse(request.contentType, request.body).firstOrNull { it.mediaType == FunctionalAliasPidf.CONTENT_TYPE }?.text ?: return
        val status = runCatching { FunctionalAliasPidf.parseStatus(body, service) }.getOrNull() ?: return
        // Computed once (its take-overs leave the wanted set), then set: NOTIFYs of one subscription arrive in order.
        val result = FunctionalAliasRules.notified(channel.state.value, status, channel.publish, channel.takeOverWanted,
            awaiting = channel.wanted.orEmpty())
        channel.state.value = result.state
        if (status.publishId != null && status.publishId == channel.publish?.publishId) channel.wanted = null
        event("${service.name} functional alias status: active ${result.state.active}, take-over possible ${result.state.takeOverPossible}")
        if (result.takeOver.isNotEmpty()) scope.launch {
            runCatching { publishAliases(channel, "takeover", result.takeOver, true) }.onFailure { event("functional alias take-over: ${it.message}") }
        }
    }

    /** Change the groups of [service] (full state, TS 24.379 §9.2.1.2). */
    suspend fun setAffiliations(service: McService, groups: List<String>) {
        val phase = _status.value.phase
        try { affiliate(service, groups) } finally { if (_status.value.phase.startsWith("affiliating")) setPhase(phase) }
    }

    // The groups this client wants to be affiliated to (TS 24.379 §9.2.1.2: each PUBLISH names all of them).

    /** The groups of [service] the provisioning names (MCPTT: else those of the user profile), affiliated at start-up. */
    fun baseGroups(service: McService): List<String> = when (service) {
        McService.MCPTT -> config.mcptt?.groups.orEmpty().ifEmpty { profile?.groups ?: emptyList() }
        // In a partner system, whose groups no provisioning names, those of the MCData or MCVideo user profile there.
        McService.MCDATA -> config.mcdata?.let { data ->
            data.groups.ifEmpty { if (data.migration != null) mcdataProfile?.groups.orEmpty() else emptyList() } }.orEmpty()
        McService.MCVIDEO -> config.mcvideo?.let { video ->
            video.groups.ifEmpty { if (video.migration != null) videoService?.profile?.groups.orEmpty() else emptyList() } }.orEmpty()
    }.distinct()

    /**
     * Groups affiliated besides the base ones ([monitor], or accepted in a negotiated-mode request, §9.2.1.5), and base
     * groups the user gave up in such a request; both kept across new registrations.
     */
    private val extraGroups = ConcurrentHashMap<McService, List<String>>()
    private val droppedGroups = ConcurrentHashMap<McService, Set<String>>()

    /** The groups of [service] this client is to be affiliated to: the base groups left and the extra ones. */
    fun wantedGroups(service: McService): List<String> =
        (baseGroups(service).filter { it !in droppedGroups[service].orEmpty() } + extraGroups[service].orEmpty()).distinct()

    /** The MCPTT groups monitored besides the base ones (TS 24.379 §9.2.1.2). */
    val monitoredGroups: List<String> get() = extraGroups[McService.MCPTT].orEmpty()

    /** The groups of the MCPTT user profile (TS 24.484 §8.3.2 <MCPTTGroupInfo>) that may be monitored: not base groups. */
    val monitorableGroups: List<String> get() = (profile?.groups ?: emptyList()).filter { it !in baseGroups(McService.MCPTT) }.distinct()

    /**
     * TS 24.379 §9.2.1.2: affiliate, besides the base groups, to [groups] of the user profile (`monitor <group>...`;
     * none: `monitor none`): their group calls and alerts are received too. The PUBLISH lists every group wanted.
     */
    suspend fun monitor(groups: List<String>) {
        if (!_status.value.mcptt.authorised) throw IllegalStateException("MCPTT not authorised")
        val base = baseGroups(McService.MCPTT)
        val wanted = groups.filter { it !in base }.distinct()
        val profileGroups = profile?.groups ?: emptyList()
        wanted.firstOrNull { it !in profileGroups }?.let { throw IllegalArgumentException("$it is not a group of the user profile") }
        if (wanted.size > MAX_MONITORED) throw IllegalArgumentException("at most $MAX_MONITORED groups are monitored")
        extraGroups[McService.MCPTT] = wanted
        event("monitored groups: $wanted")
        reaffiliate(McService.MCPTT)
    }

    /**
     * TS 24.379 §9.2.1.5 step 3 (as §9.2.1.2): affiliate to each of [affiliate] not affiliated, de-affiliate from each of
     * [leave] affiliated; no other group changes. One PUBLISH with every group wanted, when anything changes.
     */
    suspend fun changeAffiliation(service: McService, affiliate: List<String>, leave: List<String>) {
        val current = when (service) { McService.MCPTT -> _status.value.mcptt; McService.MCDATA -> _status.value.mcdata; McService.MCVIDEO -> _status.value.mcvideo }
        val join = affiliate.filter { !Affiliation.counts(current.affiliations[it]) }.distinct()
        val part = leave.filter { Affiliation.counts(current.affiliations[it]) }.distinct()
        if (join.isEmpty() && part.isEmpty()) { event("${service.name} affiliation unchanged"); return }
        val base = baseGroups(service)
        extraGroups[service] = (extraGroups[service].orEmpty() + join.filter { it !in base } - part.toSet()).distinct()
        droppedGroups[service] = droppedGroups[service].orEmpty() - join.toSet() + part.filter { it in base }
        event("${service.name} affiliation change: affiliate $join, de-affiliate $part")
        reaffiliate(service)
    }

    /**
     * TS 24.379 §10.1.1.2.1.1 p5 1) to 3): a call to [group] refused 403 "120 user is not affiliated to this group". The
     * server has just said the user is not affiliated, so what this client believed is set aside: the PUBLISH of
     * §9.2.1.2 goes out whatever it was, and true only when a NOTIFY after it (§9.2.1.3) says the user is affiliated;
     * false when the PUBLISH fails, no such NOTIFY comes, or [group] is not one this client wants.
     */
    suspend fun affiliateAfterRefusal(service: McService, group: String): Boolean {
        val subscription = subscriptions[service] ?: return false
        if (group !in wantedGroups(service)) return false
        subscription.affiliations = subscription.affiliations - group
        return runCatching { reaffiliate(service) }.onFailure { event("${service.name} affiliation after a 403 \"120\": ${it.message}") }
            .isSuccess && Affiliation.counts(subscription.affiliations[group])
    }

    /**
     * TS 24.379 §10.1.4.2.2 step 1 (<affiliation-required> "true" in a remote group selection change request): b) the
     * affiliation status subscription of §9.2.1.3 made first when none is in force (never made, or ended), so that the
     * NOTIFY of c) reaches this client; a) the PUBLISH of §9.2.1.2 with [group] among the groups wanted; c) true when a
     * NOTIFY after it says the user is affiliated to [group]. As every affiliation of this client ([affiliate]), c) is
     * judged from the affiliation status the NOTIFYs give rather than their <p-id>. A failed affiliation leaves [group]
     * out of the groups wanted again, so that later PUBLISHes do not keep asking for it.
     */
    suspend fun affiliateForSelection(service: McService, group: String): Boolean {
        if (subscriptions[service] == null) {
            if (runCatching { subscribe(service) }.onFailure { event("${service.name} remote group selection: subscription: ${it.message}") }.isFailure)
                return false
        }
        val wanted = group in wantedGroups(service)
        val done = runCatching { changeAffiliation(service, listOf(group), emptyList()) }
            .onFailure { event("${service.name} remote group selection: affiliation to $group: ${it.message}") }.isSuccess
        val affiliated = done && Affiliation.counts(subscriptions[service]?.affiliations?.get(group))
        if (!affiliated && !wanted) extraGroups[service] = extraGroups[service].orEmpty() - group
        return affiliated
    }

    /** The affiliation PUBLISH of [service]'s wanted groups while up: the phase returns to what it was ("ready"). */
    private suspend fun reaffiliate(service: McService) {
        val phase = _status.value.phase
        try { affiliate(service, wantedGroups(service)) } finally { if (_status.value.phase.startsWith("affiliating")) setPhase(phase) }
    }

    /** This client's affiliation status of [service], by group, as the server last notified it. */
    fun affiliationsOf(service: McService): Map<String, String> = serviceState(service).affiliations

    private fun serviceState(service: McService): ServiceState = when (service) {
        McService.MCPTT -> _status.value.mcptt; McService.MCDATA -> _status.value.mcdata; McService.MCVIDEO -> _status.value.mcvideo
    }

    private fun updateService(service: McService, change: (ServiceState) -> ServiceState) = _status.update {
        when (service) {
            McService.MCPTT -> it.copy(mcptt = change(it.mcptt))
            McService.MCDATA -> it.copy(mcdata = change(it.mcdata))
            McService.MCVIDEO -> it.copy(mcvideo = change(it.mcvideo))
        }
    }

    // Refreshes.

    /**
     * TS 33.180 clause 9.2.1.4 lets the server renew a CSK by a key download, "due to CSK revocation or expiry" (TS
     * 24.379 and TS 24.281 clause 7.3.7: only with confidentiality protection enabled); annex E.6.10: past its Expiry
     * time the CSK "shall no longer be used", and XML and floor control protection under it stop. A CSK the server
     * has not renewed [ClientRules.CSK_RENEWAL_MARGIN_S] before its Expiry time (integrity protection only, or a server
     * that does not renew: the MCData server never does, it sends no key download) is replaced by the client: its
     * service authorisation is renewed with the access token it holds and a new CSK that outlives the old one (TS
     * 24.379, TS 24.281 and TS 24.282 clause 7.2.2 step 3,
     * [authorise]). Once per CSK: none while an upload is pending. A failure is tried again after
     * [ClientRules.CSK_RENEWAL_RETRY_S]. As the Linux client's csk_renewal_tick.
     */
    private suspend fun renewDueCsks(now: Long) {
        if (loggedOff || signedOut || now < cskRenewalRetryAt) return
        for (service in listOf(McService.MCPTT, McService.MCVIDEO, McService.MCDATA)) {
            val csk = csks[service] ?: continue
            val keys = keyClients[service] ?: continue
            val expiry = csk.properties?.expiry ?: continue
            if (!serviceState(service).authorised || authEtags[service] == null || cskUploads[service] != null) continue
            if (!ClientRules.cskRenewalDue(expiry, now, keys.keyPeriodS())) continue
            event("${service.name} CSK %08x renewal before its Expiry time $expiry".format(csk.csbId))
            try {
                authorise(service, cskOutliveUnix = expiry)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                event("${service.name} CSK renewal failed: ${e.message}")
                _status.update { it.copy(lastError = "${service.name} CSK renewal: ${e.message}") }
                cskRenewalRetryAt = now + ClientRules.CSK_RENEWAL_RETRY_S
            }
        }
    }

    /** One upkeep at a time: [housekeeping]'s, the wake-up alarm's ([wake]) or a refresh by command: a refresh token may be used once only. */
    private val upkeepLock = kotlinx.coroutines.sync.Mutex()
    private var tokenRetryAt = 0L
    private var nextSubscription = 0L

    private suspend fun housekeeping() {
        tokenRetryAt = 0
        nextSubscription = clock() + 3000 // the MCPTT server grants 3600 s (contract §5.1)
        while (scope.isActive) {
            delay(5_000)
            if (!upkeepLock.withLock { upkeep() }) return
        }
    }

    /**
     * The wake-up alarm of a sleeping phone, whose timers stand still: the flow is probed and what is due is renewed
     * now. False when the flow is dead (a reconnect is under way).
     */
    suspend fun wake(): Boolean {
        val alive = probeFlow()
        if (alive && housekeeping?.isActive == true) upkeepLock.withLock { upkeep() }
        return alive
    }

    /** Seconds until the access token is due for renewal, for the wake-up alarm; null without a token. */
    fun tokenRenewalInS(): Long? = tokens?.takeIf { it.accessToken.isNotEmpty() }?.let { it.expiresAt - renewalLead() - clock() }

    /** What is due now of the renewals of the token, the authorisations, the registration and the subscriptions; false: the flow ends. */
    private suspend fun upkeep(): Boolean {
        val now = clock()
        expireDocumentSubscriptions()
        val t = tokens
        if (t != null && t.expiresAt - now < renewalLead()) {
            if (now >= tokenRetryAt) try {
                renewToken()
                settled()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // IdMS unreachable, for example: tried again while the token lasts (uncaught, it would end this loop).
                if (signedOut) return false
                event("access token renewal failed: ${e.message}")
                _status.update { it.copy(lastError = "access token renewal: ${e.message}") }
                tokenRetryAt = now + ClientRules.CSK_RENEWAL_RETRY_S
            }
            if (accessOver()) {
                // TS 33.180 clause 5.11.2: the services end and the keys go ([start]), which then registers again and
                // signs in as at the start (clause 5.1.1, limited service until IdMS answers).
                event("the access token expired without a new one")
                ua.flow?.close(IllegalStateException("the access token expired"))
                imsAka?.close()
                return false
            }
        } else if (renewalsDue.isNotEmpty() && now >= renewalRetryAt && !loggedOff && !signedOut) {
            renewAuthorisations(renewalsDue)
            settled()
        }
        renewDueCsks(now)
        if (bindingsLost.any { serviceState(it).authorised }) {
            restoreServices()
            settled()
        }
        if (now >= nextRegisterAt) {
            // A failed reregistration ends the flow, so that [start] makes an initial registration (TS 24.229
            // §5.1.1.4.1: the UE can reregister "via an initial registration" at any time; it shall after a 403,
            // 408, 500 or 504). Uncaught, it would end this loop and leave the client "ready" without a registration.
            try {
                register(registerExpires())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                event("registration refresh failed: ${e.message}")
                ua.flow?.close(e)
                imsAka?.close()
                return false
            }
            settled()
        }
        if (now >= nextSubscription) {
            nextSubscription = now + 3000
            for (service in listOfNotNull(McService.MCPTT, McService.MCVIDEO.takeIf { config.mcvideo != null })) try {
                refreshSubscription(service)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                event("${service.name} ${e.message}")
                bindingLost(service) // subscribed and affiliated again at the next round
            }
            refreshAliasSubscriptions()
        }
        return true
    }

    // Incoming requests.

    private suspend fun receive(message: SipMessage) = ua.receive(message)

    init {
        ua.onRequest = { tx -> dispatch(tx) }
        ua.outgoingBodies = protection::outgoing
        ua.incomingBodies = protection::incoming
        // A service that is not started (notStarted) sends nothing: no operation of it goes out unprotected.
        // Its requests inside a dialog need no check, as neither side can create one (outgoing: here; incoming:
        // dispatch).
        ua.outboundGate = { request ->
            if (!configurationPending(request))
                mcServiceOf(request)?.let { service -> notStarted(service)?.let { throw IllegalStateException(it) } }
        }
    }

    private suspend fun dispatch(tx: ServerTransaction) {
        val request = tx.request
        // A request of a service that is not started gets the answer of a service this client does not run.
        if (!configurationPending(request) && mcServiceOf(request)?.let { notStarted(it) } != null) { notHandled(tx); return }
        if (request.method == "NOTIFY" && eventPackage(request) == RegEventRules.EVENT) { regNotify(tx); return }
        // RFC 6665 §4.1.2.3: a subscription this client ended lasts until its final NOTIFY, which is answered 200.
        if (request.method == "NOTIFY" && request.callId in endingSubscriptions) {
            tx.respond(200)
            if ((request.headers["Subscription-State"] ?: "").trim().startsWith("terminated")) endingSubscriptions.remove(request.callId)
            return
        }
        if (request.method == "MESSAGE" && (cskKeyDownload(tx) || migrationDeauthorisation(tx))) return
        // TS 24.379 §7.2.4, §9.2.1.3, §9.2.1.6: the NOTIFYs of the procedures' subscriptions; §9.2.1.5: an affiliation
        // command in a MESSAGE (TS 24.281 §8.2.1.5 for MCVideo's, application/vnd.3gpp.mcvideo-affiliation-command+xml).
        for (p in allProcedures) if (p.handle(tx)) return
        // TS 24.484 §6.3.13.2.2, TS 24.481 §6.3.13.2.1: a NOTIFY of a document subscription, answered 200 (RFC 6665
        // §4.1.3), its documents read after the answer; "terminated" ends the subscription.
        if (request.method == "NOTIFY" && eventPackage(request) == DocumentSubscriptions.EVENT) {
            val configuration = configSubscription?.takeIf { it.request.callId == request.callId }
            val groups = groupDocSubscriptions[request.callId]
            if (configuration != null || groups != null) {
                tx.respond(200)
                val terminated = (request.headers["Subscription-State"] ?: "").trim().startsWith("terminated")
                if (configuration != null) {
                    if (terminated && configSubscription === configuration) { configSubscription = null; event("configuration subscription terminated") }
                    scope.launch { runCatching { configurationNotified(request) }.onFailure { event("configuration NOTIFY: ${it.message}") } }
                } else {
                    if (terminated) { groupDocSubscriptions.remove(request.callId); event("group document subscription terminated") }
                    scope.launch { runCatching { groupDocumentsNotified(request) }.onFailure { event("group document NOTIFY: ${it.message}") } }
                }
                return
            }
        }
        val aliasChannel = aliasChannels.values.firstOrNull { it.request?.callId == request.callId }
        if (request.method == "NOTIFY" && request.headers["Event"]?.substringBefore(';')?.trim() == "presence" && aliasChannel != null) {
            tx.respond(200)
            if (request.body.isNotEmpty()) aliasNotify(aliasChannel, request)
            if ((request.headers["Subscription-State"] ?: "").startsWith("terminated")) {
                aliasChannel.dialog = null; aliasChannel.request = null
                aliasChannel.state.update { it.copy(subscribed = false) }
            }
            return
        }
        if (request.method == "NOTIFY" && request.headers["Event"]?.substringBefore(';')?.trim() == "presence") {
            val subscription = subscriptions.values.firstOrNull { it.request.callId == request.callId }
            // Another presence subscription of a service (MCVideo group dynamic data, TS 24.281 §8.2.1.6) is its handler's.
            if (subscription == null) { for (handler in handlers) if (handler.handle(tx)) return; tx.respond(481); return }
            tx.respond(200)
            if (request.body.isNotEmpty()) {
                val body = Multipart.parse(request.contentType, request.body).firstOrNull { it.mediaType == Affiliation.CONTENT_TYPE }?.text
                if (body != null) {
                    subscription.affiliations = Affiliation.parse(body, config.clientId)
                    updateService(subscription.service) { it.copy(affiliations = subscription.affiliations) }
                    event("${subscription.service.name} affiliation status ${subscription.affiliations}")
                }
            }
            val state = request.headers["Subscription-State"] ?: ""
            if (state.startsWith("terminated")) { event("${subscription.service.name} subscription terminated: $state"); subscriptions.remove(subscription.service)
                // RFC 6665 §4.4.1: subscribe again, unless the reason says that it would be refused.
                if (listOf("rejected", "noresource", "invariant").none { "reason=$it" in state.replace(" ", "").lowercase() }) bindingLost(subscription.service)
            }
            subscription.firstNotify.complete(Unit)
            subscription.changed.complete(Unit)
            return
        }
        for (handler in handlers) if (handler.handle(tx)) return
        notHandled(tx)
    }

    /**
     * TS 24.379, TS 24.281 and TS 24.282 clause 7.2.5 with TS 33.180 clauses 5.8 and 9.2.1.4: a SIP MESSAGE with the
     * MCPTT, MCVideo or MCData ICSI in P-Asserted-Service and an application/mikey body whose CSB-ID is a CSK-ID (four most
     * significant bits '2') is a CSK key download, as the Linux client takes it. The I_MESSAGE is opened with the
     * service's key material (TS 33.180 clause 5.8.1: the key is "encrypted specifically to the MC user"), its
     * initiator (IDRi) being the participating function's public service identity (step 1 a) i)) and its signature
     * verified with that identity (steps 1 c) and d)); any failure is answered 488 with warning 136. On success the CSK
     * replaces the one held (step 2; TS 33.180 clause 9.2.1.4: "discard any previous CSKs ... and use the new CSK for
     * uplink signaling") and the answer is 200 (OK) (TS 33.180 clause 5.8.2 step 2). False when the MESSAGE is none.
     * Not done: the identity hiding of step 1 b), the MCData signalling algorithm (TS 24.282 clause 7.2.5 step 1 f): it
     * has no coding, spec defect; it stays DP_AES_128_GCM).
     */
    private suspend fun cskKeyDownload(tx: ServerTransaction): Boolean {
        val request = tx.request
        val service = when (request.headers["P-Asserted-Service"]?.trim()) {
            Icsi.MCPTT -> McService.MCPTT.takeIf { config.mcptt != null }
            Icsi.MCVIDEO -> McService.MCVIDEO.takeIf { config.mcvideo != null }
            Icsi.MCDATA -> McService.MCDATA.takeIf { config.mcdata != null }
            else -> null
        } ?: return false
        val mikey = Multipart.parse(request.contentType, request.body).firstOrNull { it.mediaType == "application/mikey" }?.text?.trim()
            ?: return false
        val csbId = runCatching { Mikey.csbIdOf(java.util.Base64.getDecoder().decode(mikey)) }.getOrNull() ?: return false
        if (csbId ushr 28 != 2L) return false
        try {
            val keys = keyClients[service] ?: throw KeyError("no key material for the service")
            val csk = keys.acceptCsk(psi(service), mikey)
            // The CSK replaced stays receive-only for the server's requests already protected under it (an OpenMCS
            // choice, as the Linux client; clause 9.2.1.4 says to discard it), until the next authorisation answer or
            // key download; the calls in progress go on under the new one ([useCsk], RFC 3711 section 3.4).
            // An MSRP SEND under the CSK replaced is not ordered with this MESSAGE: the MCData one stays for the grace time.
            csks[service]?.let { cskReplaced[service] = it }
            if (service == McService.MCDATA) cskReplacedUntil[service] = clock() + ClientRules.CSK_REPLACED_GRACE_S
            cskUploads.remove(service)
            useCsk(service, csk)
            event("${service.name} CSK key download: CSK %08x".format(csk.csbId))
            tx.respond(200)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            event("${service.name} CSK key download refused: ${e.message}")
            tx.respond(488, extra = listOf("Warning" to "399 mcx \"136 authentication of the MIKEY-SAKKE I_MESSAGE failed\""))
        }
        return true
    }

    private suspend fun notHandled(tx: ServerTransaction) {
        when (tx.request.method) {
            "OPTIONS" -> tx.respond(200)
            "INVITE", "MESSAGE" -> tx.respond(488)
            else -> tx.respond(405)
        }
    }

    /**
     * The delay before the next attempt after a failed start-up or sign-in ([ClientConfig.Recovery]): the first one
     * again when told to reconnect now, else twice the last one, up to `recovery.last_retry_ms`.
     */
    private fun nextBackoff(backoff: Long): Long =
        if (reconnectNow.isCompleted) config.recovery.firstRetryMs else (backoff * 2).coerceAtMost(config.recovery.lastRetryMs)
}

/** A refused service authorisation PUBLISH (TS 24.379 §7.2.2): its status and the Retry-After it carried. */
class AuthorisationRefused(message: String, val status: Int, val retryAfter: String?, val warning: String? = null) : IllegalStateException(message)

/** A bounded log of client events and SIP messages, for the status view and the debug endpoint. */
class EventLog(private val capacity: Int = 500) {
    private val events = ArrayDeque<String>()
    var tracer: ((String, SipMessage) -> Unit)? = null

    @Synchronized fun add(text: String) {
        events.addLast("${java.time.Instant.now()} $text")
        while (events.size > capacity) events.removeFirst()
    }

    @Synchronized fun last(n: Int): List<String> = events.toList().takeLast(n)

    @Synchronized fun clear() = events.clear()

    fun trace(direction: String, message: SipMessage) { tracer?.invoke(direction, message) }
}

/** At most this many groups are monitored besides the base groups (as the Linux client). */
const val MAX_MONITORED = 16

/** TS 24.229 §5.1.1.2.1: "the value of 600 000 seconds as the value desired for the duration of the registration". */
private const val IMS_AKA_REGISTER_EXPIRES = 600_000

/** The <req-type> of TS 24.379 §7A.2.3 (annex F.1.3). */
private const val MIGRATION_DEAUTHORISATION = "migration-service-deauthorization-notification"

/** The service settings PUBLISH after an authorisation by REGISTER (TS 24.379 §7.2.3): how often, and how far apart. */
private const val SETTINGS_AFTER_REGISTER_ATTEMPTS = 3
private const val SETTINGS_AFTER_REGISTER_RETRY_MS = 1_000L

/**
 * RFC 6665 §4.1.2.2: the answers to a subscription refresh on which the subscriber "MUST consider the subscription
 * terminated" (the configuration re-SUBSCRIBE, TS 24.484 §6.3.13.2.2 p3).
 */
private val TERMINATING_SUBSCRIBE_STATUS = setOf(404, 405, 410, 416, 480, 481, 482, 483, 484, 485, 489, 501, 604)
