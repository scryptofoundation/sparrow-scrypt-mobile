package com.sparrowwallet.mobile.electrum

import java.io.File
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * A certificate for localhost and 127.0.0.1, made once per test run, and a client socket factory that trusts it as a CA
 * would: the verified secure connection an access key may be sent over.
 */
object TestTls {
    private val keys: KeyStore by lazy {
        val file = File.createTempFile("stack-tls", ".p12").also { it.delete(); it.deleteOnExit() }
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val p = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "2",
            "-keystore", file.path, "-storetype", "PKCS12", "-storepass", "changeit", "-keypass", "changeit"
        ).redirectErrorStream(true).start()
        check(p.waitFor() == 0) { p.inputStream.readBytes().decodeToString() }
        KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "changeit".toCharArray()) } }
    }

    val server: SSLContext by lazy {
        SSLContext.getInstance("TLS").apply {
            init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, "changeit".toCharArray()) }.keyManagers, null, null)
        }
    }

    val client: SSLSocketFactory by lazy {
        SSLContext.getInstance("TLS").apply {
            init(null, TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keys) }.trustManagers, null)
        }.socketFactory
    }
}
