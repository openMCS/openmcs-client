//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.mcvideo

import org.openmcx.client.body.ResourceLists
import org.openmcx.client.security.KmsDocuments
import org.openmcx.client.sip.Dialog
import org.openmcx.client.sip.SipRequest
import org.openmcx.client.sip.SipResponse
import org.openmcx.client.sip.UserAgent
import java.util.concurrent.ConcurrentHashMap

/**
 * The GKTP subscriptions (xcap-diff, TS 24.481 §6.3.13.2.1): each one's group by Call-ID, so a NOTIFY finds its group
 * even before the SUBSCRIBE's 2xx, the dialog of each one accepted, so it can be refreshed (RFC 6665 §4.1.2.2) and
 * ended (§4.1.2.3) in it, and when its refresh is due ([clock], milliseconds).
 */
internal class GroupKeySubscriptions(private val clock: () -> Long = System::currentTimeMillis) {
    private val groups = ConcurrentHashMap<String, String>()
    private val dialogs = ConcurrentHashMap<String, Dialog>()
    private val refreshAt = ConcurrentHashMap<String, Long>()
    private val closing: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * A SUBSCRIBE for [group] is to be sent with [callId]: false, and nothing kept, when a subscription for [group] is
     * held already, sent or accepted and not being ended by this client. One subscription per <GKTPs> document: the
     * service authorisation and the group document (groupAccessGiven) both ask for the group's key, and two initial
     * SUBSCRIBEs would be two subscriptions to one resource, either of which the notifier may end (RFC 6665 §4.2.2;
     * client suite 5.1, TBF-4, as the Linux client).
     */
    @Synchronized
    fun sent(callId: String, group: String): Boolean {
        if (groups.any { (held, heldGroup) -> heldGroup == group && held != callId && held !in closing }) return false
        groups[callId] = group
        return true
    }

    /**
     * Its 2xx came (the initial SUBSCRIBE's or a refresh's): [dialog] is the subscription's dialog, active for
     * [grantedSeconds] (RFC 6665 §4.1.2.1). The refresh is due at nine tenths of it: an implementation choice within
     * RFC 6665 4.1.2.2 (any time before expiry).
     */
    fun accepted(dialog: Dialog, grantedSeconds: Long) {
        if (!groups.containsKey(dialog.callId)) return
        dialogs[dialog.callId] = dialog
        if (grantedSeconds > 0) refreshAt[dialog.callId] = clock() + grantedSeconds * 900
        else refreshAt.remove(dialog.callId)
    }

    /** It was refused, or a NOTIFY ended it (Subscription-State terminated). */
    fun ended(callId: String) { groups.remove(callId); dialogs.remove(callId); refreshAt.remove(callId); closing.remove(callId) }

    /**
     * TS 33.180 clause 5.7.3 with RFC 6665 section 4.1.3: whether a NOTIFY with Subscription-State [state] on [callId]
     * says that the user has no more part in the group: "terminated" with the reason "noresource" or "rejected", on a
     * subscription this client did not end itself. Any other reason says nothing on the membership.
     */
    fun revoked(callId: String, state: String?): Boolean {
        val parts = state.orEmpty().lowercase().split(';').map { it.trim().replace(" ", "") }
        return parts.first() == "terminated" && callId !in closing && parts.any { it == "reason=noresource" || it == "reason=rejected" }
    }

    /** Whether [callId] is a subscription of this client that it is not ending itself. */
    fun live(callId: String): Boolean = groups.containsKey(callId) && callId !in closing

    /** The subscription of [callId] with its group, when its dialog is known (a refused GMK: subscribed to again). */
    fun held(callId: String): Pair<Dialog, String>? = dialogs[callId]?.let { d -> groups[callId]?.let { d to it } }

    /** When the next refresh is due (milliseconds of [clock]), or null when none is. */
    fun nextRefresh(): Long? = refreshAt.values.minOrNull()

    /** The subscriptions due for a refresh now, with their groups; each is off the schedule until [accepted] again. */
    fun due(): List<Pair<Dialog, String>> {
        val now = clock()
        return refreshAt.entries.filter { it.value <= now }.mapNotNull { (callId, _) ->
            refreshAt.remove(callId)
            val dialog = dialogs[callId]; val group = groups[callId]
            if (dialog != null && group != null) dialog to group else null
        }
    }

    /** The groups subscribed to (sent or accepted). */
    fun groupsSubscribed(): Set<String> = groups.values.toSet()

    /** The group of the subscription with [callId], if it is one of these. */
    fun group(callId: String): String? = groups[callId]

    /**
     * The dialogs to end, taken out so each is ended once. The group stays known by Call-ID, so the notifier's final
     * NOTIFY (Subscription-State terminated, RFC 6665 §4.1.2.3) is still answered.
     */
    fun takeDialogs(): List<Dialog> = dialogs.keys.toList().mapNotNull { refreshAt.remove(it); closing.add(it); dialogs.remove(it) }

    companion object {
        const val EVENT = "xcap-diff"
        const val ACCEPT = "application/xcap-diff+xml"
        /**
         * RFC 5875 §4.5 (TS 24.481 §6.3.13.2.1 sends the SUBSCRIBE "according to ... IETF RFC 5875"): "The default
         * expiration time for subscriptions within this package is 3600 seconds"; the GKTP subscriptions ask for it.
         */
        const val EXPIRES_SECONDS = 3600L
        /**
         * After a refused GMK the notifier drops the subscription (RFC 6665 §4.2.2): it is refreshed this much later,
         * which subscribes again (an implementation choice, as the Linux client: after the 32 s of RFC 3261 timer F, in
         * which a notifier that lost the answer still holds it).
         */
        const val RETRY_MS = 40_000L

        /**
         * RFC 6665 §4.1.2.1: the Expires of the 2xx "indicates the actual duration for which the subscription will
         * remain active"; a 2xx "MUST contain an Expires header field" (without one: the duration asked for).
         */
        fun granted(response: SipResponse): Long =
            response.headers["Expires"]?.trim()?.toLongOrNull() ?: EXPIRES_SECONDS

        /**
         * TS 24.481 §6.3.13.2.1: the "SIP re-SUBSCRIBE request" in [dialog] (RFC 6665 §4.1.2.2: "on the same dialog")
         * with the application/resource-lists+xml body of [group]'s <GKTPs>, asking for [EXPIRES_SECONDS] again.
         */
        fun refresh(ua: UserAgent, dialog: Dialog, group: String): SipRequest {
            val request = ua.inDialog(dialog, "SUBSCRIBE")
            request.headers.add("Event", EVENT).add("Accept", ACCEPT).add("Expires", EXPIRES_SECONDS.toString())
                .add("Content-Type", ResourceLists.CONTENT_TYPE)
            val body = KmsDocuments.gktpResourceList(group).toByteArray()
            return SipRequest(request.method, request.uri, request.headers, body)
        }

        /** RFC 6665 §4.1.2.3: the SUBSCRIBE in [dialog] that ends the subscription (Expires 0). */
        fun unsubscribe(ua: UserAgent, dialog: Dialog): SipRequest {
            val request = ua.inDialog(dialog, "SUBSCRIBE")
            request.headers.add("Event", EVENT).add("Accept", ACCEPT).add("Expires", "0")
            return request
        }
    }
}
