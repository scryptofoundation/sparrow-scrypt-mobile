package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.storage.VaultData
import java.util.concurrent.ConcurrentHashMap

/**
 * The names of the wallets opened to use this session, by their vault. A vault with changed labels is another one: the wallet
 * keeps its name under the one before as well, which a screen or a sync that began earlier still holds.
 */
internal class SessionNames {
    private val names = ConcurrentHashMap<VaultData, String>()

    operator fun get(data: VaultData): String? = names[data]

    operator fun set(data: VaultData, name: String) {
        names[data] = name
    }

    /** The wallet open as [data] is open as [updated] too. */
    fun keep(data: VaultData, updated: VaultData) {
        names[data]?.let { names[updated] = it }
    }

    /** The wallet [name] was deleted. */
    fun forget(name: String) {
        names.values.removeAll { it == name }
    }
}
