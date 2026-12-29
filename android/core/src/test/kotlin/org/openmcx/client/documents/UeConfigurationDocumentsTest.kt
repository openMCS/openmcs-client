//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.documents

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** An MCPTT user profile whose <OnNetwork> <anyExt> holds [entries]. */
internal fun partnerProfile(entries: String) = "<mcptt-user-profile xmlns=\"urn:3gpp:mcptt:user-profile:1.0\" XUI-URI=\"sip:alice.mcptt@mcx.test\" " +
    "user-profile-index=\"1\"><Common index=\"1\"><MCPTTUserID index=\"1\"><uri-entry>sip:alice.mcptt@mcx.test</uri-entry></MCPTTUserID></Common>" +
    "<OnNetwork index=\"1\"><anyExt>$entries</anyExt></OnNetwork></mcptt-user-profile>"

/** A <MigratablePartnerMCPTTSystemInfo> of the system b.test (TS 24.484 §8.3.2.1 item 10 g) xii), §7.2.2.7). */
internal fun partnerEntry(idm: String = "<MCIdM-Service-Details><Server-URI>https://idms.b.test</Server-URI><anyExt><Idm-Client-Id>mcx-ue" +
        "</Idm-Client-Id></anyExt></MCIdM-Service-Details>") =
    "<MigratablePartnerMCPTTSystemInfo><PartnerMCPTTSystemId>sip:b.test</PartnerMCPTTSystemId>" +
    "<mcptt-UE-initial-configuration xmlns=\"urn:3gpp:mcptt:mcpttUEinitConfig:1.0\" domain=\"b.test\">" +
    "<Default-user-profile User-ID=\"sip:alice@mcx.test\" user-profile-index=\"1\"/><on-network><Timers><T100>1</T100><T101>3</T101>" +
    "<T103>4</T103><T104>4</T104><T132>2</T132></Timers><App-Server-Info><idms-auth-endpoint>https://idms.b.test/a</idms-auth-endpoint>" +
    "<idms-token-endpoint>https://idms.b.test/t</idms-token-endpoint><http-proxy/><gms>https://gms.b.test</gms><cms>https://cms.b.test</cms>" +
    "<kms>https://kms.b.test</kms></App-Server-Info><GMS-URI>sip:gms@b.test</GMS-URI><group-creation-XUI>x</group-creation-XUI>" +
    "<GMS-XCAP-root-URI>https://gms.b.test</GMS-XCAP-root-URI><CMS-XCAP-root-URI>https://cms.b.test</CMS-XCAP-root-URI><anyExt>" +
    "<MCPTT-Service-Details><Server-URI>sip:mcptt@b.test</Server-URI><IPv6-Required>false</IPv6-Required></MCPTT-Service-Details>$idm" +
    "</anyExt></on-network></mcptt-UE-initial-configuration></MigratablePartnerMCPTTSystemInfo>"

/** The same entry in an MCVideo user profile (TS 24.484 §9.3.2.1): <MigratablePartnerMCVideoSystemInfo>. */
internal fun videoPartnerProfile(groups: List<String> = emptyList()) =
    "<mcvideo-user-profile xmlns=\"urn:3gpp:ns:mcvideo:user-profile:1.0\" XUI-URI=\"sip:alice.mcvideo@mcx.test\" user-profile-index=\"1\">" +
        "<OnNetwork index=\"1\">" + groups.joinToString("") { "<MCVideoGroupInfo><MCVideo-Group-ID><uri-entry>$it</uri-entry></MCVideo-Group-ID></MCVideoGroupInfo>" } +
        "<anyExt>" + partnerEntry().replace("MigratablePartnerMCPTTSystemInfo", "MigratablePartnerMCVideoSystemInfo")
            .replace("PartnerMCPTTSystemId", "PartnerMCVideoSystemId")
            .replace("</MCPTT-Service-Details>", "</MCPTT-Service-Details><MCVideo-Service-Details><Server-URI>sip:mcvideo@b.test</Server-URI>" +
                "<IPv6-Required>false</IPv6-Required></MCVideo-Service-Details>") + "</anyExt></OnNetwork></mcvideo-user-profile>"

/** And in an MCData user profile (TS 24.484 §10.3.2.1): <MigratablePartnerMCDataSystemInfo>. */
internal fun dataPartnerProfile(groups: List<String> = emptyList()) =
    videoPartnerProfile(groups).replace("mcvideo", "mcdata").replace("MCVideo", "MCData")

/** The UE configuration documents (TS 24.484 §7.2, §8.2, §9.2, §10.2) and the call values of §8.4 and §9.4. */
class UeConfigurationDocumentsTest {
    private fun ue(limit: String) = "<mcptt-UE-configuration xmlns=\"urn:3gpp:mcptt:mcpttUEConfig:1.0\" domain=\"mcx.test\"><common>" +
        "<private-call><Max-Simul-Call-N10>1</Max-Simul-Call-N10></private-call><MCPTT-Group-Call><Max-Simul-Call-N4>2</Max-Simul-Call-N4>" +
        "<Max-Simul-Trans-N5>$limit</Max-Simul-Trans-N5><Prioritized-MCPTT-Group><MCPTT-Group-Priority><MCPTT-Group-ID>sip:a@mcx.test" +
        "</MCPTT-Group-ID><group-priority-hierarchy>7</group-priority-hierarchy></MCPTT-Group-Priority></Prioritized-MCPTT-Group>" +
        "</MCPTT-Group-Call></common><on-network><IPv6Preferred>true</IPv6Preferred></on-network></mcptt-UE-configuration>"

    @Test fun theMcpttUeConfiguration() {
        assertEquals(UeConfiguration(1, 2, 3, mapOf("sip:a@mcx.test" to 7L), true), UeConfiguration.parse(ue("3")))
        for (bad in listOf("0", "-1", "x")) assertThrows(DocumentError::class.java) { UeConfiguration.parse(ue(bad)) }
        assertThrows(DocumentError::class.java) { UeConfiguration.parse(ue("3").replace("mcpttUEConfig", "other")) }
    }

    @Test fun theMcvideoUeConfiguration() {
        val read = ServiceUeConfiguration.parse("<mcvideo-UE-configuration xmlns=\"urn:3gpp:mcvideo:mcvideoUEConfig:1.0\"><common><MCVideo-Group-Call>" +
            "<Max-Simul-Call-Nc4>2</Max-Simul-Call-Nc4><Prioritized-MCVIDEO-Group><MCVIDEO-Group-Priority><MCVIDEO-Group-ID>sip:v@mcx.test" +
            "</MCVIDEO-Group-ID><group-priority-hierarchy>5</group-priority-hierarchy></MCVIDEO-Group-Priority></Prioritized-MCVIDEO-Group>" +
            "</MCVideo-Group-Call></common></mcvideo-UE-configuration>")
        assertEquals(ServiceUeConfiguration("mcvideo", mapOf("Max-Simul-Call-Nc4" to 2L),
            mapOf("Prioritized-MCVIDEO-Group" to mapOf("sip:v@mcx.test" to 5L)), false), read)
    }

    @Test fun theInitialConfiguration() {
        fun document(t101: String) = "<mcptt-UE-initial-configuration xmlns=\"urn:3gpp:mcptt:mcpttUEinitConfig:1.0\" domain=\"mcx.test\">" +
            "<Default-user-profile User-ID=\"sip:alice@mcx.test\" user-profile-index=\"2\"/><on-network><HPLMN PLMN=\"001-01\"/><VPLMN PLMN=\"26202\"/><VPLMN PLMN=\"262-03\"/><Timers><T100>1</T100><T101>$t101</T101>" +
            "<T103>4</T103><T104>0</T104><T132>2</T132></Timers><App-Server-Info><idms-auth-endpoint>https://i/a</idms-auth-endpoint>" +
            "<idms-token-endpoint>https://i/t</idms-token-endpoint><http-proxy/><gms>g</gms><cms>c</cms><kms/></App-Server-Info>" +
            "<GMS-URI>sip:gms@mcx.test</GMS-URI><group-creation-XUI>x</group-creation-XUI><GMS-XCAP-root-URI>https://gms</GMS-XCAP-root-URI>" +
            "<CMS-XCAP-root-URI>https://cms</CMS-XCAP-root-URI><anyExt><MCVideo-Service-Details><Server-URI>sip:v@mcx.test</Server-URI>" +
            "<IPv6-Required>false</IPv6-Required></MCVideo-Service-Details></anyExt></on-network></mcptt-UE-initial-configuration>"
        val read = InitialConfiguration.parse(document("3"))
        assertEquals("mcx.test" to 2, read.domain to read.defaultProfile)
        assertEquals(listOf("001-01", "26202", "262-03"), read.networks)
        assertEquals(3000L, read.timerMs("T101"))
        assertNull(read.timerMs("T104")) // 0: no interval to retransmit at
        assertEquals("https://gms", read.addresses["GMS-XCAP-root-URI"])
        assertEquals(mapOf("mcvideo" to "sip:v@mcx.test") to mapOf("mcvideo" to false), read.servers to read.ipv6Required)
        assertThrows(DocumentError::class.java) { InitialConfiguration.parse(document("256")) }
    }

    /** §8.3.2.1 item 10 g) xii): the partner systems of the user profile, each with its UE initial configuration. */
    @Test fun thePartnerSystemsOfTheUserProfile() {
        val partner = UserProfile.parse(partnerProfile(partnerEntry())).migratablePartners.single()
        assertEquals("b.test", partner.domain)
        assertEquals("https://idms.b.test" to "mcx-ue", partner.issuer to partner.clientId)
        assertEquals("sip:mcptt@b.test", partner.configuration.servers["mcptt"])
        assertEquals("https://cms.b.test", partner.configuration.addresses["CMS-XCAP-root-URI"])
        assertEquals(true, partner.complete)
        assertEquals(emptyList<MigratablePartner>(), UserProfile.parse(partnerProfile("")).migratablePartners)
        assertEquals(false, UserProfile.parse(partnerProfile(partnerEntry(idm = ""))).migratablePartners.single().complete)
        // An entry that cannot be read: no partner system, the rest of the profile stays.
        val bad = UserProfile.parse(partnerProfile("<MigratablePartnerMCPTTSystemInfo><PartnerMCPTTSystemId>sip:b.test</PartnerMCPTTSystemId>" +
            "</MigratablePartnerMCPTTSystemInfo>"))
        assertEquals(emptyList<MigratablePartner>(), bad.migratablePartners)
        org.junit.Assert.assertNotNull(bad.migratablePartnersError)
        assertEquals("sip:alice.mcptt@mcx.test", bad.mcpttId)
    }

    @Test fun theCallValuesOfTheServiceConfigurations() {
        fun parse(on: String) = ServiceCallSettings.parse("<service-configuration-info xmlns=\"urn:3gpp:ns:mcvideoServiceConfig:1.0\">" +
            "<service-configuration-params>$on</service-configuration-params></service-configuration-info>")
        assertEquals(ServiceCallSettings(), parse(""))
        assertEquals(90_000L, parse("<on-network><private-call><max-duration-without-floor-control>PT1M30S</max-duration-without-floor-control>" +
            "</private-call></on-network>").privateMaxWithoutFloorMs)
        assertEquals(mapOf("t100" to 2000L, "t104" to 5000L), parse("<on-network><anyExt><tc-timers-counters-R14><T100-transmission-request>2" +
            "</T100-transmission-request><T104-receive-media-release>5</T104-receive-media-release></tc-timers-counters-R14></anyExt></on-network>")
            .transmissionTimers)
    }

    @Test fun durations() {
        for ((text, ms) in listOf("PT0S" to 0L, "P1DT2H" to 93_600_000L, "PT1.5S" to 1500L, "PT0.05S" to 50L, "P2D" to 172_800_000L))
            assertEquals(text, ms, ServiceCallSettings.durationMs(text))
        for (bad in listOf("", "P", "PT", "P1DT", "P1Y", "P1M", "-PT1S", "PT1S2M", "PT1.5M", "1"))
            assertThrows(bad, DocumentError::class.java) { ServiceCallSettings.durationMs(bad) }
    }
}
