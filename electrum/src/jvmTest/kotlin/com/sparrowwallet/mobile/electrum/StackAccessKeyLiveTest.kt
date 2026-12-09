package com.sparrowwallet.mobile.electrum

import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The real Electrum client against a live Scrypto stack. Runs only with STACK_HOST set to its Electrum host and
 * STACK_KEY_FILE set to a file holding a key issued for the check (and is skipped otherwise, like the other live tests);
 * the key is never printed.
 */
class StackAccessKeyLiveTest {
    private val host: String? = System.getenv("STACK_HOST")
    private val keyFile: String? = System.getenv("STACK_KEY_FILE")?.takeIf { host != null }

    @Test fun unlocksAndReadsTheTip(): Unit = runBlocking {
        val path = keyFile ?: return@runBlocking
        val client = ElectrumClient(host!!, 50002, useTls = true, accessKey = File(path).readText().trim())
        client.connect()
        try {
            assertTrue(client.serverVersion()[0].startsWith("Fulcrum"))
            assertTrue(client.tipHeight() > 3_000_000, "a Litecoin mainnet tip")
        } finally {
            client.close()
        }
    }

    @Test fun withoutTheKeyTheUserIsToldOneIsNeeded(): Unit = runBlocking {
        keyFile ?: return@runBlocking
        val client = ElectrumClient(host!!, 50002, useTls = true)
        client.connect()
        try {
            val e = assertFailsWith<AccessKeyException> { client.serverVersion() }
            assertEquals("This server needs an access key.", e.message)
        } finally {
            client.close()
        }
    }
}
