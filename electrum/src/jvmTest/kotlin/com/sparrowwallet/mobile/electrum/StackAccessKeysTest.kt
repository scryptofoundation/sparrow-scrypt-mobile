package com.sparrowwallet.mobile.electrum

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The network code's view of the app's access keys: by host, case-insensitive, nothing when the app gave no lookup. */
class StackAccessKeysTest {
    @AfterTest fun reset() = StackAccessKeys.use(null)

    @Test fun noLookupMeansNoKey() {
        assertNull(StackAccessKeys.forHost("ltc-ord.stack-example.net"))
    }

    @Test fun keyIsFoundByHostWhateverItsCase() {
        StackAccessKeys.use { host -> if(host == "ltc-ord.stack-example.net") "ssk_x" else null }
        assertEquals("ssk_x", StackAccessKeys.forHost("LTC-ORD.stack-example.net"))
        assertNull(StackAccessKeys.forHost("ordinalslite.com"))
    }

    @Test fun aKeyGoesOnlyOverAVerifiedConnectionOrToAnOnionThroughTheProxy() {
        assertTrue(StackAccessKeys.safeToSend("ltc-electrum.stack-example.net", verifiedTls = true, viaProxy = false))
        assertTrue(StackAccessKeys.safeToSend("ltc-electrum.stack-example.net", verifiedTls = true, viaProxy = true))
        assertFalse(StackAccessKeys.safeToSend("ltc-electrum.stack-example.net", verifiedTls = false, viaProxy = false))
        assertFalse(StackAccessKeys.safeToSend("ltc-electrum.stack-example.net", verifiedTls = false, viaProxy = true), "a proxy alone is not Tor's onion check")
        assertFalse(StackAccessKeys.safeToSend("192.168.1.10", verifiedTls = false, viaProxy = false))
        assertTrue(StackAccessKeys.safeToSend("abcdefghijklmnopqrstuvwxyz234567abcdefghijklmnopqrstuvwx.onion", verifiedTls = false, viaProxy = true))
        assertTrue(StackAccessKeys.safeToSend("Stack.ONION", verifiedTls = false, viaProxy = true), "any case")
        assertTrue(StackAccessKeys.safeToSend("stack.onion.", verifiedTls = false, viaProxy = true), "a trailing dot is the same host")
        assertFalse(StackAccessKeys.safeToSend("onion.example.com", verifiedTls = false, viaProxy = true))
        assertFalse(StackAccessKeys.safeToSend("example-onion", verifiedTls = false, viaProxy = true))
        assertFalse(StackAccessKeys.safeToSend(".onion", verifiedTls = false, viaProxy = true), "no name before the suffix")
    }

    /** Without the proxy an onion name goes to local DNS, which anyone on the network can answer. */
    @Test fun anOnionWithoutTheProxyIsRefused() {
        assertFalse(StackAccessKeys.safeToSend("abcdefghijklmnopqrstuvwxyz234567abcdefghijklmnopqrstuvwx.onion", verifiedTls = false, viaProxy = false))
        assertFalse(StackAccessKeys.safeToSend("stack.onion", verifiedTls = false, viaProxy = false))
    }

    @Test fun aLookupThatFailsGivesNoKey() {
        StackAccessKeys.use { error("Keystore unavailable") }
        assertNull(StackAccessKeys.forHost("ltc-ord.stack-example.net"))
    }
}
