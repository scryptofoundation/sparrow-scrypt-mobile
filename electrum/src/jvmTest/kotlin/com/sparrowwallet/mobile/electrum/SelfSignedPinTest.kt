package com.sparrowwallet.mobile.electrum

import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * A server whose certificate is not checked against a CA ("self-signed") is held to the certificate it first showed:
 * a different one later is refused before anything is sent, and never replaces the one remembered.
 */
class SelfSignedPinTest {
    private class MapPins : SelfSignedPins.Store {
        val map = HashMap<String, String>()
        override fun get(endpoint: String): String? = map[endpoint]
        override fun put(endpoint: String, sha256: String) { map[endpoint] = sha256 }
        override fun remove(endpoint: String) { map.remove(endpoint) }
    }

    private val pins = MapPins()
    private lateinit var before: SelfSignedPins.Store

    @BeforeTest fun usePins() { before = SelfSignedPins.store; SelfSignedPins.store = pins }
    @AfterTest fun restorePins() { SelfSignedPins.store = before }

    private fun keystore(): KeyStore {
        val file = File.createTempFile("pin-tls", ".p12").also { it.delete(); it.deleteOnExit() }
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val p = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=electrum.example", "-validity", "2",
            "-keystore", file.path, "-storetype", "PKCS12", "-storepass", "changeit", "-keypass", "changeit"
        ).redirectErrorStream(true).start()
        check(p.waitFor() == 0) { p.inputStream.readBytes().decodeToString() }
        return KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "changeit".toCharArray()) } }
    }

    private fun fingerprint(keys: KeyStore): String =
        MessageDigest.getInstance("SHA-256").digest(keys.getCertificate("server").encoded).joinToString("") { "%02x".format(it) }

    /** A TLS server showing [keys]' certificate. [received] turns true if a client sends it anything after the handshake. */
    private class Server(keys: KeyStore) : AutoCloseable {
        val received = AtomicBoolean(false)
        val served = CountDownLatch(1)
        private val socket = (SSLContext.getInstance("TLS").apply {
            init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, "changeit".toCharArray()) }.keyManagers, null, null)
        }.serverSocketFactory.createServerSocket(0) as SSLServerSocket)
        val port: Int get() = socket.localPort

        init {
            thread(isDaemon = true) {
                while(!socket.isClosed) {
                    val c = runCatching { socket.accept() as SSLSocket }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        runCatching { c.use { it.soTimeout = 3000; it.startHandshake(); if(it.getInputStream().read() >= 0) received.set(true) } }
                        served.countDown()
                    }
                }
            }
        }

        override fun close() = socket.close()
    }

    private fun client(port: Int, selfSigned: Boolean = true) = ElectrumClient("127.0.0.1", port, useTls = true, allowSelfSigned = selfSigned, timeoutMs = 5000)

    @Test fun theFirstCertificateSeenIsRemembered() {
        val keys = keystore()
        Server(keys).use { server ->
            val c = client(server.port)
            runBlocking { c.connect() }
            c.close()
            assertEquals(fingerprint(keys), pins.map["127.0.0.1:${server.port}"])
        }
    }

    @Test fun theRememberedCertificateConnectsAgain() {
        val keys = keystore()
        Server(keys).use { server ->
            pins.map["127.0.0.1:${server.port}"] = fingerprint(keys)
            val c = client(server.port)
            runBlocking { c.connect() }
            c.close()
            assertEquals(fingerprint(keys), pins.map["127.0.0.1:${server.port}"])
        }
    }

    @Test fun anotherCertificateIsRefusedBeforeAnythingIsSentAndTheRememberedOneStays() {
        val first = fingerprint(keystore())
        Server(keystore()).use { server ->
            pins.map["127.0.0.1:${server.port}"] = first
            val refusal = assertFailsWith<CertificateChangedException> { runBlocking { client(server.port).connect() } }
            assertEquals(CertificateChangedException.CHANGED, refusal.message)
            server.served.await(5, TimeUnit.SECONDS)
            assertFalse(server.received.get(), "the client wrote to a server whose certificate had changed")
            assertEquals(first, pins.map["127.0.0.1:${server.port}"])
        }
    }

    @Test fun forgettingTheCertificateLetsTheNextOneBeRemembered() {
        val keys = keystore()
        Server(keys).use { server ->
            val endpoint = "127.0.0.1:${server.port}"
            pins.map[endpoint] = fingerprint(keystore())
            SelfSignedPins.forget("127.0.0.1", server.port)
            assertNull(pins.map[endpoint])
            val c = client(server.port)
            runBlocking { c.connect() }
            c.close()
            assertEquals(fingerprint(keys), pins.map[endpoint])
        }
    }

    @Test fun aCaCheckedConnectionRemembersNothing() {
        TestTls.server.serverSocketFactory.createServerSocket(0).use { server ->
            thread(isDaemon = true) {
                val c = runCatching { server.accept() as SSLSocket }.getOrNull()
                runCatching { c?.use { it.soTimeout = 3000; it.startHandshake(); it.getInputStream().read() } }
            }
            val c = ElectrumClient("127.0.0.1", server.localPort, useTls = true, tlsFactory = TestTls.client, timeoutMs = 5000)
            runBlocking { c.connect() }
            c.close()
            assertEquals(emptyMap(), pins.map)
        }
    }

    @Test fun anAccessKeyStillNeedsACaCheckedConnectionWhenTheCertificateIsRemembered() {
        val keys = keystore()
        Server(keys).use { server ->
            pins.map["127.0.0.1:${server.port}"] = fingerprint(keys)
            val keyed = ElectrumClient("127.0.0.1", server.port, useTls = true, allowSelfSigned = true, timeoutMs = 5000, accessKey = "sk_test")
            val refusal = assertFailsWith<AccessKeyException> { runBlocking { keyed.connect() } }
            assertEquals(AccessKeyException.UNVERIFIED, refusal.message)
        }
    }
}
