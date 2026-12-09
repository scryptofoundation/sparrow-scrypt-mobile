package com.sparrowwallet.mobile.electrum

import java.util.Locale

/**
 * The app's access keys for Scrypto stack servers, as the network code sees them: one key per host, entered by the user
 * under a "Your own" server. The app sets the lookup at start ([use]); a client asks only for the host it talks to, so a
 * key never reaches another server. No lookup, or one that fails, means no key.
 */
object StackAccessKeys {
    @Volatile private var lookup: ((String) -> String?)? = null

    fun use(lookup: ((String) -> String?)?) {
        this.lookup = lookup
    }

    /**
     * Whether a key may be sent to [host]: only over TLS whose certificate is CA-verified with a hostname check
     * ([verifiedTls]), or to a Tor .onion host through the proxy ([viaProxy]; Tor authenticates the onion address itself,
     * and without the proxy the name would go to local DNS, which anyone on the network can answer). Never over plain TCP
     * or HTTP, nor TLS that accepts any certificate, where anyone in between could take the key.
     */
    fun safeToSend(host: String, verifiedTls: Boolean, viaProxy: Boolean): Boolean {
        if(verifiedTls) return true
        if(!viaProxy) return false
        val name = host.trim().trimEnd('.').lowercase(Locale.ROOT)
        return name.endsWith(".onion") && name.length > ".onion".length
    }

    fun forHost(host: String?): String? {
        if(host.isNullOrBlank()) return null
        return runCatching { lookup?.invoke(host.lowercase(Locale.ROOT)) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }
}
