//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.client

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The choice of the MC system for the network (PLMN) the phone is registered in (TS 24.484 §4.2.2.1.2), as the Linux
 * client's core/migration_choice.hpp. A partner system is one for the network when its entry in the user profile has the
 * network's PLMN code in <HPLMN> or <VPLMN> (§4.2.2.1.2.2.2 conditions 1 and 2; condition 3, the S-NSSAI of an entry, is
 * not looked at: an app is not told the allowed NSSAI).
 *
 * Left to the implementation: the first system of the profile when several are for the network; a network of the user's
 * own system leads back there, and one that is nobody's changes nothing. A network must stay the same for [SETTLE_MS] before
 * it counts, and leads to one attempt: neither a failed migration nor the user's own choice since is overruled until the
 * network changes.
 */
class MigrationChoice {
    /** A partner system of the user profile and the networks of its entry. */
    data class System(val domain: String, val networks: List<String>)

    sealed interface Move {
        data object None : Move
        data object Back : Move
        data class To(val domain: String) : Move
    }

    /** The client chooses; else the user. */
    var automatic = true
        set(on) { if (on && !field) handled = null; field = on }

    /** The PLMN the phone is registered in, null for none; since when; and the one that has been acted on. */
    var network: String? = null; private set
    private var since = 0L
    private var handled: String? = null

    /** The networks of the user's own system, and the partner systems, those of the active user profile first. */
    var own: List<String> = emptyList()
    var systems: List<System> = emptyList()

    fun registered(plmn: String?, now: Long) {
        val digits = plmn?.let(::digits)
        if (digits == network) return
        network = digits; since = now
        // Without a network in between the same one counts as unchanged: a gap in the coverage is no change.
        if (digits != null && digits != handled) handled = null
    }

    /** The network has stayed the same for the time and has not been acted on. */
    fun due(now: Long, settle: Long = SETTLE_MS): Boolean = network != null && network != handled && now >= since + settle

    fun isOwn(): Boolean = network in own.mapNotNull(::digits)

    /** The partner systems the user may choose from (§4.2.2.1.2.2.3): those for the network; all without a network. */
    fun selectable(): List<String> = systems.filter { s -> network == null || s.networks.any { digits(it) == network } }.map { it.domain }

    /** The user chooses: the network leads to nothing. */
    fun leaveToUser() { handled = network }

    /**
     * What a due network asks for; [away]: the partner system the user is in, null in the own one. The network has been
     * acted on then, except where the user returns only to go on to another partner system.
     */
    fun decide(away: String?): Move {
        if (isOwn()) { handled = network; return if (away == null) Move.None else Move.Back }
        val there = selectable()
        if (there.isEmpty() || away in there) { handled = network; return Move.None }
        if (away != null) return Move.Back
        handled = network
        return Move.To(there.first())
    }

    /** What is kept over a restart of the app: all but the network, which the phone tells. */
    fun encode(): String = buildJsonObject {
        put("automatic", JsonPrimitive(automatic)); handled?.let { put("handled", JsonPrimitive(it)) }
        put("own", JsonArray(own.map(::JsonPrimitive)))
        put("systems", JsonArray(systems.map { s ->
            buildJsonObject { put("domain", JsonPrimitive(s.domain)); put("networks", JsonArray(s.networks.map(::JsonPrimitive))) }
        }))
    }.toString()

    companion object {
        const val SETTLE_MS = 30_000L

        /** A PLMN code as its digits: "262-01" and "26201" are the same one. Null for anything else. */
        fun digits(text: String): String? = Regex("(\\d{3})-?(\\d{2,3})").matchEntire(text)?.let { it.groupValues[1] + it.groupValues[2] }

        fun decode(text: String): MigrationChoice = MigrationChoice().apply {
            val root = Json.parseToJsonElement(text) as JsonObject
            fun texts(of: JsonObject, name: String) = of.getValue(name).jsonArray.map { it.jsonPrimitive.content }
            automatic = root.getValue("automatic").jsonPrimitive.boolean
            handled = root["handled"]?.jsonPrimitive?.content
            own = texts(root, "own")
            systems = root.getValue("systems").jsonArray.map { it.jsonObject }.map { System(it.getValue("domain").jsonPrimitive.content, texts(it, "networks")) }
        }
    }
}
