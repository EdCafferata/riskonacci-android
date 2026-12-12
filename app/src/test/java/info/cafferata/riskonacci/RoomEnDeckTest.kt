package info.cafferata.riskonacci

import info.cafferata.riskonacci.model.Deck
import info.cafferata.riskonacci.model.RiskRound
import info.cafferata.riskonacci.networking.RoomId
import info.cafferata.riskonacci.networking.firebase.FirebaseVoteDocument
import info.cafferata.riskonacci.networking.firebase.FirebaseVoteDocument.RoundKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomEnDeckTest {
    @Test
    fun gegenereerdeKamercodesZijnGeldig() {
        repeat(500) {
            val code = RoomId.generate()
            assertTrue(code, RoomId.isValid(code))
        }
    }

    @Test
    fun kamercodeControle() {
        assertTrue(RoomId.isValid("abc23"))
        listOf("", "ABCD", "ABCDEF", "ABCD0", "ABCDO", "ABCD1", "ABCDI", "AB-23").forEach {
            assertFalse(it, RoomId.isValid(it))
        }
    }

    /** Deze waarden gaan over het netwerk en moeten gelijk blijven aan de iOS-app. */
    @Test
    fun netwerkwaardenBlijvenGelijkAanIos() {
        assertEquals(listOf("Fibonacci", "Standard", "T-Shirt", "Risk"), Deck.entries.map { it.rawValue })
        assertEquals(listOf("single", "likelihood", "impact"), RoundKey.entries.map { it.wireValue })
        assertEquals("abc_impact", FirebaseVoteDocument.documentId("abc", RoundKey.IMPACT))
    }

    @Test
    fun rondesEnDecksGaanHeenEnTerug() {
        (listOf<RiskRound?>(null) + RiskRound.entries).forEach { ronde ->
            assertEquals(ronde, RoundKey.from(RoundKey.from(ronde).wireValue).round)
        }
        Deck.entries.forEach { assertEquals(it, Deck.fromRawValue(it.rawValue)) }
        assertNull(Deck.fromRawValue("onbekend"))
    }

    /** Het label is de identiteit van een kaart; dubbele labels breken de selectie. */
    @Test
    fun kaartlabelsZijnUniek() {
        listOf(Deck.FIBONACCI, Deck.STANDARD, Deck.T_SHIRT).forEach { deck ->
            val labels = deck.cards.map { it.label }
            assertEquals(deck.name, labels.size, labels.toSet().size)
            assertEquals(listOf("?", "☕"), labels.takeLast(2))
        }
    }
}
