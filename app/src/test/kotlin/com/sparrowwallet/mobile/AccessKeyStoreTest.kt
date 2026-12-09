package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.electrum.StackAccessKeys
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The phone keeps a stack's access key encrypted, per host, and hands it to the network code for that host only. */
class AccessKeyStoreTest {
    private val key = "ssk_EEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEE"

    /** A stand-in for the Keystore cipher: flips every byte, so the stored bytes never hold the plain text. */
    private val cipher = object : StoreCipher {
        override fun seal(plain: ByteArray) = ByteArray(plain.size) { (plain[it].toInt() xor 0x5a).toByte() }
        override fun open(blob: ByteArray) = seal(blob)
    }

    private val dir: File = Files.createTempDirectory("access-keys").toFile()

    @After fun cleanUp() {
        StackAccessKeys.use(null)
        dir.deleteRecursively()
    }

    @Test fun keyIsEncryptedAtRest() {
        val file = File(dir, "access-keys.bin")
        AccessKeyStore(file, cipher).set("LTC-Electrum.Stack-Example.net", key)
        val stored = file.readBytes().decodeToString()
        assertFalse(stored.contains(key))
        assertFalse(stored.contains("stack-example"))
        assertEquals(key, AccessKeyStore(file, cipher).get("ltc-electrum.stack-example.net"))
    }

    @Test fun blankKeyRemovesIt() {
        val store = AccessKeyStore(File(dir, "access-keys.bin"), cipher)
        store.set("ltc-ord.stack-example.net", key)
        store.set("ltc-ord.stack-example.net", "   ")
        assertNull(store.get("ltc-ord.stack-example.net"))
    }

    @Test fun allKeysReadOnceByLowercaseHost() {
        val store = AccessKeyStore(File(dir, "access-keys.bin"), cipher)
        store.set("Stack.Example", key)
        store.set("ord.example", "ssk_other")
        assertEquals(mapOf("stack.example" to key, "ord.example" to "ssk_other"), store.all())
    }

    @Test fun unreadableFileHoldsNoKeys() {
        val file = File(dir, "access-keys.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertNull(AccessKeyStore(file, cipher).get("anything"))
    }

    @Test fun networkCodeGetsOnlyTheKeyForItsOwnHost() {
        val store = AccessKeyStore(File(dir, "access-keys.bin"), cipher)
        store.set("ltc-electrum.stack-example.net", key)
        StackAccessKeys.use(store::get)
        assertEquals(key, StackAccessKeys.forHost("ltc-electrum.stack-example.net"))
        assertNull(StackAccessKeys.forHost("electrum.public.example"))
        assertNull(StackAccessKeys.forHost(null))
    }
}
