package com.sparrowwallet.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The server screen's two access key fields, Electrum and indexer, each saved for its own host. Only a field the user
 * changed since it was loaded is written, so one field never puts back a stale key over the other's new one.
 */
class AccessKeySaveTest {
    private val old = "ssk_OLD"
    private val new = "ssk_NEW"

    @Test fun differentHostsBothChanged() {
        val plan = planAccessKeySave(
            KeyField("electrum.example", "ssk_E", "ssk_e0"),
            KeyField("ord.example", "ssk_I", "ssk_i0"))
        assertEquals(mapOf("electrum.example" to "ssk_E", "ord.example" to "ssk_I"), plan.writes)
    }

    @Test fun sameHostOnlyElectrumChanged() {
        val plan = planAccessKeySave(KeyField("stack.example", new, old), KeyField("stack.example", old, old))
        assertEquals(mapOf("stack.example" to new), plan.writes)
        assertEquals("the indexer field now shows the key saved for its host", new, plan.indexer!!.typed)
    }

    @Test fun sameHostOnlyIndexerChanged() {
        val plan = planAccessKeySave(KeyField("stack.example", old, old), KeyField("stack.example", new, old))
        assertEquals(mapOf("stack.example" to new), plan.writes)
        assertEquals(new, plan.electrum!!.typed)
    }

    @Test fun sameHostBothChangedElectrumWins() {
        val plan = planAccessKeySave(KeyField("stack.example", "ssk_E", old), KeyField("stack.example", "ssk_I", old))
        assertEquals(mapOf("stack.example" to "ssk_E"), plan.writes)
        assertEquals("ssk_E", plan.indexer!!.typed)
    }

    @Test fun sameHostInAnotherCase() {
        val plan = planAccessKeySave(KeyField("Stack.Example ", new, old), KeyField("stack.example", old, old))
        assertEquals(mapOf("stack.example" to new), plan.writes)
    }

    @Test fun clearedKeyIsWrittenAsBlank() {
        val plan = planAccessKeySave(KeyField("stack.example", "  ", old), null)
        assertEquals(mapOf("stack.example" to ""), plan.writes)
    }

    @Test fun nothingChangedWritesNothing() {
        assertTrue(planAccessKeySave(KeyField("a.example", old, old), KeyField("b.example", " $old ", old)).writes.isEmpty())
        assertTrue(planAccessKeySave(null, null).writes.isEmpty())
    }

    @Test fun aHiddenFieldIsNotWritten() {
        val plan = planAccessKeySave(null, KeyField("stack.example", new, old))
        assertEquals(mapOf("stack.example" to new), plan.writes)
    }

    private val unverified = "An access key is only sent over a verified secure connection."

    @Test fun aKeyWithASelfSignedOrPlainElectrumIsRefused() {
        assertEquals(unverified, unverifiedKeyRefusal(KeyField("stack.example", new, ""), electrumVerified = false, null, "", useProxy = false))
        assertEquals(unverified, unverifiedKeyRefusal(KeyField("stack.example", new, ""), electrumVerified = false, null, "", useProxy = true))
        assertNull(unverifiedKeyRefusal(KeyField("stack.example", new, ""), electrumVerified = true, null, "", useProxy = false))
        assertNull("no key, nothing to protect", unverifiedKeyRefusal(KeyField("stack.example", " ", old), electrumVerified = false, null, "", useProxy = false))
        assertNull("Tor", unverifiedKeyRefusal(KeyField("stackxyz.onion", new, ""), electrumVerified = false, null, "", useProxy = true))
    }

    @Test fun aKeyForAnHttpIndexerIsRefused() {
        assertEquals(unverified, unverifiedKeyRefusal(null, false, KeyField("ord.example", new, ""), "http://ord.example", useProxy = false))
        assertNull(unverifiedKeyRefusal(null, false, KeyField("ord.example", new, ""), "https://ord.example", useProxy = false))
        assertNull(unverifiedKeyRefusal(null, false, KeyField("ordxyz.onion", new, ""), "http://ordxyz.onion", useProxy = true))
        assertNull(unverifiedKeyRefusal(null, false, KeyField("ord.example", "", ""), "http://ord.example", useProxy = false))
    }

    /** Without the proxy an onion name goes to local DNS, which anyone on the network can answer. */
    @Test fun aKeyForAnOnionWithoutTheProxyIsRefused() {
        assertEquals(unverified, unverifiedKeyRefusal(KeyField("stackxyz.onion", new, ""), electrumVerified = false, null, "", useProxy = false))
        assertEquals(unverified, unverifiedKeyRefusal(null, false, KeyField("ordxyz.onion", new, ""), "http://ordxyz.onion", useProxy = false))
    }

    /** A key typed for a verified indexer is stored for the host, so a self-signed Electrum on the same host would send it. */
    @Test fun aKeyStoredForTheHostIsCheckedForTheOtherServiceToo() {
        val save = checkedAccessKeySave(KeyField("stack.example", "", ""), electrumVerified = false,
            KeyField("stack.example", new, ""), "https://stack.example/ord", useProxy = false)
        assertEquals(unverified, save.refusal)
        assertTrue("nothing written", save.writes.isEmpty())
    }

    @Test fun aKeyStoredForTheHostIsCheckedForAnHttpIndexerToo() {
        val save = checkedAccessKeySave(KeyField("stack.example", new, ""), electrumVerified = true,
            KeyField("stack.example", "", ""), "http://stack.example", useProxy = false)
        assertEquals(unverified, save.refusal)
        assertTrue("nothing written", save.writes.isEmpty())
    }

    @Test fun aSafeSaveIsThePlan() {
        val save = checkedAccessKeySave(KeyField("stack.example", new, old), electrumVerified = true,
            KeyField("stack.example", old, old), "https://stack.example", useProxy = false)
        assertNull(save.refusal)
        assertEquals(mapOf("stack.example" to new), save.writes)
        assertEquals(new, save.indexer!!.typed)
    }

    /** Test then Save both save the keys: the second save, from the fields as the first left them, writes nothing. */
    @Test fun savingTwiceWritesOnce() {
        val first = planAccessKeySave(KeyField("stack.example", new, old), KeyField("stack.example", old, old))
        assertEquals(mapOf("stack.example" to new), first.writes)
        val second = planAccessKeySave(first.electrum, first.indexer)
        assertTrue(second.writes.toString(), second.writes.isEmpty())
    }
}
