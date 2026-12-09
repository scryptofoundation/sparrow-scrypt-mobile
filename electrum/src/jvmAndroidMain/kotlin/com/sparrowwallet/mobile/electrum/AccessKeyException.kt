package com.sparrowwallet.mobile.electrum

import java.io.IOException

/**
 * A server of the Scrypto stack refused access: it needs an access key, or the one given was refused. Its message is
 * one of the app's own fixed sentences, never the server's words, so a screen may show it as it is.
 */
class AccessKeyException(sentence: String) : IOException(sentence) {
    companion object {
        const val NEEDS_KEY = "This server needs an access key."
        const val NOT_ACCEPTED = "The access key was not accepted."
        /** Said before connecting when the connection would not be CA-verified with a hostname check (and is not Tor). */
        const val UNVERIFIED = "An access key is only sent over a verified secure connection."
    }
}
