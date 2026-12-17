package com.sparrowwallet.mobile

import android.content.SharedPreferences
import com.sparrowwallet.mobile.electrum.SelfSignedPins

/**
 * Keeps the certificate each self-signed server first showed across restarts (see [SelfSignedPins]). Only a public
 * fingerprint is stored, so plain preferences do: changing one needs the same access as replacing the app's files.
 */
internal class CertificatePins(private val prefs: SharedPreferences) : SelfSignedPins.Store {
    override fun get(endpoint: String): String? = prefs.getString(endpoint, null)
    override fun put(endpoint: String, sha256: String) { prefs.edit().putString(endpoint, sha256).commit() }
    override fun remove(endpoint: String) { prefs.edit().remove(endpoint).commit() }
}
