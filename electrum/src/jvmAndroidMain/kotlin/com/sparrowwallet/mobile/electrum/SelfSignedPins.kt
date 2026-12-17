package com.sparrowwallet.mobile.electrum

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * The certificate each unchecked ("self-signed") server first showed, as the SHA-256 of its encoding, by "host:port".
 * Such a server's certificate is not checked against a certificate authority, so anyone on the path could show their
 * own. Holding the server to the first one seen means that works only on the very first connection: a different
 * certificate later is refused, and is never taken in place of the remembered one without the user forgetting it.
 * A CA-checked connection is not kept here, and a remembered certificate never makes a connection count as CA-checked.
 */
object SelfSignedPins {
    interface Store {
        fun get(endpoint: String): String?
        fun put(endpoint: String, sha256: String)
        fun remove(endpoint: String)
    }

    /** Kept in memory until the app gives a store that lasts. */
    @Volatile var store: Store = object : Store {
        private val map = ConcurrentHashMap<String, String>()
        override fun get(endpoint: String): String? = map[endpoint]
        override fun put(endpoint: String, sha256: String) { map[endpoint] = sha256 }
        override fun remove(endpoint: String) { map.remove(endpoint) }
    }

    fun endpoint(host: String, port: Int): String = "${host.trim().lowercase()}:$port"

    fun isRemembered(host: String, port: Int): Boolean = store.get(endpoint(host, port)) != null

    /** The user's way to accept a server's new certificate: the next one it shows is remembered. */
    fun forget(host: String, port: Int) = store.remove(endpoint(host, port))

    /** Remembers [sha256] for a server seen for the first time, and throws when it is not the one remembered. */
    @Synchronized fun check(host: String, port: Int, sha256: String) {
        val endpoint = endpoint(host, port)
        val remembered = store.get(endpoint)
        if(remembered == null) store.put(endpoint, sha256)
        else if(!remembered.equals(sha256, ignoreCase = true)) throw CertificateChangedException()
    }
}

/** An unchecked server showed a certificate other than the one remembered for it. Thrown before anything is sent. */
class CertificateChangedException : IOException(CHANGED) {
    companion object {
        const val CHANGED = "This server's certificate is not the one this phone first saw for it, so nothing was sent. " +
            "If its owner replaced the certificate, forget the saved one on the Server screen and connect again."
    }
}
