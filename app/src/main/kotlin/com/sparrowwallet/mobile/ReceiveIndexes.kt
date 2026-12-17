package com.sparrowwallet.mobile

import android.content.SharedPreferences

/**
 * The next fresh receive index each account had at its last sync, kept across restarts. Synced wallets live in memory
 * only, so before this a Receive opened ahead of the first sync showed address #0, used or not, without saying so.
 */
internal class ReceiveIndexes(private val prefs: SharedPreferences) {
    /** Null for an account this phone has not synced since it began keeping these. */
    fun remembered(account: String): Int? = key(account).let { if(prefs.contains(it)) prefs.getInt(it, 0) else null }

    fun remember(account: String, index: Int) {
        if(remembered(account) != index) prefs.edit().putInt(key(account), index).apply()
    }

    private fun key(account: String) = "receiveNext.$account"
}

/** Where Receive starts: this session's sync when there is one, else the last sync's answer, else the first address. */
internal fun receiveStart(synced: Int?, remembered: Int?): Int = synced ?: remembered ?: 0

/** What Receive says about an address no sync of this session has confirmed as fresh; null when one has. */
internal fun receiveNote(synced: Int?, remembered: Int?): String? = when {
    synced != null -> null
    remembered != null -> "Not synced yet. This was the next unused address at the last sync. Go back and wait for Synced to be sure it is still unused."
    else -> "Not synced yet, so this address may already have been used. Go back and wait for Synced to get an unused one."
}
