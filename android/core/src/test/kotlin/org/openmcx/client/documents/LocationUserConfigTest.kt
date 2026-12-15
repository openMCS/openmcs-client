//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.documents

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** TS 24.484 §7.4: the location user configuration data document, its path (§7.4.1.2) and content (§7.4.2.1, §7.4.2.7). */
class LocationUserConfigTest {
    @Test
    fun documentPathBelowTheCmsXcapRoot() {
        assertEquals("org.3gpp.mcs.location-user-config/users/sip:client-c.mcptt@mcx.test/location-user-config-1.xml",
            LocationUserConfig.documentPath("https://cms:8443/xcap-root/org.3gpp.mcs.location-user-config/users/" +
                "sip:client-c.mcptt@mcx.test/location-user-config-1.xml"))
        assertEquals("org.3gpp.mcs.location-user-config/users/sip:a@b/location-user-config-12.xml",
            LocationUserConfig.documentPath("org.3gpp.mcs.location-user-config/users/sip:a@b/location-user-config-12.xml"))
        for (uri in listOf("https://cms/xcap-root/org.3gpp.mcs.location-user-config/users/sip:a@b/other.xml",
                "https://cms/xcap-root/org.3gpp.mcs.location-user-config/users/sip:a@b/x/location-user-config-1.xml",
                "https://cms/xcap-root/org.3gpp.mcs.location-user-config/global/location-user-config-1.xml",
                "https://cms/xorg.3gpp.mcs.location-user-config/users/sip:a@b/location-user-config-1.xml", ""))
            assertNull(uri, LocationUserConfig.documentPath(uri))
        assertNull(LocationUserConfig.documentPath(null))
    }

    @Test
    fun theUserProfilesReferToIt() {
        val uri = "https://cms:8443/xcap-root/org.3gpp.mcs.location-user-config/users/sip:c@x/location-user-config-1.xml"
        val profile = UserProfile.parse("<mcptt-user-profile xmlns=\"urn:3gpp:mcptt:user-profile:1.0\"><Common index=\"0\">" +
            "<anyExt><LocationUserProfileURI>$uri</LocationUserProfileURI></anyExt></Common></mcptt-user-profile>")
        assertEquals(uri, profile.locationUserProfileUri)
        val mcdata = org.openmcx.client.mcdata.McdataProfile.parse("<mcdata-user-profile xmlns=\"urn:3gpp:ns:mcdata:user-profile:1.0\">" +
            "<Common index=\"0\"><anyExt><LocationUserProfileURI> $uri </LocationUserProfileURI></anyExt></Common></mcdata-user-profile>")
        assertEquals(uri, mcdata.locationUserProfileUri)
        assertNull(UserProfile.parse("<mcptt-user-profile xmlns=\"urn:3gpp:mcptt:user-profile:1.0\"/>").locationUserProfileUri)
    }

    @Test
    fun content() {
        val config = LocationUserConfig.parse("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
            "<location-user-configuration-data xmlns=\"urn:3gpp:mcs:location-user-config:1.0\" domain=\"mcx.test\">" +
            "<mc-service-id>sip:c.mcptt@mcx.test</mc-service-id><mc-service-id>sip:c.mcdata@mcx.test</mc-service-id>" +
            "<default-location-config-URI>https://lms/lmc</default-location-config-URI>" +
            "<anyExt><location-reporting-disabled xmlns=\"urn:openmcx:ns:userProfile:1.0\"/></anyExt>" +
            "<cp:ruleset xmlns:cp=\"urn:ietf:params:xml:ns:common-policy\">" +
            "<cp:rule id=\"location\"><cp:actions><allow-request-location-of-users>true</allow-request-location-of-users>" +
            "<allow-request-location-of-groups>false</allow-request-location-of-groups>" +
            "<allow-change-location-configuration-of-users> 1 </allow-change-location-configuration-of-users></cp:actions></cp:rule>" +
            "<cp:rule id=\"share\"><cp:conditions><cp:identity><cp:one id=\"sip:a@mcx.test\"/><cp:one id=\"sip:b@mcx.test\"/>" +
            "</cp:identity></cp:conditions><cp:actions><allow-to-share-location-information>true" +
            "</allow-to-share-location-information></cp:actions></cp:rule>" +
            "<cp:rule id=\"later\"><cp:conditions><cp:validity><cp:from>2026-01-01T00:00:00Z</cp:from></cp:validity>" +
            "</cp:conditions><cp:actions><allow-subscription-on-location-information>true" +
            "</allow-subscription-on-location-information></cp:actions></cp:rule>" +
            "</cp:ruleset></location-user-configuration-data>")
        assertEquals("mcx.test", config.domain)
        assertEquals(listOf("sip:c.mcptt@mcx.test", "sip:c.mcdata@mcx.test"), config.serviceIds)
        assertEquals("https://lms/lmc", config.defaultConfigUri)
        assertTrue(config.reportingDisabled)
        assertEquals(setOf("allow-request-location-of-users", "allow-change-location-configuration-of-users"), config.granted)
        assertEquals(mapOf("allow-to-share-location-information" to listOf("sip:a@mcx.test", "sip:b@mcx.test")), config.grantedTo)

        val bare = LocationUserConfig.parse("<l:location-user-configuration-data xmlns:l=\"urn:3gpp:mcs:location-user-config:1.0\" " +
            "domain='d'><l:mc-service-id>sip:x@d</l:mc-service-id></l:location-user-configuration-data>")
        assertEquals(listOf("sip:x@d"), bare.serviceIds)
        assertTrue(bare.granted.isEmpty())
        assertFalse(bare.reportingDisabled)
        assertNull(bare.defaultConfigUri)
    }

    @Test
    fun refused() {
        for (text in listOf("<mcptt-user-profile domain=\"d\"><mc-service-id>x</mc-service-id></mcptt-user-profile>",
                "<location-user-configuration-data><mc-service-id>x</mc-service-id></location-user-configuration-data>",
                "<location-user-configuration-data domain=\"d\"/>"))
            assertThrows(DocumentError::class.java) { LocationUserConfig.parse(text) }
    }
}
