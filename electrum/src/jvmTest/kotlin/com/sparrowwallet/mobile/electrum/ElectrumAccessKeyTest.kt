package com.sparrowwallet.mobile.electrum

import kotlinx.coroutines.runBlocking
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The access key for a Scrypto stack's gatekeeper: sent once, as the connection's first line, only when one is set; its
 * refusals are said in the app's own fixed sentences.
 */
class ElectrumAccessKeyTest {
    private val key = "ssk_CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC"

    /** One connection: records every line, answers the first with [first] (null treats it as a request), others with a result. */
    private fun serve(server: ServerSocket, first: (String) -> String?): MutableList<String> {
        val seen = CopyOnWriteArrayList<String>()
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    val input = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                    val out = PrintWriter(socket.getOutputStream(), true)
                    var isFirst = true
                    while(true) {
                        val line = input.readLine()?.trim() ?: break
                        seen.add(line)
                        val reply = if(isFirst) first(line) else null
                        isFirst = false
                        if(reply != null) {
                            out.println(reply)
                            if(reply.contains("-3205")) break
                            continue
                        }
                        val id = Regex("\"id\"\\s*:\\s*(\\d+)").find(line)?.groupValues?.get(1) ?: "null"
                        out.println("{\"id\":$id,\"result\":[\"Fulcrum 2.1.4\",\"1.4\"]}")
                    }
                }
            }
        }
        return seen
    }

    /** A TLS server whose certificate the client checks as it would a CA's: a key may be sent to it. */
    private fun server(): ServerSocket = TestTls.server.serverSocketFactory.createServerSocket(0, 1, InetAddress.getLoopbackAddress())

    private fun client(port: Int, accessKey: String? = null) =
        ElectrumClient("127.0.0.1", port, useTls = true, tlsFactory = TestTls.client, accessKey = accessKey)

    /** Whether anything connected to [s]: a connection the client made waits in the backlog, so accept returns it at once. */
    private fun anythingConnected(s: ServerSocket): Boolean {
        s.soTimeout = 500
        return try {
            s.accept().close()
            true
        } catch(e: java.net.SocketTimeoutException) {
            false
        }
    }

    @Test fun keyIsNotSentOverATrustAllConnection(): Unit = runBlocking {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { s ->
            val e = assertFailsWith<AccessKeyException> {
                ElectrumClient("127.0.0.1", s.localPort, useTls = true, allowSelfSigned = true, timeoutMs = 1_000, accessKey = key).connect()
            }
            assertEquals(AccessKeyException.UNVERIFIED, e.message)
            assertEquals("An access key is only sent over a verified secure connection.", e.message)
            assertFalse(anythingConnected(s), "refused before connecting")
        }
    }

    @Test fun keyIsNotSentOverPlainTcp(): Unit = runBlocking {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { s ->
            val e = assertFailsWith<AccessKeyException> {
                ElectrumClient("127.0.0.1", s.localPort, useTls = false, timeoutMs = 1_000, accessKey = key).connect()
            }
            assertEquals(AccessKeyException.UNVERIFIED, e.message)
            assertFalse(anythingConnected(s), "refused before connecting")
        }
    }

    @Test fun keyIsNotSentToAnOnionWithoutTheProxy(): Unit = runBlocking {
        val e = assertFailsWith<AccessKeyException> {
            ElectrumClient("abcdefghijklmnopqrstuvwxyz234567abcdefghijklmnopqrstuvwx.onion", 50001, useTls = false, timeoutMs = 1_000,
                accessKey = key).connect()
        }
        assertEquals(AccessKeyException.UNVERIFIED, e.message)
    }

    @Test fun sendsStackAuthFirstOnlyWhenKeySet(): Unit = runBlocking {
        server().use { s ->
            val seen = serve(s) { if(it.contains("stack.auth")) "{\"jsonrpc\":\"2.0\",\"id\":\"stack-auth\",\"result\":{\"mode\":\"keys\"}}" else null }
            val client = client(s.localPort, key)
            client.connect()
            assertEquals("Fulcrum 2.1.4", client.serverVersion()[0])
            assertTrue(seen[0].contains("\"method\":\"stack.auth\"") && seen[0].contains(key))
            assertTrue(seen[1].contains("server.version"))
            client.close()
        }
        server().use { s ->
            val seen = serve(s) { null }
            val client = client(s.localPort)
            client.connect()
            client.serverVersion()
            assertEquals(1, seen.size)
            assertFalse(seen[0].contains("stack.auth"))
            client.close()
        }
    }

    @Test fun error32052SaysNotAccepted(): Unit = runBlocking {
        server().use { s ->
            serve(s) { "{\"jsonrpc\":\"2.0\",\"id\":\"stack-auth\",\"error\":{\"code\":-32052,\"message\":\"server words\"}}" }
            val client = client(s.localPort, key)
            val e = assertFailsWith<AccessKeyException> { client.connect() }
            assertEquals(AccessKeyException.NOT_ACCEPTED, e.message)
            assertEquals("The access key was not accepted.", e.message)
        }
    }

    @Test fun error32051SaysNeedsKey(): Unit = runBlocking {
        server().use { s ->
            serve(s) { line ->
                val id = Regex("\"id\"\\s*:\\s*(\\d+)").find(line)?.groupValues?.get(1) ?: "null"
                "{\"jsonrpc\":\"2.0\",\"id\":$id,\"error\":{\"code\":-32051,\"message\":\"server words\"}}"
            }
            val client = client(s.localPort)
            client.connect()
            val e = assertFailsWith<AccessKeyException> { client.serverVersion() }
            assertEquals("This server needs an access key.", e.message)
            client.close()
        }
    }

    @Test fun unknownMethodReplyCarriesOnWithoutKey(): Unit = runBlocking {
        server().use { s ->
            val seen = serve(s) { "{\"jsonrpc\":\"2.0\",\"id\":\"stack-auth\",\"error\":{\"code\":-32601,\"message\":\"unknown method\"}}" }
            val client = client(s.localPort, key)
            client.connect()
            assertEquals("Fulcrum 2.1.4", client.serverVersion()[0])
            assertEquals(2, seen.size)
            client.close()
        }
    }

    @Test fun blankKeyIsNoKey(): Unit = runBlocking {
        server().use { s ->
            val seen = serve(s) { null }
            val client = client(s.localPort, "  ")
            client.connect()
            client.serverVersion()
            assertFalse(seen[0].contains("stack.auth"))
            client.close()
        }
    }
}
