package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.ChainParams
import com.sparrowwallet.mobile.crypto.Bip39
import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.crypto.Network
import com.sparrowwallet.mobile.crypto.ScriptType

/** What creating or restoring a wallet may choose for each coin. */
object WalletSetup {
    /** Seed lengths offered for a new wallet, the default first. */
    val seedWordCounts = listOf(12, 24)

    /** A new BIP39 seed of [words] words: 128 bits of entropy for 12, 256 for 24. */
    fun newMnemonic(words: Int): String {
        require(words in seedWordCounts) { "A new seed has 12 or 24 words" }
        return Bip39.entropyToMnemonic(ByteArray(words * 4 / 3).also { java.security.SecureRandom().nextBytes(it) })
    }

    /** Script types the coin offers on the network, its default first, Taproot last and only where it is active. */
    fun scriptTypes(coin: Coin, network: Network): List<ScriptType> {
        val base = if(coin.segwit) listOf(ScriptType.P2WPKH, ScriptType.P2SH_P2WPKH, ScriptType.P2PKH) else listOf(ScriptType.P2PKH)
        return if(ChainParams.of(coin, network).supports(ScriptType.P2TR)) base + ScriptType.P2TR else base
    }

    fun derivation(coin: Coin, network: Network, scriptType: ScriptType): String =
        ChainParams.of(coin, network).derivationPath(scriptType)

    /** The account path for an imported file that carries none: MWEB's m/1000', else the script type's. */
    fun importDerivation(coin: Coin, network: Network, scriptType: String?): String =
        if(scriptType == "MWEB") "m/1000'"
        else derivation(coin, network, scriptType?.let { walletScriptType(it) } ?: ChainParams.of(coin, network).defaultScriptType)

    /** Electrum seeds exist only in Electrum-LTC; no other coin's wallet makes them. */
    fun electrumSeedAllowed(coin: Coin): Boolean = coin == Coin.LITECOIN

    fun scriptTypeLabel(scriptType: ScriptType): String = when(scriptType) {
        ScriptType.P2WPKH -> "Native Segwit"
        ScriptType.P2SH_P2WPKH -> "Nested Segwit"
        ScriptType.P2PKH -> "Legacy"
        ScriptType.P2TR -> "Taproot"
    }
}
