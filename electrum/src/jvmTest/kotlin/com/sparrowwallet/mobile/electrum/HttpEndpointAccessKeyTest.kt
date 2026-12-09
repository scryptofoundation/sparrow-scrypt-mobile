package com.sparrowwallet.mobile.electrum

import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A web service behind a Scrypto stack's gatekeeper: unlock once with the key in a header, carry the ticket after,
 * unlock again once on a refused ticket, and never put the key in a path.
 */
class HttpEndpointAccessKeyTest {
    private val key = "ssk_DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD"
    private lateinit var server: HttpServer
    private val seen = CopyOnWriteArrayList<String>()
    private val unlocks = AtomicInteger()
    @Volatile private var validTicket = "none"
    @Volatile private var expireNext = 0
    @Volatile private var refuseKey = false
    //every ticket handed out stays good unless revoked, as on a stack where each unlock makes a new one
    private val issued = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var revoked: String? = null
    //requests carrying the revoked ticket wait here until both have arrived, so both are refused with it
    @Volatile private var bothRefused: CountDownLatch? = null
    private val pool = Executors.newCachedThreadPool()

    @BeforeTest fun start() {
        server = HttpsServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply { httpsConfigurator = HttpsConfigurator(TestTls.server) }
        server.executor = pool
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.toString()
            val sentKey = exchange.requestHeaders.getFirst("X-Access-Key")
            val ticket = exchange.requestHeaders.getFirst("X-Stack-Ticket")
            seen.add("${exchange.requestMethod} $path key=$sentKey ticket=$ticket")
            val (status, body) = when {
                path == "/stack/auth" -> if(refuseKey || sentKey != key) 403 to "{\"error\":\"access_key_not_accepted\"}" else {
                    validTicket = "v1.00000001.9999999999.t${unlocks.incrementAndGet()}"
                    issued.add(validTicket)
                    200 to "{\"ticket\":\"$validTicket\",\"expires_at\":9999999999,\"mode\":\"keys\"}"
                }
                ticket == null -> 401 to "{\"error\":\"access_key_required\"}"
                ticket == revoked -> {
                    bothRefused?.let { it.countDown(); it.await(5, TimeUnit.SECONDS) }
                    401 to "{\"error\":\"ticket_expired\"}"
                }
                expireNext > 0 || ticket !in issued -> { expireNext = maxOf(0, expireNext - 1); 401 to "{\"error\":\"ticket_expired\"}" }
                else -> 200 to "{\"chain\":\"mainnet\"}"
            }
            val bytes = body.encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.write(bytes)
            exchange.close()
        }
        server.start()
    }

    @AfterTest fun stop() {
        server.stop(0)
        pool.shutdownNow()
        HttpEndpoint.forgetTickets()
    }

    private fun base() = "https://127.0.0.1:${server.address.port}"

    /** An endpoint that checks the fake's certificate as it would a CA's: a key may be sent to it. */
    private fun stackAt(accessKey: String? = null) = HttpEndpoint(base(), accessKey = accessKey, tlsFactory = TestTls.client)

    @Test fun unlocksOnceAndReusesTicket(): Unit = runBlocking {
        val endpoint = stackAt(key)
        assertEquals(200, endpoint.get("/status").status)
        assertEquals(200, endpoint.get("/status").status)
        assertEquals(200, stackAt(key).get("/status").status, "another endpoint for the same server reuses the ticket")
        assertEquals(1, unlocks.get())
        assertTrue(seen[0].startsWith("POST /stack/auth key=$key"))
        assertTrue(seen.drop(1).all { it.contains("key=null") && it.contains("ticket=$validTicket") }, seen.toString())
    }

    @Test fun refusedTicketUnlocksOnceAndRetriesOnce(): Unit = runBlocking {
        val endpoint = stackAt(key)
        endpoint.get("/status")
        expireNext = 1
        assertEquals(200, endpoint.get("/status").status)
        assertEquals(2, unlocks.get())
        expireNext = 5
        val e = assertFailsWith<AccessKeyException> { endpoint.get("/status") }
        assertEquals("This server needs an access key.", e.message)
        assertEquals(3, unlocks.get(), "one unlock and one retry, never a loop")
    }

    @Test fun twoRequestsRefusedWithTheSameTicketUnlockOnce(): Unit = runBlocking {
        val a = stackAt(key)
        val b = stackAt(key)
        assertEquals(200, a.get("/status").status)
        assertEquals(1, unlocks.get())
        revoked = validTicket
        bothRefused = CountDownLatch(2)
        val answers = listOf(a, b).map { e -> async(Dispatchers.IO) { runCatching { e.get("/status").status } } }.awaitAll()
        assertEquals(2, unlocks.get(), "the second caller uses the ticket the first renewed: $seen")
        assertEquals(listOf(200, 200), answers.map { it.getOrThrow() })
    }

    @Test fun keyIsNotSentOverPlainHttp(): Unit = runBlocking {
        java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { s ->
            val e = assertFailsWith<AccessKeyException> {
                HttpEndpoint("http://127.0.0.1:${s.localPort}", timeoutMs = 1_000, accessKey = key).get("/status")
            }
            assertEquals(AccessKeyException.UNVERIFIED, e.message)
            //a connection the endpoint made would wait in the backlog, and accept would return it at once
            s.soTimeout = 500
            assertFailsWith<java.net.SocketTimeoutException>("nothing reached the server") { s.accept().close() }
        }
    }

    /** Without the proxy an onion name goes to local DNS, which anyone on the network can answer. */
    @Test fun keyIsNotSentToAnOnionWithoutTheProxy(): Unit = runBlocking {
        val e = assertFailsWith<AccessKeyException> {
            HttpEndpoint("http://abcdefghijklmnopqrstuvwxyz234567abcdefghijklmnopqrstuvwx.onion", timeoutMs = 1_000, accessKey = key).get("/status")
        }
        assertEquals(AccessKeyException.UNVERIFIED, e.message)
    }

    @Test fun refusedKeySaysNotAccepted(): Unit = runBlocking {
        refuseKey = true
        val e = assertFailsWith<AccessKeyException> { stackAt(key).get("/status") }
        assertEquals("The access key was not accepted.", e.message)
    }

    @Test fun noKeyAtAKeyedServerSaysNeedsKey(): Unit = runBlocking {
        val e = assertFailsWith<AccessKeyException> { stackAt().get("/status") }
        assertEquals(AccessKeyException.NEEDS_KEY, e.message)
        assertEquals(1, seen.size, "no unlock without a key")
    }

    @Test fun keyNeverInAPath(): Unit = runBlocking {
        stackAt(key).get("/status")
        assertTrue(seen.none { it.substringBefore(" key=").contains(key) }, seen.toString())
    }

    @Test fun anOrdinary401WithoutTheStacksWordsStaysAStatus(): Unit = runBlocking {
        server.removeContext("/")
        server.createContext("/") { exchange ->
            val bytes = "nope".encodeToByteArray()
            exchange.sendResponseHeaders(401, bytes.size.toLong())
            exchange.responseBody.write(bytes)
            exchange.close()
        }
        assertEquals(401, stackAt().get("/status").status)
    }

    /** A plain ord server: no /stack/auth (it answers [authStatus]), and [statusCode] for everything else. */
    private fun plainServer(authStatus: Int, statusCode: Int = 200) {
        server.removeContext("/")
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.toString()
            seen.add("${exchange.requestMethod} $path key=${exchange.requestHeaders.getFirst("X-Access-Key")} " +
                "ticket=${exchange.requestHeaders.getFirst("X-Stack-Ticket")}")
            val (status, body) = if(path == "/stack/auth") authStatus to "not found" else statusCode to "{\"chain\":\"mainnet\"}"
            val bytes = body.encodeToByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.write(bytes)
            exchange.close()
        }
    }

    private fun aKeyForAPlainServerIsIgnored(authStatus: Int): Unit = runBlocking {
        plainServer(authStatus)
        val endpoint = stackAt(key)
        assertEquals(200, endpoint.get("/status").status)
        assertEquals(200, endpoint.get("/status").status)
        assertEquals(200, stackAt(key).get("/status").status)
        assertEquals(1, seen.count { it.startsWith("POST /stack/auth") }, "asked once, then remembered as not a stack: $seen")
        assertTrue(seen.filter { it.startsWith("GET") }.all { it.endsWith("key=null ticket=null") }, seen.toString())
    }

    @Test fun aKeyForAServerWithoutStackAuth404IsIgnored(): Unit = aKeyForAPlainServerIsIgnored(404)

    @Test fun aKeyForAServerWithoutStackAuth405IsIgnored(): Unit = aKeyForAPlainServerIsIgnored(405)

    @Test fun anOrdinary401FromAPlainServerWithAKeyStaysAStatus(): Unit = runBlocking {
        plainServer(404, statusCode = 401)
        assertEquals(401, stackAt(key).get("/status").status)
        assertEquals(1, seen.count { it.startsWith("GET /status") }, "sent once, never resent: $seen")
        assertEquals(1, seen.count { it.startsWith("POST /stack/auth") }, seen.toString())
    }
}
