package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.crypto.Network
import com.sparrowwallet.mobile.crypto.ScriptType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WalletSetupTest {
    @Test
    fun newSeedsHaveTheChosenLength() {
        assertEquals(listOf(12, 24), WalletSetup.seedWordCounts)
        for(words in WalletSetup.seedWordCounts) {
            val mnemonic = WalletSetup.newMnemonic(words)
            assertEquals(words, mnemonic.split(" ").size)
            assertTrue(com.sparrowwallet.mobile.crypto.Bip39.isValid(mnemonic))
        }
        assertFalse(WalletSetup.newMnemonic(24) == WalletSetup.newMnemonic(24))
        assertTrue(runCatching { WalletSetup.newMnemonic(18) }.isFailure)
    }

    @Test
    fun scriptTypesFollowSegwit() {
        assertEquals(listOf(ScriptType.P2PKH), WalletSetup.scriptTypes(Coin.DOGECOIN, Network.MAINNET))
        assertEquals(ScriptType.P2WPKH, WalletSetup.scriptTypes(Coin.BELLSCOIN, Network.MAINNET).first())
        assertEquals(listOf(ScriptType.P2WPKH, ScriptType.P2SH_P2WPKH, ScriptType.P2PKH, ScriptType.P2TR),
            WalletSetup.scriptTypes(Coin.LITECOIN, Network.MAINNET))
        assertFalse(ScriptType.P2TR in WalletSetup.scriptTypes(Coin.BELLSCOIN, Network.TESTNET))
        assertEquals("Taproot", WalletSetup.scriptTypeLabel(ScriptType.P2TR))
    }

    @Test
    fun derivationMatchesTheCoinVectors() {
        assertEquals("m/44'/3'/0'", WalletSetup.derivation(Coin.DOGECOIN, Network.MAINNET, ScriptType.P2PKH))
        assertEquals("m/84'/1'/0'", WalletSetup.derivation(Coin.LITECOIN, Network.TESTNET, ScriptType.P2WPKH))
        assertEquals("m/44'/762'/0'", WalletSetup.derivation(Coin.BELLSCOIN, Network.MAINNET, ScriptType.P2PKH))
    }

    @Test
    fun electrumSeedsAreLitecoinOnly() {
        assertTrue(WalletSetup.electrumSeedAllowed(Coin.LITECOIN))
        assertFalse(WalletSetup.electrumSeedAllowed(Coin.DOGECOIN))
        assertFalse(WalletSetup.electrumSeedAllowed(Coin.BELLSCOIN))
    }

    @Test
    fun importDerivationCoversEveryScriptType() {
        assertEquals("m/1000'", WalletSetup.importDerivation(Coin.LITECOIN, Network.MAINNET, "MWEB"))
        assertEquals("m/44'/3'/0'", WalletSetup.importDerivation(Coin.DOGECOIN, Network.MAINNET, "P2PKH"))
        assertEquals("m/84'/2'/0'", WalletSetup.importDerivation(Coin.LITECOIN, Network.MAINNET, null))
    }
}
