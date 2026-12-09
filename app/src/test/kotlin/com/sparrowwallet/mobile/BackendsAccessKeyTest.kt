package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.ChainParams
import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.crypto.Network
import com.sparrowwallet.mobile.electrum.AccessKeyException
import com.sparrowwallet.mobile.electrum.StackAccessKeys
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

/**
 * Test on the server screen connects with the key as typed, for that one connection, and never stores it: a failed Test
 * must not replace or delete the key the saved server works with.
 */
class BackendsAccessKeyTest {
    @After fun reset() = StackAccessKeys.use(null)

    private fun plainServer(server: ServerSocket) = WalletRepository.ServerSettings(
        host = "127.0.0.1", port = server.localPort, useTls = false, allowSelfSigned = false,
        esploraUrl = null, useProxy = false, proxyHost = "127.0.0.1", proxyPort = 9050)

    private val params = ChainParams.of(Coin.LITECOIN, Network.MAINNET)

    @Test fun aTypedEmptyKeyTestsWithNoKeyWhateverIsStored(): Unit = runBlocking {
        StackAccessKeys.use { "ssk_stored" }
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            //No key is sent, so a plain connection is allowed: the first line the server sees is the handshake itself
            var firstLine: String? = null
            kotlin.concurrent.thread(isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        val input = socket.getInputStream().bufferedReader()
                        val line = input.readLine()
                        firstLine = line
                        val id = Regex("\"id\"\\s*:\\s*(\\d+)").find(line)?.groupValues?.get(1) ?: "0"
                        socket.getOutputStream().write("{\"id\":$id,\"result\":[\"Fulcrum 2.1.4\",\"1.4\"]}\n".encodeToByteArray())
                        socket.getOutputStream().flush()
                        input.readLine()
                    }
                }
            }
            val backend = Backends.open(plainServer(server), params, accessKeyOverride = "")
            backend.connect()
            backend.close()
            assertEquals(true, firstLine?.contains("server.version"))
            assertEquals(false, firstLine?.contains("stack.auth"))
        }
    }

    @Test fun withoutATypedKeyTheStoredOneIsUsed(): Unit = runBlocking {
        StackAccessKeys.use { "ssk_stored" }
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            //The stored key would go over plain TCP: refused before connecting, which proves it was picked up
            val e = assertThrows(AccessKeyException::class.java) { runBlocking { Backends.open(plainServer(server), params).connect() } }
            assertEquals(AccessKeyException.UNVERIFIED, e.message)
        }
    }

    @Test fun aTypedKeyIsUsedInsteadOfTheStoredOne(): Unit = runBlocking {
        StackAccessKeys.use { null }
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val e = assertThrows(AccessKeyException::class.java) {
                runBlocking { Backends.open(plainServer(server), params, accessKeyOverride = "ssk_typed").connect() }
            }
            assertEquals(AccessKeyException.UNVERIFIED, e.message)
        }
    }
}
