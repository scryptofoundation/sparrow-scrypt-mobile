package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.Bip39
import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.crypto.HDKey
import com.sparrowwallet.mobile.crypto.Network
import com.sparrowwallet.mobile.crypto.RawTx
import com.sparrowwallet.mobile.crypto.ScriptType
import com.sparrowwallet.mobile.crypto.SpendableInput
import com.sparrowwallet.mobile.crypto.TxOutput
import com.sparrowwallet.mobile.crypto.hexToBytes
import com.sparrowwallet.mobile.crypto.track.Verdict
import com.sparrowwallet.mobile.electrum.Utxo
import com.sparrowwallet.mobile.electrum.indexer.IndexerInscription
import com.sparrowwallet.mobile.electrum.indexer.IndexerOutput
import com.sparrowwallet.mobile.electrum.indexer.IndexerStatus
import com.sparrowwallet.mobile.electrum.indexer.InscriptionIndexer
import com.sparrowwallet.mobile.electrum.inscriptions.CheckPolicy
import com.sparrowwallet.mobile.electrum.inscriptions.InscriptionCheck
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Send holds every output of a transaction that writes a dunestone, as the desktop does, through the same functions the
 * app's Send uses ([sendWritesTokens], [sendLocalMayCarry]) on real Dogecoin dunestones: in every inscription-check mode,
 * and an indexer's "nothing" never clears one. The fixtures are drongo's, under vectors/dunes, each with the explorer URL
 * it can be read from.
 */
class DuneProtectionTest {
    private val p2pkh = "76a914${"11".repeat(20)}88ac".hexToBytes()

    private fun fixture(name: String): RawTx.Parsed =
        RawTx.parse(File("../vectors/dunes/$name").readLines().single { it.isNotBlank() && !it.startsWith("#") }.trim().hexToBytes())

    /** The real Dogecoin dunestones, and one with a non-minimal push of "D" (OP_PUSHDATA1) that ord-with-dunes reads too. */
    private val dunestones: List<RawTx.Parsed> = listOf(
        fixture("etching-billiondollardog.txt"),
        fixture("transfer-onedunelambo.txt"),
        RawTx.Parsed("d1".repeat(32), listOf(TxOutput(0, "6a4c0144".hexToBytes()), TxOutput(5_000_000, p2pkh), TxOutput(7_000_000, p2pkh)))
    )

    /** A plain payment: Send may take its output. */
    private val plain = RawTx.Parsed("e1".repeat(32), listOf(TxOutput(5_000_000, p2pkh)))

    /** Every output but the OP_RETURN, as ready coins by outpoint. */
    private fun coins(tx: RawTx.Parsed): Map<String, Utxo> = tx.outputs.withIndex()
        .filter { it.value.script[0] != 0x6a.toByte() }
        .associate { "${tx.txid}:${it.index}" to Utxo(tx.txid, it.index, 5_000_000, it.value.value) }

    private class Reader(override var runesAware: Boolean) : InscriptionIndexer {
        var asked = 0
        override var asksOneAtATime = false
        override suspend fun status() = IndexerStatus("mainnet", runesAware, 1)
        override suspend fun outputs(outpoints: List<String>): Map<String, IndexerOutput> {
            asked++
            return outpoints.associateWith { IndexerOutput(it, true, emptyList(), emptyMap(), false) }
        }
        override suspend fun inscription(id: String): IndexerInscription? = error("Send never asks for an inscription")
        override fun close() {}
    }

    private class Mode(val name: String, val setting: InscriptionSetting, val reader: Reader?, val airGapped: Boolean = false)

    /**
     * Built-in, air-gapped, Public (Nintondo on Dogecoin, Pepecoin and Bellscoin; none on Junkcoin), Your own on a
     * Nintondo host, and Your own with an ord that says its rune index is on and one that does not.
     */
    private fun modes() = listOf(
        Mode("built-in", InscriptionSetting.BuiltIn, null),
        Mode("air-gapped", InscriptionSetting.Public, Reader(true), airGapped = true),
        Mode("public", InscriptionSetting.Public, Reader(false)),
        Mode("own Nintondo", InscriptionSetting.YourOwn("https://doge-mainnet-api.nintondo.io"), Reader(false)),
        Mode("own ord, runes index", InscriptionSetting.YourOwn("https://ord.example"), Reader(true)),
        Mode("own ord, no runes index", InscriptionSetting.YourOwn("https://ord.example"), Reader(false))
    )

    private suspend fun states(coin: Coin, mode: Mode, txs: List<RawTx.Parsed>, results: Map<String, InscriptionCheck>?): CoinStates {
        val byTxid = txs.associateBy { it.txid }
        val ready = txs.map { coins(it) }.fold(emptyMap<String, Utxo>()) { all, more -> all + more }
        val readers = IndexerReaders { _, _, _, _ -> mode.reader ?: error("no reader in this mode") }
        mode.reader?.asked = 0
        val states = classifySend(ready, results, coin, Network.MAINNET, mode.setting, null, readers, mode.airGapped,
            { utxo -> sendWritesTokens { byTxid[utxo.txHash] } },
            { utxo -> sendLocalMayCarry(coin, utxo) { byTxid[utxo.txHash] } })
        //the indexer's "nothing" was really asked for wherever the mode has one, so it is what failed to clear the coins
        val answers = mode.reader != null && !mode.airGapped && mode.setting.url(coin, Network.MAINNET) != null
        assertEquals(answers, (mode.reader?.asked ?: 0) > 0, "$coin ${mode.name} asked")
        return states
    }

    private fun row(outpoint: String, verdict: Verdict, reason: String? = null) = InscriptionCheck(
        outpoint.substringBefore(':'), outpoint.substringAfter(':').toInt(), verdict, InscriptionCheck.Source.BUILT_IN, false,
        emptyList(), reason, "ab".repeat(32), emptyList())

    /**
     * On the dune and june chains every output of a dunestone transaction is held in every mode, whether the wallet was
     * never checked, its check run wrote "may carry runes" for the coin, or an older file holds a proven Clean row: an
     * indexer's "nothing" (no public indexer the phone uses reports dunes) never clears it. A plain coin stays free.
     */
    @Test
    fun dunestoneOutputsAreHeldInEveryMode(): Unit = runBlocking {
        for(coin in listOf(Coin.DOGECOIN, Coin.PEPECOIN, Coin.JUNKCOIN)) {
            for(mode in modes()) {
                val all = dunestones + plain
                val outpoints = dunestones.flatMap { coins(it).keys }
                val rowSets = listOf<Pair<String, Map<String, InscriptionCheck>?>>(
                    "never checked" to null,
                    "may carry runes" to outpoints.associateWith { row(it, Verdict.UNCHECKED, CheckPolicy.MAY_CARRY_RUNES) },
                    "proven clean" to outpoints.associateWith { row(it, Verdict.CLEAN) }
                )
                for((rows, results) in rowSets) {
                    val states = states(coin, mode, all, results)
                    for(op in outpoints) {
                        assertEquals(CoinState.HELD, states.state(op), "$coin ${mode.name} $rows $op")
                    }
                    if(results == null) {
                        assertEquals(CoinState.CLEAN, states.state("${plain.txid}:0"), "$coin ${mode.name} plain coin")
                    }
                }
            }
        }
    }

    /**
     * Litecoin and Bellscoin hold them too wherever no indexer vouches for tokens: Built-in, air-gapped, a Nintondo reader
     * (inscriptions only; Bellscoin's Public one), and (Litecoin) an ord without its rune index.
     */
    @Test
    fun dunestoneOutputsAreHeldOnOtherCoinsWithoutATokenIndex(): Unit = runBlocking {
        val outpoints = dunestones.flatMap { coins(it).keys }
        val cases = listOf(
            Coin.LITECOIN to modes().filter { it.name in setOf("built-in", "air-gapped", "own Nintondo", "own ord, no runes index") },
            Coin.BELLSCOIN to modes().filter { it.name in setOf("built-in", "air-gapped", "public", "own Nintondo") }
        )
        for((coin, modes) in cases) {
            for(mode in modes) {
                for(results in listOf(null, outpoints.associateWith { row(it, Verdict.UNCHECKED, CheckPolicy.MAY_CARRY_RUNES) })) {
                    val states = states(coin, mode, dunestones, results)
                    for(op in outpoints) {
                        assertEquals(CoinState.HELD, states.state(op), "$coin ${mode.name} ${results != null} $op")
                    }
                }
            }
        }
    }

    /** The ordinary Send's automatic selection (and Send max with Unchecked coins) never takes a dunestone output. */
    @Test
    fun automaticSelectionSkipsDunestoneOutputs(): Unit = runBlocking {
        val key = HDKey.fromSeed(Bip39.seed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", "")).derivePath("m/84'/3'/0'/0/0")
        for(mode in modes()) {
            val states = states(Coin.DOGECOIN, mode, dunestones + plain, null)
            val inputs = (dunestones + plain).flatMap { tx -> coins(tx).values }
                .map { SpendableInput(it.txHash, it.txPos.toLong(), it.value, key, ScriptType.P2PKH) to states.state("${it.txHash}:${it.txPos}") }
            val tiers = SpendTiers.of(inputs)
            val plainOnly = listOf("${plain.txid}:0")
            assertEquals(plainOnly, tiers.candidates(includeHeld = false, sendMax = false).map { outpoint(it) }, mode.name)
            assertEquals(plainOnly, tiers.candidates(includeHeld = false, sendMax = true, includeUnchecked = true).map { outpoint(it) }, mode.name)
            assertEquals(plainOnly, tiers.candidates(includeHeld = true, sendMax = false, pegIn = true).map { outpoint(it) }, mode.name)
            assertTrue(dunestones.flatMap { coins(it).keys }.all { op -> tiers.held.any { outpoint(it) == op } }, mode.name)
        }
    }
}
