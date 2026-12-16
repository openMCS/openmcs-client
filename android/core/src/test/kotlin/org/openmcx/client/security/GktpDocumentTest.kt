//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.security

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TS 24.481 clauses 7.7.2 and 7.7.8: the <GKTPs> of a GKTP document as a GKTP NOTIFY carries it: <GMK-GKTPs> and
 * <MKFC-GKTPs>, each with <GKTP>s and <on-network-regrouped-GKTPs>; the regrouped GMK of a temporary group (TS 33.180
 * clause 7.3.3.2) and an MKFC (annex H.2) opened with the keytool vectors' key material, as the Linux client does.
 */
class GktpDocumentTest {
    private val v = Json.parseToJsonElement(javaClass.getResource("/keytool-vectors.json")!!.readText()).jsonObject
    private fun JsonObject.getString(k: String) = this[k]!!.jsonPrimitive.content
    private val now = v["ntp"]!!.jsonPrimitive.long
    private val profile = v["profile"]!!.jsonObject.let {
        WireProfile(it["message_type"]!!.jsonPrimitive.int, it["algorithm"]!!.jsonPrimitive.int,
            it["key_parameters_iei"]!!.jsonPrimitive.int, it["encrypted_payload_iei"]!!.jsonPrimitive.int)
    }
    private val kms = KmsDocuments.parseInit(v.getString("init_xml"), v.getString("init_user"), v.getString("kms_uri"), v.getString("init_request"), now)
    private fun keys(name: String, user: String) =
        KmsDocuments.parseKeyProv(v.getString("${name}_keyprov_xml"), kms, user, v.getString("${name}_keyprov_request"), now)
    private val group = "sip:operations@mcx.test"
    private val temporary = "sip:temporary@mcx.test"
    private val root = "https://gms:8443/xcap-root/"

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    /** The xcap-diff NOTIFY body of [group]'s <GKTPs> with [content]. */
    private fun diff(content: String) =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><xcap-diff xmlns=\"urn:ietf:params:xml:ns:xcap-diff\" xcap-root=\"$root\">" +
            "<element sel=\"" + KmsDocuments.gktpSelector(group).replace("&", "&amp;") + "\" exists=\"true\">" +
            "<mgktp:GKTPs xmlns:mgktp=\"urn:3gpp:ns:mcpttGKTP:1.0\">$content</mgktp:GKTPs></element></xcap-diff>"

    private fun gktp(id: String, mikey: ByteArray, activation: Long) =
        "<mgktp:GKTP id=\"$id\" activationtime=\"${KmsDocuments.date(activation)}\">${hex(mikey)}</mgktp:GKTP>"

    /** TS 24.481 clause 7.7.2 p5 b), p6 a), b), p8 a), b): the structure read; the newest own GMK; clause 7.7.8 rules. */
    @Test fun regroupedAndMkfcGktpsRead() {
        val own = byteArrayOf(1, 2); val next = byteArrayOf(3, 4); val regrouped = byteArrayOf(5); val mkfc = byteArrayOf(6); val regroupedMkfc = byteArrayOf(7)
        val body = diff("<mgktp:GMK-GKTPs>" + gktp("1", own, now) + gktp("2", next, now + 60) +
            "<mgktp:on-network-regrouped-GKTPs temporary-MCPTT-group-ID=\"$temporary\">" + gktp("1", regrouped, now) + "</mgktp:on-network-regrouped-GKTPs>" +
            "</mgktp:GMK-GKTPs><mgktp:MKFC-GKTPs>" + gktp("m", mkfc, now) +
            "<mgktp:on-network-regrouped-GKTPs temporary-MCPTT-group-ID=\"$temporary\">" + gktp("t", regroupedMkfc, now) + "</mgktp:on-network-regrouped-GKTPs>" +
            "</mgktp:MKFC-GKTPs>")
        val read = KmsDocuments.parseGktpXcapDiffAll(body, group, root)
        assertEquals(2, read.gmk!!.gktps.size)
        assertArrayEquals(next, read.ownGmk())
        assertArrayEquals(next, KmsDocuments.parseGktpXcapDiff(body, group, root))
        assertArrayEquals(regrouped, read.gmk.regrouped[temporary]!!.single().mikey)
        assertArrayEquals(mkfc, read.mkfc!!.gktps.single().mikey)
        assertArrayEquals(regroupedMkfc, read.mkfc.regrouped[temporary]!!.single().mikey)
        assertEquals(now + 60, read.gmk.gktps[1].activation)
        // Only MKFCs: no own GMK.
        val onlyMkfc = KmsDocuments.parseGktpXcapDiffAll(diff("<mgktp:MKFC-GKTPs>" + gktp("m", mkfc, now) + "</mgktp:MKFC-GKTPs>"), group, root)
        assertNull(onlyMkfc.gmk)
        assertTrue(runCatching { onlyMkfc.ownGmk() }.isFailure)
        // Clause 7.7.8: "id" and activation time differ within one parent; the temporary group is named, once a parent.
        for (bad in listOf(
            "<mgktp:GMK-GKTPs>" + gktp("1", own, now) + gktp("1", next, now + 60) + "</mgktp:GMK-GKTPs>",
            "<mgktp:GMK-GKTPs>" + gktp("1", own, now) + gktp("2", next, now) + "</mgktp:GMK-GKTPs>",
            "<mgktp:GMK-GKTPs>" + gktp("1", own, now) + "<mgktp:on-network-regrouped-GKTPs>" + gktp("1", regrouped, now) + "</mgktp:on-network-regrouped-GKTPs></mgktp:GMK-GKTPs>",
            "<mgktp:GMK-GKTPs>" + gktp("1", own, now) + "<mgktp:on-network-regrouped-GKTPs temporary-MCPTT-group-ID=\"$temporary\"/>" +
                "<mgktp:on-network-regrouped-GKTPs temporary-MCPTT-group-ID=\"$temporary\"/></mgktp:GMK-GKTPs>",
        )) assertTrue(bad, runCatching { KmsDocuments.parseGktpXcapDiffAll(diff(bad), group, root) }.isFailure)
    }

    /**
     * TS 33.180 clause 7.3.3.2: the regrouped GMK opens for the temporary group, not the constituent group; annexes H.1,
     * H.2: an MKFC opens from the GMS it names, as an MKFC (Key Type 4, MKFC-ID without user salt), for its group.
     */
    @Test fun regroupedGmkAndMkfcOpen() {
        val gms = keys("alice", "sip:alice.mcvideo@mcx.test")
        val bob = keys("bob", "sip:bob.mcvideo@mcx.test")
        val unix = now - Mikey.NTP_EPOCH
        val gmk = Mikey.newKey(0, now, KeyProperties(0, 1, unix - 10, unix + 3600, "", listOf(temporary)))
        val mkfc = Mikey.newKey(4, now, KeyProperties(4, 1, unix - 10, unix + 3600, "", listOf(group)))
        val body = diff("<mgktp:GMK-GKTPs><mgktp:on-network-regrouped-GKTPs temporary-MCPTT-group-ID=\"$temporary\">" +
            gktp("1", Mikey.create(kms, gms, bob.uri, gmk, profile), now) + "</mgktp:on-network-regrouped-GKTPs></mgktp:GMK-GKTPs>" +
            "<mgktp:MKFC-GKTPs>" + gktp("2", Mikey.create(kms, gms, bob.uri, mkfc, profile), now) + "</mgktp:MKFC-GKTPs>")
        val read = KmsDocuments.parseGktpXcapDiffAll(body, group, root)
        val regrouped = Mikey.open(kms, bob, gms.uri, read.gmk!!.regrouped[temporary]!!.single().mikey, now, profile)
        assertArrayEquals(gmk.key, regrouped.key)
        assertEquals(listOf(temporary), regrouped.properties!!.groups)
        val opened = Mikey.open(kms, bob, gms.uri, read.mkfc!!.gktps.single().mikey, now, profile)
        KeyUse.requireMkfc(opened, group, unix)
        assertEquals(mkfc.csbId, opened.csbId)
        assertEquals(4, opened.purpose)
        assertTrue(runCatching { KeyUse.requireMkfc(opened, temporary, unix) }.isFailure)
        assertTrue(runCatching { KeyUse.requireMkfc(opened, group, unix + 3600) }.isFailure)
        assertTrue(runCatching { KeyUse.requireMkfc(regrouped, temporary, unix) }.isFailure)
        // Annex H.1: from another MC system's GMS (another identity) it does not open.
        assertTrue(runCatching { Mikey.open(kms, bob, "sip:other-gms@mcx.test", read.mkfc.gktps.single().mikey, now, profile) }.isFailure)
    }
}
