//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.documents

import org.openmcx.client.body.McService
import org.openmcx.client.body.Xml
import org.openmcx.client.body.child
import org.openmcx.client.body.children
import org.openmcx.client.body.text
import org.w3c.dom.Element

/** A number of at most [max]; anything else is not the document's type. */
private fun number(text: String, max: Long): Long =
    text.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toLongOrNull()?.takeIf { it <= max }
        ?: throw DocumentError("not a number of at most $max: \"$text\"")

private fun Element.required(name: String): Element = child(name) ?: throw DocumentError("no <$name> in <$localName>")
private fun Element.isTrue() = text() in setOf("true", "1")
private const val UNSIGNED_INT = 0xFFFFFFFFL

/** A limit of a UE configuration document, a positiveInteger (TS 24.484 §8.2.2.3, §9.2.2.3, §10.2.2.3). */
private fun limit(element: Element?): Long? =
    element?.let { number(it.text(), UNSIGNED_INT).also { n -> if (n == 0L) throw DocumentError("<${it.localName}> is 0") } }

private fun ipv6Preferred(root: Element): Boolean = root.child("on-network")?.child("IPv6Preferred")?.isTrue() ?: false

/**
 * TS 24.484 §8.2.2.7: the settings of an MCPTT UE configuration document; a limit it does not have is null.
 * [groupPriorities]: the <group-priority-hierarchy> of each <MCPTT-Group-ID>, 0 the lowest, 7 the highest.
 */
data class UeConfiguration(val maxPrivateCalls: Long? = null, val maxGroupCalls: Long? = null, val maxTransmissions: Long? = null,
                           val groupPriorities: Map<String, Long> = emptyMap(), val ipv6Preferred: Boolean = false) {
    companion object {
        fun parse(text: String): UeConfiguration {
            val root = Xml.parse(text)
            if (root.localName != "mcptt-UE-configuration" || root.namespaceURI != "urn:3gpp:mcptt:mcpttUEConfig:1.0")
                throw DocumentError("not an MCPTT UE configuration document")
            val common = root.child("common")
            val call = common?.child("MCPTT-Group-Call")
            return UeConfiguration(limit(common?.child("private-call")?.child("Max-Simul-Call-N10")),
                limit(call?.child("Max-Simul-Call-N4")), limit(call?.child("Max-Simul-Trans-N5")),
                call?.child("Prioritized-MCPTT-Group")?.children("MCPTT-Group-Priority").orEmpty().associate {
                    it.required("MCPTT-Group-ID").text() to number(it.required("group-priority-hierarchy").text(), UNSIGNED_INT) },
                ipv6Preferred(root))
        }
    }
}

/**
 * TS 24.484 §9.2.2.7 and §10.2.2.7: the settings of an MCVideo or MCData UE configuration document ([service], by its
 * root element): the [limits] of <common> by element name ("Max-Simul-Trans-Nc5", …) and the <group-priority-hierarchy>
 * of each group by the list that has it ("Prioritized-MCVIDEO-Group", "SDS-Presentation-Priority", …).
 */
data class ServiceUeConfiguration(val service: String, val limits: Map<String, Long>, val priorities: Map<String, Map<String, Long>>,
                                  val ipv6Preferred: Boolean) {
    companion object {
        fun parse(text: String): ServiceUeConfiguration {
            val root = Xml.parse(text)
            val (service, prefix) = when (root.localName to root.namespaceURI) {
                "mcvideo-UE-configuration" to "urn:3gpp:mcvideo:mcvideoUEConfig:1.0" -> "mcvideo" to "MCVIDEO"
                "mcdata-UE-configuration" to "urn:3gpp:mcdata:mcdataUEConfig:1.0" -> "mcdata" to "MCData"
                else -> throw DocumentError("not an MCVideo or MCData UE configuration document")
            }
            val limits = mutableMapOf<String, Long>()
            val priorities = mutableMapOf<String, MutableMap<String, Long>>()
            for (item in root.child("common")?.children().orEmpty().flatMap { it.children() }) {
                if (item.namespaceURI != root.namespaceURI) continue
                if (item.localName.startsWith("Max-")) { limits[item.localName] = limit(item)!!; continue }
                for (entry in item.children("$prefix-Group-Priority"))
                    priorities.getOrPut(item.localName) { mutableMapOf() }[entry.required("$prefix-Group-ID").text()] =
                        number(entry.required("group-priority-hierarchy").text(), UNSIGNED_INT)
            }
            return ServiceUeConfiguration(service, limits, priorities, ipv6Preferred(root))
        }
    }
}

/**
 * TS 24.484 §7.2.2.7: the settings of an MCS UE initial configuration document for on-network operation: the
 * <Default-user-profile>, the floor participant's [timers] ("T100", …) in seconds, the [addresses] by element name, and
 * the <Server-URI> and <IPv6-Required> of each MC service ("mcptt", "mcvideo", "mcdata").
 */
data class InitialConfiguration(val domain: String = "", val defaultUser: String = "", val defaultProfile: Int? = null,
                                val timers: Map<String, Long> = emptyMap(), val addresses: Map<String, String> = emptyMap(),
                                val servers: Map<String, String> = emptyMap(), val ipv6Required: Map<String, Boolean> = emptyMap(),
                                /** The PLMN codes of <HPLMN> and <VPLMN>. */
                                val networks: List<String> = emptyList()) {
    /** The timer [name] in ms; null without one. A 0, which the document allows, gives no interval to retransmit at. */
    fun timerMs(name: String): Long? = timers[name]?.takeIf { it > 0 }?.times(1000)

    companion object {
        const val NS = "urn:3gpp:mcptt:mcpttUEinitConfig:1.0"

        fun parse(text: String): InitialConfiguration = parse(Xml.parse(text))

        /** The document [root], also inside another one (a partner system's in the user profile, [MigratablePartner]). */
        fun parse(root: Element): InitialConfiguration {
            if (root.localName != "mcptt-UE-initial-configuration" || root.namespaceURI != NS)
                throw DocumentError("not an MCS UE initial configuration document")
            val profile = root.child("Default-user-profile")
            val head = InitialConfiguration(root.getAttribute("domain"), profile?.getAttribute("User-ID") ?: "",
                profile?.let { number(it.getAttribute("user-profile-index"), 255).toInt() })
            val on = root.child("on-network") ?: return head
            val timers = on.required("Timers")
            val servers = on.required("App-Server-Info")
            val details = listOf("mcptt" to "MCPTT", "mcvideo" to "MCVideo", "mcdata" to "MCData").mapNotNull { (service, name) ->
                on.child("anyExt")?.child("$name-Service-Details")?.let { service to it } }
            return head.copy(
                timers = listOf("T100", "T101", "T103", "T104", "T132").associateWith { number(timers.required(it).text(), 255) },
                addresses = listOf("idms-auth-endpoint", "idms-token-endpoint", "http-proxy", "gms", "cms", "kms")
                    .associateWith { servers.required(it).text() } +
                    listOf("GMS-URI", "group-creation-XUI", "GMS-XCAP-root-URI", "CMS-XCAP-root-URI").associateWith { on.required(it).text() },
                servers = details.associate { (service, e) -> service to e.required("Server-URI").text() },
                ipv6Required = details.associate { (service, e) -> service to e.required("IPv6-Required").isTrue() },
                networks = (on.children("HPLMN") + on.children("VPLMN")).filter { it.namespaceURI == NS }.map { it.getAttribute("PLMN") }.filter { it.isNotEmpty() })
        }
    }
}

/**
 * TS 24.484 §8.3.2.1 item 10 g) xii): a partner system the user may migrate to, a <MigratablePartnerMCPTTSystemInfo> of
 * the MCPTT user profile: its [domain] (<PartnerMCPTTSystemId>), the UE initial configuration there, and the IdMS and
 * the client's identity at it (<MCIdM-Service-Details>); an empty string for what the entry does not give.
 */
data class MigratablePartner(val domain: String, val configuration: InitialConfiguration, val issuer: String = "", val clientId: String = "") {
    /** Whether the entry says enough to migrate: the IdMS, the client's identity there and the MCPTT server. */
    val complete: Boolean get() = issuer.isNotEmpty() && clientId.isNotEmpty() && !configuration.servers["mcptt"].isNullOrEmpty()

    companion object {
        /** More entries than this are refused, as the Linux client. */
        private const val MAX = 64

        /** The partner systems of the MCPTT user profile [root], or of an MCVideo or MCData one (TS 24.484 §9.3.2.1, §10.3.2.1). */
        fun ofProfile(root: Element, of: McService = McService.MCPTT): List<MigratablePartner> {
            val (service, ns) = when (of) {
                McService.MCPTT -> "MCPTT" to UserProfile.NS
                McService.MCVIDEO -> "MCVideo" to org.openmcx.client.mcvideo.McvideoProfile.NS
                McService.MCDATA -> "MCData" to org.openmcx.client.mcdata.McdataProfile.NS
            }
            fun Element.kids(name: String, ns: String) = children(name).filter { it.namespaceURI == ns }
            fun Element.kid(name: String, ns: String) = kids(name, ns).firstOrNull()
            val entries = root.kids("OnNetwork", ns).flatMap { it.kids("anyExt", ns) }
                .flatMap { it.kids("MigratablePartner${service}SystemInfo", ns) }
            if (entries.size > MAX) throw DocumentError("more than $MAX partner systems")
            return entries.map { entry ->
                val ue = entry.kid("mcptt-UE-initial-configuration", InitialConfiguration.NS)
                    ?: throw DocumentError("no <mcptt-UE-initial-configuration> in <${entry.localName}>")
                val idm = ue.kid("on-network", InitialConfiguration.NS)?.kid("anyExt", InitialConfiguration.NS)
                    ?.kid("MCIdM-Service-Details", InitialConfiguration.NS)
                MigratablePartner(entry.required("Partner${service}SystemId").text().trim().removePrefix("sip:"), InitialConfiguration.parse(ue),
                    idm?.required("Server-URI")?.text()?.trim() ?: "",
                    idm?.kid("anyExt", InitialConfiguration.NS)?.required("Idm-Client-Id")?.text()?.trim() ?: "")
            }
        }
    }
}

/**
 * TS 24.484 §8.4.2.7 and §9.4.2.7: the call values of a service configuration document that are the client's to keep:
 * MCPTT <max-duration-without-floor-control> of <private-call> (ms), and the MCVideo T100 to T104 of
 * <tc-timers-counters-R14> (ms, "t100" …).
 */
data class ServiceCallSettings(val privateMaxWithoutFloorMs: Long? = null, val transmissionTimers: Map<String, Long> = emptyMap()) {
    companion object {
        private val TIMERS = mapOf("T100-transmission-request" to "t100", "T101-transmission-end-request" to "t101",
            "T102-queue-position-request" to "t102", "T103-receive-media-request" to "t103", "T104-receive-media-release" to "t104")
        private val DURATION = Regex("P(?:(\\d{1,9})D)?(?:T(?=\\d)(?:(\\d{1,9})H)?(?:(\\d{1,9})M)?(?:(\\d{1,9})(?:\\.(\\d{1,3}))?S)?)?")

        fun parse(text: String): ServiceCallSettings {
            val on = Xml.parse(text).child("service-configuration-params")?.child("on-network") ?: return ServiceCallSettings()
            val timers = on.children("anyExt").firstNotNullOfOrNull { it.child("tc-timers-counters-R14") }
            return ServiceCallSettings(
                on.child("private-call")?.child("max-duration-without-floor-control")?.let { durationMs(it.text()) },
                TIMERS.mapNotNull { (element, name) -> timers?.child(element)?.let { name to number(it.text(), 255) * 1000 } }.toMap())
        }

        /**
         * An xs:duration (XML Schema Part 2 §3.2.6) in ms: days, hours, minutes and seconds. Years and months, which have
         * no fixed length, and a negative duration are refused.
         */
        fun durationMs(text: String): Long {
            val parts = DURATION.matchEntire(text)?.groupValues?.drop(1)?.takeIf { p -> p.take(4).any { it.isNotEmpty() } }
                ?: throw DocumentError("not a duration: \"$text\"")
            fun part(i: Int) = parts[i].ifEmpty { "0" }.toLong()
            return (((part(0) * 24 + part(1)) * 60 + part(2)) * 60 + part(3)) * 1000 + parts[4].padEnd(3, '0').toLong()
        }
    }
}
