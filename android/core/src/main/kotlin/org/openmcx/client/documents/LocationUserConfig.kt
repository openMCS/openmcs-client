//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.documents

import org.openmcx.client.body.Xml
import org.openmcx.client.body.children
import org.openmcx.client.body.descendants
import org.openmcx.client.body.text
import org.w3c.dom.Element

/**
 * The location user configuration data document of TS 24.484 §7.4, as the Linux client reads it
 * (core/location_user_config.hpp):
 * - [domain]: the "domain" attribute (§7.4.2.1 item 1), the domain name of the mission critical organization;
 * - [serviceIds]: the <mc-service-id> elements (item 2), the MC service IDs for which the document is valid;
 * - [defaultConfigUri]: <default-location-config-URI> (item 3, TS 24.283 §7.1.3.4); null when absent;
 * - [granted]: the actions (item 5 b) set to "true" in a <rule> without conditions: for any MC user or group;
 * - [grantedTo]: the actions set to "true" in a <rule> whose <conditions> are an <identity> (item 5 a), by action, the
 *   identities of its <one> elements (RFC 4745 §7.1); a rule with another condition is left out;
 * - [reportingDisabled]: the OpenMCS <location-reporting-disabled> in the <anyExt> (item 4).
 * The client acts on none of it: the rules' rights are checked by the servers the requests go to (TS 24.379 §13.3.2.3,
 * §13.3.3.3, TS 24.283), and the location reporting configuration comes from the participating function (TS 24.379
 * §13.3.2) or the location management server (TS 24.545 §6.2.2).
 */
data class LocationUserConfig(
    val domain: String,
    val serviceIds: List<String>,
    val defaultConfigUri: String? = null,
    val granted: Set<String> = emptySet(),
    val grantedTo: Map<String, List<String>> = emptyMap(),
    val reportingDisabled: Boolean = false,
) {
    companion object {
        /** TS 24.484 §7.4.2.2: the AUID. */
        const val AUID = "org.3gpp.mcs.location-user-config"

        /** TS 24.484 §7.4.2.1 item 5 b): the actions of a <rule>. */
        val ACTIONS = listOf("allow-request-location-of-users", "allow-request-location-of-groups",
            "allow-to-share-location-information", "allow-subscription-on-location-information",
            "allow-change-location-configuration-of-users")

        private val DOCUMENT_NAME = Regex("location-user-config-[0-9]{1,3}\\.xml")

        /**
         * TS 24.484 §7.4.1.2: "The XCAP URI used by the MCS client to access the location user configuration data
         * document shall be CMSXCAPROOTURI/org.3gpp.mcs.location-user-config/users/sip:<MCSERVICEID>/
         * location-user-config-<INDEX>.xml": the path of that document relative to the CMS XCAP root, from the URI a user
         * profile refers to (<LocationUserProfileURI>, §8.3.2.7, §9.3.2.7, §10.3.2.7). Null for a URI naming no such
         * document.
         */
        fun documentPath(uri: String?): String? {
            if (uri == null) return null
            val prefix = "$AUID/users/"
            val at = uri.indexOf(prefix)
            if (at < 0 || (at > 0 && uri[at - 1] != '/')) return null
            val rest = uri.substring(at + prefix.length)
            val slash = rest.indexOf('/')
            if (slash <= 0 || !DOCUMENT_NAME.matches(rest.substring(slash + 1))) return null
            return uri.substring(at)
        }

        /**
         * TS 24.484 §8.3.2.1, §9.3.2.1, §10.3.2.1: the <LocationUserProfileURI> in the <anyExt> of the <Common> element of
         * a user profile; null when absent.
         */
        fun profileUri(root: Element): String? = root.children("Common").flatMap { it.children("anyExt") }
            .flatMap { it.children("LocationUserProfileURI") }.firstNotNullOfOrNull { it.text().ifEmpty { null } }

        /**
         * Reads a location user configuration data document; a [DocumentError] for one without the
         * <location-user-configuration-data> root, its "domain" attribute or an <mc-service-id> (§7.4.2.1 items 1, 2).
         */
        fun parse(text: String): LocationUserConfig {
            val root = Xml.parse(text)
            if (root.localName != "location-user-configuration-data") throw DocumentError("not a location user configuration data document")
            val domain = root.getAttribute("domain").trim().ifEmpty { throw DocumentError("no domain attribute") }
            val ids = root.children("mc-service-id").map { it.text() }.filter { it.isNotEmpty() }.take(16)
            if (ids.isEmpty()) throw DocumentError("no mc-service-id")
            val granted = mutableSetOf<String>()
            val grantedTo = linkedMapOf<String, MutableList<String>>()
            for (rule in root.children("ruleset").flatMap { it.children("rule") }) {
                val kinds = rule.children("conditions").firstOrNull()?.children().orEmpty()
                // RFC 4745 §10.1: a rule applies when all its conditions hold; the client evaluates <identity> only.
                if (kinds.isNotEmpty() && (kinds.size != 1 || kinds[0].localName != "identity")) continue
                val identities = kinds.firstOrNull()?.children("one")?.map { it.getAttribute("id").trim() }?.filter { it.isNotEmpty() }
                if (identities != null && identities.isEmpty()) continue
                for (action in rule.children("actions").flatMap { it.children() }) {
                    if (action.localName !in ACTIONS || action.text() !in setOf("true", "1")) continue
                    if (identities == null) granted += action.localName
                    else grantedTo.getOrPut(action.localName) { mutableListOf() } += identities
                }
            }
            return LocationUserConfig(
                domain = domain,
                serviceIds = ids,
                defaultConfigUri = root.children("default-location-config-URI").firstOrNull()?.text()?.ifEmpty { null },
                granted = granted,
                grantedTo = grantedTo,
                reportingDisabled = root.children("anyExt").any { it.descendants("location-reporting-disabled").isNotEmpty() },
            )
        }
    }
}
