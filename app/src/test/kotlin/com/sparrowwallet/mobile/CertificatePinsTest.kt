package com.sparrowwallet.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A self-signed server's remembered certificate outlives the process, and is gone once forgotten. */
class CertificatePinsTest {
    @Test fun aRememberedCertificateIsReadBackFromTheSamePreferences() {
        val prefs = FakePrefs()
        CertificatePins(prefs).put("doge.example:50002", "ab12")
        assertEquals("ab12", CertificatePins(prefs).get("doge.example:50002"))
        assertNull(CertificatePins(prefs).get("doge.example:50001"))
    }

    @Test fun aForgottenCertificateIsGone() {
        val prefs = FakePrefs()
        val pins = CertificatePins(prefs)
        pins.put("doge.example:50002", "ab12")
        pins.remove("doge.example:50002")
        assertNull(CertificatePins(prefs).get("doge.example:50002"))
    }
}
