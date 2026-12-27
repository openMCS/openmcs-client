//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.mcptt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The notification of an ad hoc group call's redirection (TS 24.379 §6.3.3.1.26, §17.2.7.1, §17.4.2.1.1 step 2). */
class AdhocRedirectionTest {
    private val group = "sip:adhoc-1@a.test"
    private val before = "sip:alice@a.test"
    private val now = "sip:heidi@b.test"

    @Test fun `a member who migrated is named by the primary and the partner ID`() {
        val info = McpttInfo(requestUri = "sip:bob@b.test", callingGroupId = group, primaryMcpttId = before, partnerMcpttId = now,
            service = mapOf("forwarding-reason" to "migrated"))
        assertEquals(GroupCallRules.AdhocRedirection(group, before, now), GroupCallRules.adhocRedirection(McpttInfo.parse(info.encode())))
    }

    @Test fun `an invited user who had migrated is named by the request URI and the forwarding target`() {
        val info = McpttInfo(requestUri = before, callingUserId = "sip:carol@a.test", callingGroupId = group,
            service = mapOf("forwarding-reason" to "migrated", "forwarding-target-id" to now))
        assertEquals(GroupCallRules.AdhocRedirection(group, before, now), GroupCallRules.adhocRedirection(McpttInfo.parse(info.encode())))
    }

    @Test fun `a forwarded private call is no redirection`() {
        assertNull(GroupCallRules.adhocRedirection(McpttInfo(requestUri = before,
            service = mapOf("request-type" to "forward-private-call-request", "forwarding-reason" to "migrated"))))
        assertNull(GroupCallRules.adhocRedirection(McpttInfo(requestUri = before)))
    }
}
