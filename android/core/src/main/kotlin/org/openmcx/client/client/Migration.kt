//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.client

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import org.openmcx.client.documents.MigratablePartner
import org.openmcx.client.idms.StoredSession
import org.openmcx.client.idms.Tokens

/**
 * Migration of the user to a partner system (TS 24.379 §7A.2, TS 24.281 §7A.2, TS 23.280 §10.6.3): the client's
 * provisioning there, as the Linux client's core/migration.cpp. The user migrates with MCPTT, MCVideo and MCData
 * at once (TS 24.282 §7A.2), or without MCVideo or MCData when that service is not permitted.
 */
object Migration {
    /** The members of the provisioning that belong to the user's own system and have no place in a partner's. */
    private val OWN = listOf("mcdata", "mcvideo", "partners", "endpoints", "lms", "http")
    private val OWN_MCDATA = listOf("groups", "functional_aliases", "adhoc_security_groups", "msgstore", "notification")
    private val OWN_SIP = listOf("ims_aka_pcscf")
    private val OWN_MCPTT = listOf("groups", "profile_index", "functional_aliases", "adhoc_security_groups", "cms_subscription_psi",
        "gms_subscription_psi", "authorise_by_register", "floor_priority")
    private val OWN_MCVIDEO = listOf("groups", "chat_groups", "functional_aliases", "adhoc_security_groups", "priority")
    private val OWN_SECURITY = listOf("kms_id", "kms_via_proxy")

    /** Whether [domain] is a domain name: the app names a partner system's files and Keystore entry after it. */
    fun validDomain(domain: String): Boolean = Regex("[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)*").matches(domain)

    /**
     * The provisioning bundle of this client in the system [partner]: the addresses of its UE initial configuration (TS
     * 24.484 §7.2.2.7), the user's identities there from the ID token ([tokens]), the groups of the user profile there,
     * and what no document gives (the SIP core's address, the SIP credential) from `partners.<domain>` of the
     * user's own provisioning [home], a JSON merge patch (RFC 7396). [profileIndex]: the "user-profile-index" of the
     * user profile selected in the user's own system. [video] and [videoProfileIndex], [data] and
     * [dataProfileIndex]: the same of the MCVideo and MCData user profiles, null when one does not name the partner
     * system. The addresses of the message store and the notification server there are in no document either.
     */
    fun configuration(home: JsonObject, partner: MigratablePartner, tokens: Tokens, profileIndex: Int, video: MigratablePartner? = null,
                      videoProfileIndex: Int = 1, data: MigratablePartner? = null, dataProfileIndex: Int = 1): JsonObject {
        val ue = partner.configuration
        fun address(name: String) = ue.addresses[name].orEmpty()
        val user = tokens.mcpttId ?: throw ConfigError("the partner system's ID token names no MCPTT ID")
        val identity = tokens.sipUri ?: throw ConfigError("the partner system's ID token names no SIP identity")
        val mcptt = home.section("mcptt")
        val primary = (mcptt["user_id"] as? JsonPrimitive)?.content ?: throw ConfigError("missing user_id")
        val next = home.minus(OWN.toSet()).toMutableMap()
        next.text("domain", identity.substringAfter('@').substringBefore(';').substringBefore(':'))
        tokens.clientId?.let { next.text("client_id", it) }
        next.section("sip", home.section("sip") - OWN_SIP.toSet()) { text("public_user_id", identity) }
        // The endpoints come from the partner IdMS's discovery document; no user name or password: the tokens suffice.
        next.section("idms", home.section("idms").filterKeys { it in setOf("redirect_uri", "token_renewal_lead_s", "token_refresh_before_s") }) {
            text("issuer", partner.issuer); text("client_id", partner.clientId)
        }
        next.text("cms", address("CMS-XCAP-root-URI"))
        next.text("gms", address("GMS-XCAP-root-URI"))
        val mcvideo = home["mcvideo"] as? JsonObject
        val videoPsi = video?.configuration?.servers?.get("mcvideo")
        val withoutVideo = when {
            mcvideo == null -> null
            videoPsi.isNullOrEmpty() -> "the MCVideo user profile does not allow it"
            tokens.mcvideoId == null -> "no MCVideo ID in the partner system"
            else -> null
        }
        if (mcvideo != null && withoutVideo == null) next.section("mcvideo", mcvideo - OWN_MCVIDEO.toSet()) {
            text("user_id", tokens.mcvideoId!!)
            text("psi", videoPsi!!)
            put("migration", buildJsonObject {
                put("domain", JsonPrimitive(partner.domain))
                put("primary_id", mcvideo["user_id"] ?: throw ConfigError("missing user_id")); put("profile_index", JsonPrimitive(videoProfileIndex))
            })
        }
        val mcdata = home["mcdata"] as? JsonObject
        val dataPsi = data?.configuration?.servers?.get("mcdata")
        val withoutData = when {
            mcdata == null -> null
            dataPsi.isNullOrEmpty() -> "the MCData user profile does not allow it"
            tokens.mcdataId == null -> "no MCData ID in the partner system"
            else -> null
        }
        if (mcdata != null && withoutData == null) next.section("mcdata", mcdata - OWN_MCDATA.toSet()) {
            text("user_id", tokens.mcdataId!!)
            text("psi", dataPsi!!)
            put("migration", buildJsonObject {
                put("domain", JsonPrimitive(partner.domain))
                put("primary_id", mcdata["user_id"] ?: throw ConfigError("missing user_id")); put("profile_index", JsonPrimitive(dataProfileIndex))
            })
        }
        next.section("mcptt", mcptt - OWN_MCPTT.toSet()) {
            text("user_id", user)
            text("psi", ue.servers["mcptt"] ?: throw ConfigError("the partner system's configuration is incomplete"))
            address("GMS-URI").takeIf { it.isNotEmpty() }?.let { text("gms_subscription_psi", it) }
            put("migration", buildJsonObject {
                put("domain", JsonPrimitive(partner.domain)); put("primary_id", JsonPrimitive(primary)); put("profile_index", JsonPrimitive(profileIndex))
                withoutVideo?.let { put("without_mcvideo", JsonPrimitive(it)) }
                withoutData?.let { put("without_mcdata", JsonPrimitive(it)) }
            })
        }
        (home["security"] as? JsonObject)?.let { security ->
            next.section("security", security - OWN_SECURITY.toSet()) {
                text("kms_uri", address("kms"))
                text("gms_uri", address("gms").trimEnd('/') + "/org.openmobilealliance.groups")
            }
        }
        address("http-proxy").takeIf { it.isNotEmpty() }?.let { next["http"] = JsonObject(mapOf("proxy" to JsonPrimitive(it))) }
        // Of a service the user migrates without, nothing.
        val without = listOfNotNull("mcvideo".takeUnless { it in next }, "mcdata".takeUnless { it in next })
        return merge(JsonObject(next), JsonObject(overrides(home, partner.domain) - without.toSet()))
    }

    /** `partners.<domain>` of the provisioning [home]; empty without one. */
    fun overrides(home: JsonObject, domain: String): JsonObject =
        ((home["partners"] as? JsonObject)?.get(domain) as? JsonObject) ?: JsonObject(emptyMap())

    /** RFC 7396: [target] with [patch] applied: objects merged, null removes a member, anything else replaces it. */
    fun merge(target: JsonObject, patch: JsonObject): JsonObject {
        val out = target.toMutableMap()
        for ((name, value) in patch) when (value) {
            is JsonNull -> out.remove(name)
            is JsonObject -> out[name] = merge(out[name] as? JsonObject ?: JsonObject(emptyMap()), value)
            else -> out[name] = value
        }
        return JsonObject(out)
    }

    /**
     * A stay in a partner system as the app stores it (sealed: it has tokens and may have a password): the provisioning
     * there ([configuration]) and, as [StoredSession] texts, the sign-in there and that of the user's own system for the
     * return; null for one without a refresh token.
     */
    data class Stay(val bundle: JsonObject, val homeSession: String?, val session: String?) {
        fun encode(): String = buildJsonObject {
            put("bundle", bundle); put("home_session", JsonPrimitive(homeSession)); put("session", JsonPrimitive(session))
        }.toString()

        /** Whether the stay is one of the user of the provisioning [home], not of a profile replaced since. */
        fun of(home: ClientConfig): Boolean =
            runCatching { ClientConfig.parse(bundle.toString()).mcptt?.migration?.primaryId == home.mcptt?.userId }.getOrDefault(false)

        companion object {
            fun decode(text: String): Stay {
                val root = Json.parseToJsonElement(text) as? JsonObject ?: throw ConfigError("not a stored migration")
                fun text(name: String) = (root[name] as? JsonPrimitive)?.contentOrNull
                return Stay(root.section("bundle"), text("home_session"), text("session"))
            }
        }
    }

    private fun JsonObject.section(name: String) = this[name] as? JsonObject ?: throw ConfigError("missing object $name")
    private fun MutableMap<String, JsonElement>.text(name: String, value: String) { put(name, JsonPrimitive(value)) }
    private fun MutableMap<String, JsonElement>.section(name: String, from: Map<String, JsonElement>,
            change: MutableMap<String, JsonElement>.() -> Unit) { put(name, JsonObject(from.toMutableMap().apply(change))) }
}
