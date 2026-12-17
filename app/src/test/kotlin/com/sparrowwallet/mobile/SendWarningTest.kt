package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.Addresses
import com.sparrowwallet.mobile.crypto.Bip39
import com.sparrowwallet.mobile.crypto.ChainParams
import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.crypto.HDKey
import com.sparrowwallet.mobile.crypto.Network
import com.sparrowwallet.mobile.crypto.ScriptType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SendWarningTest {
    private val master = HDKey.fromSeed(Bip39.seed(
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", ""))
    private val doge = ChainParams.of(Coin.DOGECOIN, Network.MAINNET)
    private val dogeReceive0 = Addresses.forKey(master.derivePath("m/44'/3'/0'/0/0").pubKey, ScriptType.P2PKH, doge)

    @Test
    fun sharedEncodingIsReported() {
        assertTrue(Coin.DINGOCOIN in Addresses.coinsSharingEncoding(dogeReceive0, doge))
        val warning = sendWarning(Coin.DOGECOIN, Network.MAINNET, dogeReceive0)
        assertTrue(warning != null && "Dingocoin" in warning, warning)
    }

    @Test
    fun segwitAddressHasNoWarning() {
        val ltc = ChainParams.of(Coin.LITECOIN, Network.MAINNET)
        val address = Addresses.forKey(master.derivePath("m/84'/2'/0'/0/0").pubKey, ScriptType.P2WPKH, ltc)
        assertNull(sendWarning(Coin.LITECOIN, Network.MAINNET, address))
    }

    @Test
    fun severalCoinsAreListedOnce() {
        val pepTest = ChainParams.of(Coin.PEPECOIN, Network.TESTNET)
        val address = Addresses.forKey(master.derivePath("m/44'/1'/0'/0/0").pubKey, ScriptType.P2PKH, pepTest)
        val warning = sendWarning(Coin.PEPECOIN, Network.TESTNET, address)!!
        assertTrue(warning.startsWith("Dogecoin, Luckycoin and Dingocoin addresses look the same as Pepecoin ones"), warning)
    }

    /** It is shown for every such address, so it says why, what is being sent, and what to check. */
    @Test
    fun theWarningSaysWhatIsSentAndWhatToCheck() {
        assertEquals("Bellscoin and Dingocoin addresses look the same as Dogecoin ones, so this phone cannot tell which coin " +
            "an address is for. You are sending Dogecoin. Make sure you were given a Dogecoin address: " +
            "coins sent to another coin's address may be lost.",
            sendWarning(Coin.DOGECOIN, Network.MAINNET, dogeReceive0))
        assertEquals("This is a Dogecoin address", sendWarningTick(Coin.DOGECOIN))
    }
}
