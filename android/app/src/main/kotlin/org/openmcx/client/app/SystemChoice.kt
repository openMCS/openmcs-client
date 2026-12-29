//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.openmcx.client.client.McxClient
import org.openmcx.client.client.MigrationChoice

/**
 * The partner system for the mobile network the phone is registered in (TS 24.484 §4.2.2.1.2, [MigrationChoice]): with the
 * automatic choice, the default, the app migrates and returns by itself once the network has stayed the same for 30 s and
 * the user is idle; else the user picks one of those for the network. Kept across restarts, for the user of the profile.
 */
object SystemChoice {
    private const val KEY = "migration_choice:"
    private const val POLL_MS = 5_000L
    private const val DUE_POLL_MS = 1_000L

    private var choice = MigrationChoice()
    private var key: String? = null
    /** Debug: the network to go by instead of the phone's ("none": without service), and the time it has to stay the same. */
    @Volatile var network: String? = null
    @Volatile var settleMs = MigrationChoice.SETTLE_MS

    val automatic: Boolean @Synchronized get() = choice.automatic
    val registered: String? @Synchronized get() = choice.network

    @Synchronized fun selectable(): List<String> = choice.selectable()
    @Synchronized fun known(domain: String): Boolean = choice.systems.any { it.domain == domain }

    @Synchronized
    fun setAutomatic(context: Context, on: Boolean) {
        choice.automatic = on
        store(context)
        Engine.log.add("choice of the partner system: ${if (on) "automatic" else "manual"}")
    }

    @Synchronized
    private fun store(context: Context) {
        key?.let { settings(context).edit().putString(it, choice.encode()).apply() }
    }

    private fun settings(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** The choice of the user of the imported profile, whose identity in their own system is [user]. */
    @Synchronized
    private fun load(context: Context, user: String) {
        if (key == KEY + user) return
        key = KEY + user
        choice = settings(context).getString(KEY + user, null)?.let { runCatching { MigrationChoice.decode(it) }.getOrNull() } ?: MigrationChoice()
    }

    /** Follows the network for as long as [client] is the app's. */
    suspend fun follow(context: Context, client: McxClient, user: String) {
        load(context, user)
        while (kotlin.coroutines.coroutineContext.isActive && Engine.client === client) {
            val waiting = try {
                step(context, client)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Engine.log.add("choice of the partner system: ${e.message ?: e}"); false
            }
            delay(if (waiting) DUE_POLL_MS else POLL_MS)
        }
    }

    /** One look at the network; true when one is waited for. */
    private suspend fun step(context: Context, client: McxClient): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val plmn = network?.takeIf { it != "none" } ?: if (network == null) NetworkStatus.registeredPlmn(context) else null
        val away = client.migration?.domain
        if (away == null) {
            val systems = client.partnerSystems(others = false)
            synchronized(this) { choice.systems = systems + choice.systems.filter { old -> systems.none { it.domain == old.domain } && old.domain in others } }
        }
        val (due, unhandled) = synchronized(this) { choice.registered(plmn, now); choice.due(now, settleMs) to choice.due(Long.MAX_VALUE, 0) }
        if (!due) return unhandled
        val status = client.status.value
        if (!status.mcptt.authorised || status.loggedOff || Engine.migrating || !idle()) return true
        if (away == null) {
            val own = client.configuration.initial.networks
            if (own.isEmpty()) return true // the own system's networks are not known (yet)
            val search = synchronized(this) { choice.own = own; !choice.isOwn() && choice.selectable().isEmpty() }
            if (search) {
                val systems = client.partnerSystems(others = true)
                synchronized(this) {
                    others = systems.map { it.domain }.toSet() - client.status.value.migratableSystems.toSet()
                    choice.systems = systems
                }
            }
        }
        val move = synchronized(this) {
            val move = if (choice.automatic) choice.decide(away) else MigrationChoice.Move.None.also { choice.leaveToUser() }
            store(context)
            move
        }
        when (move) {
            is MigrationChoice.Move.To -> {
                Engine.log.add("network $plmn: to the partner system ${move.domain}")
                Engine.migrate(context, move.domain)
            }
            MigrationChoice.Move.Back -> {
                Engine.log.add("network $plmn: back from the partner system $away")
                // In the engine's scope: this follower ends with the client.
                Engine.returnForNetwork(context)
            }
            MigrationChoice.Move.None -> {}
        }
        return false
    }

    /** The partner systems that only user profiles other than the active one name. */
    private var others: Set<String> = emptySet()

    /** No call, no communication and no emergency of this user that a change of the system would end. */
    private fun idle(): Boolean = Engine.mcptt?.active == null && Engine.mcvideo?.active == null &&
        Engine.mcdataMedia?.communications?.value.orEmpty().all { it.ended } &&
        Engine.fd?.records?.value.orEmpty().none { it.state.active } &&
        Engine.alertHandlers.none { it.inEmergencyState() } && Engine.mcvideo?.inEmergencyState != true
}
