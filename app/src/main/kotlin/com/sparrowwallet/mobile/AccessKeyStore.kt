package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.electrum.AccessKeyException
import com.sparrowwallet.mobile.electrum.StackAccessKeys
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

/** The host of a typed server URL, or null when it has none. */
fun urlHost(url: String): String? = runCatching { java.net.URI(url.trim()).host }.getOrNull()?.takeIf { it.isNotEmpty() }

/** One access key field on the server screen: the host it belongs to, the key it shows, and the key it showed when loaded. */
data class KeyField(val host: String, val typed: String, val loaded: String) {
    val name: String get() = host.trim().lowercase(Locale.ROOT)
    val changed: Boolean get() = typed.trim() != loaded.trim()
}

/**
 * What saving the server screen writes ([writes]: host to key, "" removes it), and the two fields as the save leaves them;
 * [refusal] is the sentence to show instead when nothing may be written.
 */
class AccessKeySave(val writes: Map<String, String>, val electrum: KeyField?, val indexer: KeyField?, val refusal: String? = null)

/**
 * The server screen's save, checked: planned first, then each field is checked with the key the plan leaves stored for
 * its host, since a key is per host and a key typed for one service on a host is the other service's key too. A refusal
 * writes nothing.
 */
fun checkedAccessKeySave(electrum: KeyField?, electrumVerified: Boolean, indexer: KeyField?, indexerUrl: String, useProxy: Boolean): AccessKeySave {
    val plan = planAccessKeySave(electrum, indexer)
    unverifiedKeyRefusal(plan.electrum, electrumVerified, plan.indexer, indexerUrl, useProxy)?.let { return AccessKeySave(emptyMap(), electrum, indexer, it) }
    return plan
}

/**
 * The server screen's save of its two access key fields, Electrum and indexer (null when the field is not shown). Only a
 * field changed since it was loaded is written, so a field left alone never puts its stale key back over the other's new
 * one when both name the same host (a self-hoster). Both changed for the same host: the Electrum field wins. After the
 * save each field shows, and counts as loaded, the key now stored for its host, so a second save writes nothing.
 */
fun planAccessKeySave(electrum: KeyField?, indexer: KeyField?): AccessKeySave {
    val writes = linkedMapOf<String, String>()
    for(f in listOfNotNull(electrum, indexer)) {
        if(f.changed && f.name !in writes) writes[f.name] = f.typed.trim()
    }
    fun after(f: KeyField?) = f?.let { field -> (writes[field.name] ?: field.typed).let { field.copy(typed = it, loaded = it) } }
    return AccessKeySave(writes, after(electrum), after(indexer))
}

/**
 * The sentence the server screen shows, saving nothing, when a typed key would go over a connection that is not
 * verified: an Electrum server without TLS or with any certificate accepted ([electrumVerified] false), or an indexer
 * over http ([indexerUrl]); a Tor .onion host is fine either way, but only through the proxy ([useProxy]): without it the
 * onion name goes to local DNS. Null when every typed key is safe to send.
 */
fun unverifiedKeyRefusal(electrum: KeyField?, electrumVerified: Boolean, indexer: KeyField?, indexerUrl: String, useProxy: Boolean): String? {
    val electrumUnsafe = electrum != null && electrum.typed.isNotBlank() && !StackAccessKeys.safeToSend(electrum.host, electrumVerified, useProxy)
    val indexerUnsafe = indexer != null && indexer.typed.isNotBlank() &&
        !StackAccessKeys.safeToSend(indexer.host, indexerUrl.trim().startsWith("https://", ignoreCase = true), useProxy)
    return if(electrumUnsafe || indexerUnsafe) AccessKeyException.UNVERIFIED else null
}

/**
 * Access keys for Scrypto stack servers, one per host, sealed with [cipher] (the Android Keystore in the app) in one
 * file. An access key is not wallet material: a file that cannot be read holds no keys, and the user enters them again.
 */
class AccessKeyStore(private val file: File, private val cipher: StoreCipher) {
    private val serializer = MapSerializer(String.serializer(), String.serializer())

    @Synchronized fun get(host: String): String? = read()[host.lowercase(Locale.ROOT)]

    /** Every key by host (lowercase), read once: for a screen that looks keys up as a host is typed. */
    @Synchronized fun all(): Map<String, String> = read()

    @Synchronized fun set(host: String, key: String?) {
        val keys = read().toMutableMap()
        val name = host.lowercase(Locale.ROOT)
        val value = key?.trim().orEmpty()
        if(value.isEmpty()) keys.remove(name) else keys[name] = value
        val sealed = cipher.seal(Json.encodeToString(serializer, keys).encodeToByteArray())
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(sealed)
        if(!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "Could not save the access keys" }
        }
    }

    private fun read(): Map<String, String> {
        if(!file.exists()) return emptyMap()
        return runCatching { Json.decodeFromString(serializer, cipher.open(file.readBytes()).decodeToString()) }.getOrDefault(emptyMap())
    }
}
