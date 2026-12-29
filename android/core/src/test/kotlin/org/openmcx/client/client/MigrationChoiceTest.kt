//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openmcx.client.client.MigrationChoice.Move
import org.openmcx.client.client.MigrationChoice.System

/** The choice of the MC system for the registered network (TS 24.484 §4.2.2.1.2), as the Linux test_migration_choice.cpp. */
class MigrationChoiceTest {
    private val later = 1_000_000L

    private fun choice() = MigrationChoice().apply {
        own = listOf("001-01")
        systems = listOf(System("b", listOf("001-02", "262-03")), System("c", listOf("26203")))
    }

    @Test
    fun plmnCodes() {
        assertEquals("00101", MigrationChoice.digits("001-01")); assertEquals("310410", MigrationChoice.digits("310410"))
        for (text in listOf("0010", "00-101", "x", "")) assertNull(MigrationChoice.digits(text))
    }

    @Test
    fun aNetworkCountsAfterThirtySeconds() {
        val it = choice()
        assertFalse(it.due(later))
        it.registered("001-02", 1_000)
        assertFalse(it.due(30_999)); assertTrue(it.due(31_000))
        it.registered("001-01", 20_000); it.registered("001-02", 25_000)
        assertFalse(it.due(54_999)); assertTrue(it.due(55_000))
    }

    @Test
    fun oneMoveForANetwork() {
        val it = choice()
        it.registered("00101", 0)
        assertEquals(Move.None, it.decide(null)); assertFalse(it.due(later))
        it.registered("00102", 0)
        assertEquals(Move.To("b"), it.decide(null))
        assertFalse(it.due(later)) // a failed migration is not repeated
        it.registered(null, 0); it.registered("00102", 0)
        assertFalse(it.due(later)) // a gap in the coverage
        it.registered("99999", 0)
        assertEquals(Move.None, it.decide("b"))
        it.registered("00102", 0)
        assertEquals(Move.None, it.decide("b"))
        it.registered("00101", 0)
        assertEquals(Move.Back, it.decide("b")); assertFalse(it.due(later))
        it.registered("26203", 0)
        assertEquals(Move.To("b"), it.decide(null)) // the first of two
    }

    @Test
    fun fromOnePartnerToAnotherByWayOfTheOwnSystem() {
        val it = choice().apply { systems = listOf(System("b", listOf("00102")), System("c", listOf("26203"))) }
        it.registered("26203", 0)
        assertEquals(Move.Back, it.decide("b")); assertTrue(it.due(later))
        assertEquals(Move.To("c"), it.decide(null))
    }

    @Test
    fun theUsersList() {
        val it = choice()
        assertEquals(listOf("b", "c"), it.selectable())
        it.registered("00102", 0)
        assertEquals(listOf("b"), it.selectable())
        it.automatic = false
        it.leaveToUser()
        assertFalse(it.due(later))
        it.automatic = true
        assertTrue(it.due(later))
        it.registered("99999", 0)
        assertEquals(emptyList<String>(), it.selectable())
    }

    @Test
    fun keptOverARestart() {
        val it = choice()
        it.registered("00102", 0); it.decide(null); it.automatic = false
        val again = MigrationChoice.decode(it.encode())
        assertFalse(again.automatic); assertEquals(it.own, again.own); assertEquals(it.systems, again.systems); assertNull(again.network)
        again.registered("00102", 0)
        assertFalse(again.due(later))
    }
}
