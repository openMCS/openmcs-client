//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.client

import org.openmcx.client.body.McService
import org.openmcx.client.documents.DocumentClient
import org.openmcx.client.documents.InitialConfiguration
import org.openmcx.client.documents.LocationUserConfig
import org.openmcx.client.documents.ServiceCallSettings
import org.openmcx.client.documents.ServiceUeConfiguration
import org.openmcx.client.documents.UeConfiguration
import org.openmcx.client.mcvideo.TransmissionTimers
import org.openmcx.client.security.KeyClient
import java.util.concurrent.ConcurrentHashMap

/**
 * The UE configuration documents of TS 24.484 (§8.2, §9.2, §10.2), the MCS UE initial configuration document (§7.2) and
 * the call values of the service configuration documents (§8.4, §9.4), read at each NOTIFY of the configuration
 * subscription, and how they take effect, as in the Linux client:
 * - <Max-Simul-Call-N10>, <Max-Simul-Call-N4>: one call at a time, another is refused as busy, within every limit;
 * - <Max-Simul-Trans-N5>: this client renders one talker at a time ([org.openmcx.client.mcptt.FloorParticipant.renders]);
 * - <group-priority-hierarchy>: a call on a group of a higher priority than the current group call's is reported, or with
 *   `mcptt.group_priority_switch` taken in its place ([higherPriorityGroup]); no 3GPP procedure says which;
 * - MCVideo: one call and one received transmission, within every limit; a call on a group of a higher priority is
 *   reported. The MCData document is read and shown;
 * - the initial configuration: T100, T101, T104 and T132 apply to the next call (T103 is optional in TS 24.380 §11.1.1 and
 *   this client has none). Its addresses that are not those in use are reported and taken at the next activation;
 * - <IPv6Preferred> and <IPv6-Required> are shown;
 * - the location user configuration data document of the active user profiles (§7.4) is read and shown
 *   ([readLocation]).
 */
class ConfigurationProcedures(private val client: McxClient) {
    /**
     * What was read of one document: its path, the status of the GET (0: none), whether it could be used and the entity
     * tag of the last successful GET (RFC 5874 §4: compared with a NOTIFY's "new-etag"), as the Linux client keeps it.
     */
    data class Reading(val document: String, val status: Int, val valid: Boolean, val etag: String? = null)

    /** An element or attribute fetched with [fetchNode]. */
    data class Node(val status: Int, val kind: String, val value: String)

    /** The last reading of each document: "ue-init-config", and "mcptt", "mcvideo", "mcdata" for the UE configurations. */
    val readings = ConcurrentHashMap<String, Reading>()
    val nodes = ConcurrentHashMap<String, Node>()

    @Volatile var ue: UeConfiguration = UeConfiguration()
        internal set
    /** The MCVideo and MCData UE configurations, by service. */
    @Volatile var services: Map<String, ServiceUeConfiguration> = emptyMap()
        internal set
    @Volatile var initial: InitialConfiguration = InitialConfiguration()
        internal set
    /** TS 24.484 §7.4: the location user configuration data document read ([readLocation]); null when none is held. */
    @Volatile var location: LocationUserConfig? = null
        private set
    /** Its path relative to the CMS XCAP root, entity tag and the GET's status (0: none). */
    @Volatile var locationReading: Reading? = null
        private set
    @Volatile var locationEtag: String? = null
        private set

    /** The call values of the service configurations read, by service. */
    @Volatile var calls: Map<String, ServiceCallSettings> = emptyMap()
        internal set

    private val config get() = client.config
    private val ueId get() = config.mcptt?.ueId ?: config.clientId

    private fun userOf(service: String): String? = when (service) {
        "mcvideo" -> config.mcvideo?.userId; "mcdata" -> config.mcdata?.userId; else -> config.mcptt?.userId
    }

    /** The MC services of this client, each with a UE configuration document. */
    private val ueServices get() = listOf("mcptt", "mcvideo", "mcdata").filter { userOf(it) != null }

    /** TS 24.484 §8.2.1A, §9.2.1A, §10.2.1A: users/<MC service ID>/<MCSUEID>. */
    private fun uePath(service: String) =
        "org.3gpp.$service.ue-config/users/${KeyClient.xcapSegment(userOf(service)!!)}/${KeyClient.xcapSegment(ueId)}"

    /** TS 24.484 §7.2.1.1: users/sip:<MCSUEID>/<MCSUEID>. */
    private val initialPath get() = "org.3gpp.mcptt.ue-init-config/users/${KeyClient.xcapSegment("sip:$ueId")}/${KeyClient.xcapSegment(ueId)}"

    /**
     * The documents of the configuration subscription besides the MCPTT ones (§7.2.2.12, §9.2.2.12, §10.2.2.12), and
     * the location user configuration data document once a profile read refers to one (§7.4.1.2, §7.4.2.12).
     */
    fun subscribedEntries(): List<String> =
        listOf(initialPath) + ueServices.filter { it != "mcptt" }.map(::uePath) + listOfNotNull(locationPath())

    /** The <LocationUserProfileURI> of each active user profile read, by service (§8.3.2.7, §9.3.2.7, §10.3.2.7). */
    fun locationProfileUris(): Map<String, String> = listOfNotNull(
        client.profile?.locationUserProfileUri?.let { "mcptt" to it },
        client.videoProfile()?.locationUserProfileUri?.let { "mcvideo" to it },
        client.mcdataProfile?.locationUserProfileUri?.let { "mcdata" to it }).toMap()

    /**
     * TS 24.484 §7.4.1.1: "Only one location user configuration data document is active and used at one time in an MC
     * UE", and the active profiles of the MC services refer to the same one (item 1)): that of the MCPTT user profile,
     * else of the MCVideo or the MCData one; §7.4.1.2: its path relative to the CMS XCAP root. Null when none refers to one.
     */
    fun locationPath(): String? = locationProfileUris().values.firstNotNullOfOrNull { LocationUserConfig.documentPath(it) }

    /**
     * TS 24.484 §6.3.3.2.2 and §7.4.1.2: retrieve the location user configuration data document of the active user
     * profiles, CMSXCAPROOTURI/org.3gpp.mcs.location-user-config/users/sip:<MCSERVICEID>/location-user-config-<INDEX>.xml,
     * with the access token, after the profiles and at each NOTIFY of the configuration subscription (§7.4.2.12). A
     * document that cannot be read (404: deleted, §6.3.5) is no longer held; an unreachable CMS leaves the one read last.
     */
    internal suspend fun readLocation(token: String) {
        val path = locationPath()
        if (path != locationReading?.document) { location = null; locationEtag = null }
        if (path == null) {
            if (locationProfileUris().isNotEmpty()) client.event("location user configuration: no usable URI")
            locationReading = null
            return
        }
        val response = runCatching { client.documents.get(path, token) }
            .getOrElse { client.event("location user configuration: ${it.message}"); null }
        if (response?.status == 200) {
            val etag = response.header("ETag")
            if (locationEtag != null && etag != locationEtag) client.event("location user configuration changed: $etag")
            locationEtag = etag
            location = runCatching { LocationUserConfig.parse(response.text) }
                .onFailure { client.event("location user configuration: ${it.message}") }.getOrNull()
            if (location != null) client.event("location user configuration read")
        } else if (response != null) {
            client.event("location user configuration: HTTP ${response.status}")
            if (response.status == 404) { location = null; locationEtag = null }
        }
        locationReading = Reading(path, response?.status ?: 0, location != null)
    }

    /** Read the initial configuration and each UE configuration; one that cannot be read changes nothing. */
    internal suspend fun read(token: String) {
        readInitial(token)
        for (service in ueServices) readUe(service, token)
    }

    /**
     * RFC 5874 §4: whether the document [path] a NOTIFY names with [newEtag] is the one held: "ue-init-config" or the UE
     * configuration of a service ([name]), read last at that path with that entity tag.
     */
    fun holds(name: String, path: String, newEtag: String?): Boolean {
        val held = readings[name] ?: return false
        return newEtag != null && newEtag == held.etag && path == org.openmcx.client.documents.DocumentSubscriptions.configurationDocument(held.document)?.path
    }

    /** Whether this client has the MC [service], with its UE configuration document. */
    fun servesUe(service: String?): Boolean = service in ueServices

    /** TS 24.484 §7.2.1.1: the MCS UE initial configuration document; one that cannot be read changes nothing. */
    internal suspend fun readInitial(token: String) {
        val before = otherAddresses()
        read("ue-init-config", initialPath, token) { initial = InitialConfiguration.parse(it) }
        otherAddresses().takeIf { it.isNotEmpty() && it != before }
            ?.let { client.event("UE initial configuration: other addresses, taken at the next activation: $it") }
    }

    /** TS 24.484 §8.2.1A, §9.2.1A, §10.2.1A: the UE configuration document of [service]; one that cannot be read changes nothing. */
    internal suspend fun readUe(service: String, token: String) = read(service, uePath(service), token) { text ->
        if (service == "mcptt") ue = UeConfiguration.parse(text)
        else services = services + (service to ServiceUeConfiguration.parse(text)
            .also { require(it.service == service) { "the document of another MC service" } })
    }

    private suspend fun read(name: String, path: String, token: String, take: (String) -> Unit) {
        val label = if (name == "ue-init-config") "UE initial configuration" else "UE configuration $name"
        val response = runCatching { client.documents.get(path, token) }.getOrElse { client.event("$label: ${it.message}"); null }
        val valid = response?.status == 200 && runCatching { take(response.text) }.onFailure { client.event("$label: ${it.message}") }.isSuccess
        if (response != null && response.status != 200) client.event("$label: HTTP ${response.status}")
        if (valid) client.event("$label read")
        // The entity tag of a 200 (one that could not be used too: the document is the CMS's as it is); a 404 drops it.
        val etag = if (response?.status == 200) response.header("ETag") else if (response?.status == 404) null else readings[name]?.etag
        readings[name] = Reading(path, response?.status ?: 0, valid, etag)
    }

    /** The addresses of the initial configuration that are not those this client uses, by element name. */
    fun otherAddresses(): Map<String, String> =
        mapOf("GMS-XCAP-root-URI" to config.gms, "CMS-XCAP-root-URI" to config.cms, "GMS-URI" to config.mcptt?.gmsSubscriptionPsi,
            "kms" to config.security?.kmsUri).mapNotNull { (element, used) ->
            initial.addresses[element]?.takeIf { !used.isNullOrEmpty() && it != used }?.let { element to it } }.toMap()

    /**
     * TS 24.484 §8.2.2.7, §9.2.2.7 <group-priority-hierarchy>: the priorities of [offered] and of [current], when the
     * offered group's is the higher one; null otherwise, or when the document does not list both.
     */
    fun higherPriorityGroup(service: McService, current: String?, offered: String?): Pair<Long, Long>? {
        val priorities = if (service == McService.MCPTT) ue.groupPriorities
            else services["mcvideo"]?.priorities?.get("Prioritized-MCVIDEO-Group").orEmpty()
        val from = priorities[current] ?: return null
        val to = priorities[offered] ?: return null
        return (to to from).takeIf { to > from }
    }

    /**
     * TS 24.581 §11.1.1: T100 to T104 from the MCVideo service configuration (TS 24.484 §9.4.2.7), where the provisioning
     * (`mcvideo.transmission_timers`) does not set them. A timer of 0 is not used.
     */
    fun transmissionTimers(): TransmissionTimers {
        val video = config.mcvideo ?: return TransmissionTimers()
        val read = calls["mcvideo"]?.transmissionTimers.orEmpty()
        fun timer(name: String, own: Long) = if (name in video.timersSet) own else read[name]?.takeIf { it > 0 } ?: own
        return video.timers.let { it.copy(t100Ms = timer("t100", it.t100Ms), t101Ms = timer("t101", it.t101Ms),
            t102Ms = timer("t102", it.t102Ms), t103Ms = timer("t103", it.t103Ms), t104Ms = timer("t104", it.t104Ms)) }
    }

    /** The path of a document by the word of [fetchNode], the Linux client's `config-fetch`. */
    private fun pathOf(document: String): String {
        fun service(suffix: String) = document.removeSuffix(suffix).trimEnd('-').ifEmpty { "mcptt" }
            .takeIf { it == "mcptt" && document == suffix || it != "mcptt" && it in ueServices }
            ?: throw IllegalArgumentException("config-fetch: unknown document $document")
        return when {
            document == "ue-init-config" -> initialPath
            document.endsWith("ue-config") -> uePath(service("ue-config"))
            document.endsWith("service-config") -> DocumentClient.serviceConfigurationPath(service("service-config"))
            document.endsWith("profile") -> service("profile").let { s ->
                DocumentClient.profilePath(s, userOf(s)!!, client.profileIndexOf(McService.valueOf(s.uppercase()))) }
            else -> throw IllegalArgumentException("config-fetch: unknown document $document")
        }
    }

    /**
     * TS 24.484 §6.3.8.2.2 and §6.3.11.2.2 (RFC 4825 §7.3, §7.6): fetch an element or, when the last step is "@<name>",
     * an attribute of a configuration document: the document's URI, "/~~/" and the node [selector].
     */
    suspend fun fetchNode(document: String, selector: String): Node {
        require(selector.isNotBlank()) { "config-fetch <document> <node selector>" }
        val attribute = selector.substringAfterLast('/').startsWith("@")
        val response = client.documents.get(pathOf(document) + "/~~/" + DocumentClient.nodeSelector(selector), client.requireToken())
        // RFC 4825 §8.2.2, §15.2: application/xcap-el+xml for an element, application/xcap-att+xml for an attribute.
        val good = response.status == 200 &&
            response.header("Content-Type")?.startsWith(if (attribute) "application/xcap-att+xml" else "application/xcap-el+xml") == true
        return Node(response.status, if (attribute) "attribute" else "element", if (good) response.text else "").also {
            nodes["$document $selector"] = it
            client.event("config-fetch $document $selector: ${it.status}${if (good) "" else ", no value"}")
        }
    }
}
