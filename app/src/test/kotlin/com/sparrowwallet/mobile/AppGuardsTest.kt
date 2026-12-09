package com.sparrowwallet.mobile

import android.content.ContextWrapper
import com.sparrowwallet.mobile.crypto.AirGappedException
import com.sparrowwallet.mobile.crypto.Network
import com.sparrowwallet.mobile.crypto.NetworkPolicy
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class AppGuardsTest {
    @AfterTest fun reset() { NetworkPolicy.blocked = false }

    @Test fun priceFetchOpensNoConnectionWhenBlocked(): Unit = runBlocking {
        ServerSocket(0).use { server ->
            server.soTimeout = 500
            NetworkPolicy.blocked = true
            assertNull(PriceService.fetch("http://127.0.0.1:${server.localPort}/"))
            assertFailsWith<SocketTimeoutException> { server.accept() }
        }
    }

    /** With a proxy set, a price request goes to the proxy with the host name unresolved, and nowhere else. */
    @Test fun priceFetchGoesThroughTheProxy(): Unit = runBlocking {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        ServerSocket(0).use { socks ->
            kotlin.concurrent.thread(isDaemon = true) {
                runCatching {
                    socks.accept().use { c ->
                        val input = java.io.DataInputStream(c.getInputStream())
                        val out = c.getOutputStream()
                        input.readByte()
                        repeat(input.readUnsignedByte()) { input.readByte() }
                        out.write(byteArrayOf(5, 0))
                        input.readByte(); input.readByte(); input.readByte()
                        require(input.readUnsignedByte() == 3) { "proxy was given an IP, not a hostname" }
                        val name = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }.decodeToString()
                        asked += name + ":" + input.readUnsignedShort()
                        out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                        val request = StringBuilder()
                        while(!request.endsWith("\r\n\r\n")) request.append(input.readUnsignedByte().toChar())
                        asked += request.lines().first()
                        val body = """{"litecoin":{"usd":84.5}}"""
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body".encodeToByteArray())
                        out.flush()
                    }
                }
            }
            val proxy = com.sparrowwallet.mobile.electrum.SocksProxy("127.0.0.1", socks.localPort)
            // an unresolvable name: it must reach the proxy as a name, never be looked up here
            val answer = PriceService.fetch("http://prices.invalid/api/v3/simple/price?ids=litecoin&vs_currencies=usd", proxy)
            kotlin.test.assertEquals("""{"litecoin":{"usd":84.5}}""", answer)
        }
        kotlin.test.assertEquals(listOf("prices.invalid:80", "GET /api/v3/simple/price?ids=litecoin&vs_currencies=usd HTTP/1.1"), asked)
    }

    @Test fun priceProxyIsTheCoinsOwn() {
        val direct = WalletRepository.ServerSettings("h", 1, true, false, false, "127.0.0.1", 9050)
        val tor = direct.copy(useProxy = true)
        assertNull(priceProxy(listOf(null, null)))
        assertNull(priceProxy(listOf(direct, null)))
        kotlin.test.assertEquals(com.sparrowwallet.mobile.electrum.SocksProxy("127.0.0.1", 9050), priceProxy(listOf(tor, null)))
        kotlin.test.assertEquals(com.sparrowwallet.mobile.electrum.SocksProxy("127.0.0.1", 9150), priceProxy(listOf(direct, tor.copy(proxyPort = 9150))))
    }

    @Test fun mwebdRefusesToStartWhenBlocked() {
        NetworkPolicy.blocked = true
        assertFailsWith<AirGappedException> { MwebdService.get(ContextWrapper(null), Network.TESTNET, null) }
    }

    // WorkManager.getInstance throws in a JVM test, so returning quietly proves the guard ran first
    @Test fun scheduleIsNoOpWhenBlocked() {
        NetworkPolicy.blocked = true
        SyncWorker.schedule(ContextWrapper(null), 15)
        SyncWorker.runNow(ContextWrapper(null))
    }

    @Test fun stopAllWithNothingRunningIsSafe() {
        MwebdService.stopAll()
    }

    // SyncStore(null context) would throw, so false without an exception means nothing was touched
    @Test fun syncWorkerDoesNothingWhenBlocked(): Unit = runBlocking {
        NetworkPolicy.blocked = true
        assertFalse(SyncWorker.runChecks(ContextWrapper(null)))
    }
}
