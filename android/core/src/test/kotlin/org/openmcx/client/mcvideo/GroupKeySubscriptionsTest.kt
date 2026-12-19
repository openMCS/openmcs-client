//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.mcvideo

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openmcx.client.sip.Dialog
import org.openmcx.client.sip.NameAddr
import org.openmcx.client.sip.UaIdentity
import org.openmcx.client.sip.UserAgent

/** The GKTP subscriptions are kept with their dialogs, and ended in them at log-off (RFC 6665 §4.1.2.3). */
class GroupKeySubscriptionsTest {
    private fun dialog(callId: String) = Dialog(callId = callId, localTag = "l", remoteTag = "r",
        localUri = NameAddr("sip:alice.mcvideo@mcx.test"), remoteUri = NameAddr("sip:mcvideo@mcx.test"),
        remoteTarget = "sip:mcvideo@10.0.0.1", routeSet = listOf("<sip:pcscf@10.0.0.2;lr>"), localSeq = 1)

    @Test fun `a NOTIFY finds its group before and after the 2xx`() {
        val subs = GroupKeySubscriptions()
        subs.sent("c1", "sip:g1@mcx.test")
        assertEquals("sip:g1@mcx.test", subs.group("c1"))
        subs.accepted(dialog("c1"), 3600)
        assertEquals("sip:g1@mcx.test", subs.group("c1"))
        assertNull(subs.group("other"))
    }

    @Test fun `log-off takes every accepted dialog once and keeps the group for the final NOTIFY`() {
        val subs = GroupKeySubscriptions()
        subs.sent("c1", "sip:g1@mcx.test"); subs.accepted(dialog("c1"), 3600)
        subs.sent("c2", "sip:g2@mcx.test"); subs.accepted(dialog("c2"), 3600)
        subs.sent("c3", "sip:g3@mcx.test") // no 2xx yet: no dialog to end
        assertEquals(setOf("c1", "c2"), subs.takeDialogs().map { it.callId }.toSet())
        assertTrue(subs.takeDialogs().isEmpty())
        assertEquals("sip:g1@mcx.test", subs.group("c1"))
        subs.ended("c1")
        assertNull(subs.group("c1"))
    }

    @Test fun `only the notifier's noresource or rejected says that the user left the group`() {
        val subs = GroupKeySubscriptions()
        subs.sent("c1", "sip:g1@mcx.test"); subs.accepted(dialog("c1"), 3600)
        assertTrue(subs.revoked("c1", "terminated;reason=noresource"))
        assertTrue(subs.revoked("c1", "Terminated ; reason=rejected;retry-after=5"))
        for (state in listOf("terminated;reason=timeout", "terminated;reason=deactivated", "terminated", "active;expires=5", null))
            assertTrue("$state", !subs.revoked("c1", state))
        subs.takeDialogs() // ended by this client: its final NOTIFY says nothing on the membership
        assertTrue(!subs.revoked("c1", "terminated;reason=noresource"))
    }

    @Test fun `a subscription is live until it ends or this client ends it`() {
        val subs = GroupKeySubscriptions()
        subs.sent("c1", "sip:g1@mcx.test")
        assertTrue(subs.live("c1")) // before its 2xx too: the notifier may end it first
        subs.accepted(dialog("c1"), 3600)
        assertTrue(subs.live("c1"))
        subs.takeDialogs()
        assertTrue(!subs.live("c1"))
        subs.sent("c2", "sip:g2@mcx.test"); subs.ended("c2")
        assertTrue(!subs.live("c2") && !subs.live("unknown"))
    }

    @Test fun `the groups subscribed are known, so a preconfigured group is subscribed to once`() {
        val subscriptions = GroupKeySubscriptions()
        subscriptions.sent("c1", "sip:operations@mcx.test")
        subscriptions.sent("c2", "sip:adhoc-security@mcx.test")
        assertEquals(setOf("sip:operations@mcx.test", "sip:adhoc-security@mcx.test"), subscriptions.groupsSubscribed())
        subscriptions.ended("c2")
        assertEquals(setOf("sip:operations@mcx.test"), subscriptions.groupsSubscribed())
    }

    @Test fun `a group held is not subscribed to again until its subscription ends (TBF-4)`() {
        val subs = GroupKeySubscriptions()
        assertTrue(subs.sent("c1", "sip:operations@mcx.test"))
        assertTrue(!subs.sent("c2", "sip:operations@mcx.test")) // pending: the second ask makes no second SUBSCRIBE
        assertNull(subs.group("c2"))
        subs.accepted(dialog("c1"), 3600)
        assertTrue(!subs.sent("c3", "sip:operations@mcx.test")) // active
        assertTrue(subs.sent("c4", "sip:adhoc-security@mcx.test")) // another group
        subs.takeDialogs() // log-off: ended by this client, the group stays known for the final NOTIFY
        assertEquals("sip:operations@mcx.test", subs.group("c1"))
        assertTrue(subs.sent("c5", "sip:operations@mcx.test")) // the next log-on subscribes again
        subs.ended("c5")
        assertTrue(subs.sent("c6", "sip:operations@mcx.test")) // ended by a NOTIFY or refused: subscribed again
    }

    @Test fun `a refused or terminated subscription leaves nothing to end`() {
        val subs = GroupKeySubscriptions()
        subs.sent("c1", "sip:g1@mcx.test"); subs.ended("c1")
        subs.accepted(dialog("c1"), 3600) // a late 2xx for a subscription already ended is not kept
        subs.sent("c2", "sip:g2@mcx.test"); subs.accepted(dialog("c2"), 3600); subs.ended("c2")
        assertTrue(subs.takeDialogs().isEmpty())
    }

    @Test fun `a refresh is due at nine tenths of the Expires granted, and taken once`() {
        var now = 1_000_000L
        val subs = GroupKeySubscriptions { now }
        subs.sent("c1", "sip:g1@mcx.test"); subs.accepted(dialog("c1"), 600)
        subs.sent("c2", "sip:g2@mcx.test"); subs.accepted(dialog("c2"), 3600)
        assertEquals(1_000_000L + 540_000L, subs.nextRefresh())
        now += 539_999L
        assertTrue(subs.due().isEmpty())
        now += 1L
        assertEquals(listOf("c1" to "sip:g1@mcx.test"), subs.due().map { it.first.callId to it.second })
        assertTrue(subs.due().isEmpty())
        assertEquals(1_000_000L + 3_240_000L, subs.nextRefresh())
        subs.accepted(dialog("c1"), 600) // the refresh's 2xx schedules the next one
        assertEquals(now + 540_000L, subs.nextRefresh())
        subs.ended("c1"); subs.takeDialogs()
        assertNull(subs.nextRefresh())
    }

    @Test fun `the granted duration is the Expires of the 2xx, else the RFC 5875 default asked for`() {
        val ok = org.openmcx.client.sip.SipResponse(200, "OK")
        assertEquals(3600L, GroupKeySubscriptions.granted(ok))
        ok.headers.add("Expires", "1800")
        assertEquals(1800L, GroupKeySubscriptions.granted(ok))
    }

    @Test fun `the re-SUBSCRIBE is in the dialog with the GKTP resource list and Expires 3600`() {
        val ua = UserAgent(CoroutineScope(Dispatchers.Unconfined),
            UaIdentity("sip:alice@mcx.test", "alice", "s", "mcx.test", "urn:uuid:1"))
        val request = GroupKeySubscriptions.refresh(ua, dialog("c1"), "sip:g1@mcx.test")
        assertEquals("SUBSCRIBE", request.method)
        assertEquals("c1", request.callId)
        assertEquals("sip:mcvideo@10.0.0.1", request.uri)
        assertEquals(2L, request.cseq.number)
        assertEquals("r", request.to.tag)
        assertEquals("xcap-diff", request.headers["Event"])
        assertEquals("3600", request.headers["Expires"])
        assertEquals("application/resource-lists+xml", request.headers["Content-Type"])
        assertEquals(org.openmcx.client.security.KmsDocuments.gktpResourceList("sip:g1@mcx.test"), String(request.body))
    }

    @Test fun `the SUBSCRIBE that ends a subscription is in its dialog with Expires 0`() {
        val ua = UserAgent(CoroutineScope(Dispatchers.Unconfined),
            UaIdentity("sip:alice@mcx.test", "alice", "s", "mcx.test", "urn:uuid:1"))
        val d = dialog("c1")
        val request = GroupKeySubscriptions.unsubscribe(ua, d)
        assertEquals("SUBSCRIBE", request.method)
        assertEquals("c1", request.callId)
        assertEquals("sip:mcvideo@10.0.0.1", request.uri)
        assertEquals(2L, request.cseq.number)
        assertEquals("xcap-diff", request.headers["Event"])
        assertEquals("application/xcap-diff+xml", request.headers["Accept"])
        assertEquals("0", request.headers["Expires"])
        assertEquals("<sip:pcscf@10.0.0.2;lr>", request.headers["Route"])
        assertEquals("r", request.to.tag)
    }
}
