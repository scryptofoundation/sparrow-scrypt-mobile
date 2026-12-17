package com.sparrowwallet.mobile

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Receive opened before the first sync shows the last known fresh address, not address #0, and says it is unconfirmed. */
class ReceiveIndexesTest {
    @Test fun theNextIndexOutlivesARestart() {
        val prefs = FakePrefs()
        ReceiveIndexes(prefs).remember("a1", 2)
        assertEquals(2, ReceiveIndexes(prefs).remembered("a1"))
        assertNull(ReceiveIndexes(prefs).remembered("b2"))
    }

    @Test fun anUnusedWalletsFirstIndexIsRememberedAsSynced() {
        val prefs = FakePrefs()
        ReceiveIndexes(prefs).remember("a1", 0)
        assertEquals(0, ReceiveIndexes(prefs).remembered("a1"))
    }

    @Test fun aSyncOfThisSessionWins() {
        assertEquals(5, receiveStart(synced = 5, remembered = 2))
        assertNull(receiveNote(synced = 5, remembered = 2))
    }

    @Test fun beforeTheSyncTheLastKnownIndexIsShownAndSaidToBeUnconfirmed() {
        assertEquals(2, receiveStart(synced = null, remembered = 2))
        assertNotNull(receiveNote(synced = null, remembered = 2))
    }

    @Test fun aWalletNeverSyncedStartsAtTheFirstAddressAndSaysItMayBeUsed() {
        assertEquals(0, receiveStart(synced = null, remembered = null))
        assertTrue("may already have been used" in receiveNote(synced = null, remembered = null).orEmpty())
    }

    /** No screen may go back to address #0 on its own when there is no sync to ask. */
    @Test fun noScreenFallsBackToTheFirstAddressSilently() {
        val fallback = Regex("""firstUnusedReceiveIndex\s*\?:\s*0""")
        val found = File("src/main/kotlin/com/sparrowwallet/mobile").listFiles { f -> f.extension == "kt" }!!
            .filter { fallback.containsMatchIn(it.readText()) }.map { it.name }
        assertEquals(emptyList(), found)
    }
}
