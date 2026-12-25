package com.sparrowwallet.mobile.electrum

import com.sparrowwallet.mobile.crypto.Bip39
import com.sparrowwallet.mobile.crypto.HDKey
import com.sparrowwallet.mobile.crypto.ScriptType
import com.sparrowwallet.mobile.crypto.Scripts
import com.sparrowwallet.mobile.crypto.toHex
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WalletScannerTest {
    private val master = HDKey.fromSeed(Bip39.seed("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"))

    /** A chain known per script: balances, history, utxos and transactions; records what it was asked. */
    private class FakeBackend : ChainBackend {
        val balances = HashMap<String, Balance>()
        val histories = HashMap<String, List<HistoryEntry>>()
        val utxos = HashMap<String, List<Utxo>>()
        val txs = HashMap<String, TxDetail>()
        val txRequests = ArrayList<String>()
        val historyRequests = ArrayList<String>()
        val unspentRequests = ArrayList<String>()

        override suspend fun connect() {}
        override suspend fun balance(script: ByteArray) = balances[script.toHex()] ?: Balance(0, 0)
        override suspend fun history(script: ByteArray): List<HistoryEntry> {
            historyRequests += script.toHex()
            return histories[script.toHex()] ?: emptyList()
        }
        override suspend fun unspent(script: ByteArray): List<Utxo> {
            unspentRequests += script.toHex()
            return utxos[script.toHex()] ?: emptyList()
        }
        override suspend fun transaction(txid: String): TxDetail { txRequests += txid; return txs.getValue(txid) }
        override suspend fun rawTransaction(txid: String): ByteArray = error("not used")
        override suspend fun broadcast(txHex: String) = error("not used")
        override suspend fun tipHeight() = 100L
        override suspend fun feeRate(targetBlocks: Int): Double? = null
        override fun close() {}
    }

    private fun script(account: HDKey, chain: Long, index: Long, type: ScriptType) =
        Scripts.outputScript(account.deriveChild(chain).deriveChild(index).pubKey, type).toHex()

    /** receive/0 gets 50,000 in "fund"; "spend" spends it, paying 30,000 away and 20,000 to change/0. */
    private fun fundAndSpend(backend: FakeBackend, account: HDKey, type: ScriptType, withPrevouts: Boolean) {
        val receive0 = script(account, 0, 0, type)
        val change0 = script(account, 1, 0, type)
        val elsewhere = "0014" + "ee".repeat(20)
        backend.txs["fund"] = TxDetail("fund", listOf(TxIn(null, null, null)), listOf(TxOut(receive0, 50_000)), 0, 1_000, 2)
        val spentOut = if(withPrevouts) TxOut(receive0, 50_000) else null
        backend.txs["spend"] = TxDetail("spend", listOf(TxIn("fund", 0, spentOut)),
            listOf(TxOut(elsewhere, 30_000), TxOut(change0, 20_000)), 0, 2_000, 1)
        backend.histories[receive0] = listOf(HistoryEntry("fund", 10), HistoryEntry("spend", 11))
        backend.histories[change0] = listOf(HistoryEntry("spend", 11))
        backend.balances[change0] = Balance(20_000, 0)
    }

    @Test fun electrumStyleDeltasFetchPrevTxs(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = FakeBackend()
        fundAndSpend(backend, account, ScriptType.P2WPKH, withPrevouts = false)
        val snap = WalletScanner(backend).sync(account)
        assertEquals(listOf("spend", "fund"), snap.history.map { it.txid })
        assertEquals(listOf(-30_000L, 50_000L), snap.history.map { it.delta })
        assertEquals(Balance(20_000, 0), snap.balance)
        assertTrue("fund" in backend.txRequests)
    }

    /**
     * A block lands while the wallet's addresses are read one by one: the server answers the spent
     * address from its stale mempool and the change address from the new block. The balance must
     * still be what the wallet's transactions add up to (seen live on Litecoin testnet 2026-11-08:
     * 0.0012 confirmed, 0.00101704 sent, shown as -0.00101704 until a refresh).
     */
    @Test fun balanceComesFromTheTransactionsNotPerAddressServerBalances(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = FakeBackend()
        val receive0 = script(account, 0, 0, ScriptType.P2WPKH)
        val change0 = script(account, 1, 0, ScriptType.P2WPKH)
        val elsewhere = "0014" + "ee".repeat(20)
        backend.txs["fund"] = TxDetail("fund", listOf(TxIn(null, null, null)), listOf(TxOut(receive0, 120_000)), 10, 1_000, 2)
        backend.txs["spend"] = TxDetail("spend", listOf(TxIn("fund", 0, null)),
            listOf(TxOut(elsewhere, 100_000), TxOut(change0, 18_296)), 11, 2_000, 1)
        backend.histories[receive0] = listOf(HistoryEntry("fund", 10), HistoryEntry("spend", 0)) // stale mempool view
        backend.histories[change0] = listOf(HistoryEntry("spend", 11))                           // the new block
        backend.balances[receive0] = Balance(0, -120_000)
        backend.balances[change0] = Balance(18_296, 0)
        val snap = WalletScanner(backend).sync(account)
        assertEquals(Balance(18_296, 0), snap.balance)
        assertEquals(listOf(11, 10), snap.history.map { it.height }) // confirmed wherever any address saw it mined
    }

    /** receive/0 gets 50,000 in "fund"; "move" spends it to receive/1 (30,000) and change/0 (19,000), the rest being the fee. */
    private fun fundAndMove(backend: FakeBackend, account: HDKey, withPrevouts: Boolean, extraOutput: TxOut? = null, extraInput: TxIn? = null) {
        val type = ScriptType.P2WPKH
        val receive0 = script(account, 0, 0, type)
        val receive1 = script(account, 0, 1, type)
        val change0 = script(account, 1, 0, type)
        backend.txs["fund"] = TxDetail("fund", listOf(TxIn(null, null, null)), listOf(TxOut(receive0, 50_000)), 10, 1_000, 2)
        backend.txs["move"] = TxDetail("move", listOfNotNull(TxIn("fund", 0, if(withPrevouts) TxOut(receive0, 50_000) else null), extraInput),
            listOfNotNull(TxOut(receive1, 30_000), TxOut(change0, 19_000), extraOutput), 11, 2_000, 1)
        backend.histories[receive0] = listOf(HistoryEntry("fund", 10), HistoryEntry("move", 11))
        backend.histories[receive1] = listOf(HistoryEntry("move", 11))
        backend.histories[change0] = listOf(HistoryEntry("move", 11))
    }

    /** A payment to the wallet's own address is a transfer: the list can say what moved, and the delta is the fee alone. */
    @Test fun aPaymentToTheWalletsOwnAddressIsATransfer(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        for(withPrevouts in listOf(false, true)) {
            val backend = FakeBackend()
            fundAndMove(backend, account, withPrevouts)
            val move = WalletScanner(backend).sync(account).history.first { it.txid == "move" }
            assertEquals(-1_000L, move.delta)
            assertEquals(30_000L, move.movedToSelf, "the amount paid to the receive address, not the change")
        }
    }

    @Test fun onlyATransactionThatIsAllTheWalletsOwnIsATransfer(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val elsewhere = "0014" + "ee".repeat(20)
        //an ordinary receive and an ordinary payment
        val plain = FakeBackend()
        fundAndSpend(plain, account, ScriptType.P2WPKH, withPrevouts = true)
        assertEquals(listOf<Long?>(null, null), WalletScanner(plain).sync(account).history.map { it.movedToSelf })
        //an output to someone else
        val paysOut = FakeBackend()
        fundAndMove(paysOut, account, withPrevouts = true, extraOutput = TxOut(elsewhere, 500))
        assertEquals(null, WalletScanner(paysOut).sync(account).history.first { it.txid == "move" }.movedToSelf)
        //an input that is someone else's coin
        val sharedInput = FakeBackend()
        fundAndMove(sharedInput, account, withPrevouts = true, extraInput = TxIn("other", 0, TxOut(elsewhere, 700)))
        assertEquals(null, WalletScanner(sharedInput).sync(account).history.first { it.txid == "move" }.movedToSelf)
    }

    /** Coins swept to the wallet's own change address: nothing went to a receive address, so the whole of it moved. */
    @Test fun aTransferPaidOnlyToChangeAddressesMovedAllOfIt(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = FakeBackend()
        val receive0 = script(account, 0, 0, ScriptType.P2WPKH)
        val change0 = script(account, 1, 0, ScriptType.P2WPKH)
        backend.txs["fund"] = TxDetail("fund", listOf(TxIn(null, null, null)), listOf(TxOut(receive0, 50_000)), 10, 1_000, 2)
        backend.txs["sweep"] = TxDetail("sweep", listOf(TxIn("fund", 0, TxOut(receive0, 50_000))), listOf(TxOut(change0, 49_500)), 11, 2_000, 1)
        backend.histories[receive0] = listOf(HistoryEntry("fund", 10), HistoryEntry("sweep", 11))
        backend.histories[change0] = listOf(HistoryEntry("sweep", 11))
        assertEquals(49_500L, WalletScanner(backend).sync(account).history.first { it.txid == "sweep" }.movedToSelf)
    }

    /** An address whose history the server cut short: its transactions are not all known, so the server's balances stand. */
    @Test fun truncatedHistoryFallsBackToServerBalances(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = object : ChainBackend by FakeBackend() {
            val inner = FakeBackend()
            override suspend fun balance(script: ByteArray) = inner.balance(script)
            override suspend fun history(script: ByteArray) = inner.history(script)
            override suspend fun transaction(txid: String) = inner.transaction(txid)
            override fun historyTruncated(script: ByteArray) = script.toHex() == script(account, 0, 0, ScriptType.P2WPKH)
        }
        fundAndSpend(backend.inner, account, ScriptType.P2WPKH, withPrevouts = true)
        backend.inner.balances[script(account, 0, 0, ScriptType.P2WPKH)] = Balance(5_000_000, 0) // older coins the history did not reach
        val snap = WalletScanner(backend).sync(account)
        assertEquals(Balance(5_020_000, 0), snap.balance)
    }

    @Test fun esploraStyleDeltasUsePrevouts(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = FakeBackend()
        fundAndSpend(backend, account, ScriptType.P2WPKH, withPrevouts = true)
        val snap = WalletScanner(backend).sync(account)
        assertEquals(listOf(-30_000L, 50_000L), snap.history.map { it.delta })
        assertEquals(1, backend.txRequests.count { it == "fund" }) // fetched once as history, never as a prev tx
    }

    @Test fun aSyncTellsWhatSpentTheCoinsItIsAskedFor(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        for(withPrevouts in listOf(false, true)) {
            val backend = FakeBackend()
            fundAndSpend(backend, account, ScriptType.P2WPKH, withPrevouts)
            val spend = WalletScanner(backend).sync(account, spendsOf = setOf("FUND:0", "other:1")).spends.single()
            assertEquals(WalletSpend("spend", 11, listOf("fund:0"), backend.txs.getValue("spend").outputs, backend.txs.getValue("spend").confirmations), spend)
            assertEquals(emptyList(), WalletScanner(backend).sync(account).spends, "not asked for")
        }
    }

    @Test fun p2pkhWalletScansLegacyScripts(): Unit = runBlocking {
        val account = master.derivePath("m/44'/3'/0'")
        val backend = FakeBackend()
        backend.balances[script(account, 0, 0, ScriptType.P2PKH)] = Balance(7_000_000, 0)
        backend.histories[script(account, 0, 0, ScriptType.P2PKH)] = listOf(HistoryEntry("fund", 10))
        assertEquals(Balance(7_000_000, 0), WalletScanner(backend, ScriptType.P2PKH).balance(account))
        assertEquals(Balance(0, 0), WalletScanner(backend, ScriptType.P2WPKH).balance(account))
    }

    @Test fun esploraStyleUnconfirmedTxCountsAsUnconfirmed(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = FakeBackend()
        val receive1 = script(account, 0, 1, ScriptType.P2WPKH)
        fundAndSpend(backend, account, ScriptType.P2WPKH, withPrevouts = true)
        backend.txs["incoming"] = TxDetail("incoming", listOf(TxIn("ff".repeat(32), 0, TxOut("0014" + "dd".repeat(20), 9_000))),
            listOf(TxOut(receive1, 8_000)), 0, null, 0)
        backend.histories[receive1] = listOf(HistoryEntry("incoming", 0))
        backend.balances[receive1] = Balance(0, 8_000)
        val snap = WalletScanner(backend).sync(account)
        assertEquals("incoming", snap.history.first().txid)
        assertEquals(Balance(20_000, 8_000), snap.balance)
    }

    @Test fun syncReportsProgressPerAddress(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val progress = ArrayList<Int>()
        WalletScanner(FakeBackend()).sync(account, onProgress = { progress += it })
        assertEquals((1..40).toList(), progress)
    }

    @Test fun utxosMarkYoungCoinbasesOnly(): Unit = runBlocking {
        val account = master.derivePath("m/44'/1'/0'")
        val backend = FakeBackend()
        val receive0 = script(account, 0, 0, ScriptType.P2PKH)
        backend.utxos[receive0] = listOf(Utxo("mined", 0, 95, 5_000), Utxo("paid", 0, 96, 7_000), Utxo("oldmined", 0, 10, 9_000))
        backend.txs["mined"] = TxDetail("mined", listOf(TxIn(null, null, null)), listOf(TxOut(receive0, 5_000)), 0, 1_000, 6)
        backend.txs["paid"] = TxDetail("paid", listOf(TxIn("x".repeat(64), 0, null)), listOf(TxOut(receive0, 7_000)), 0, 1_000, 5)
        backend.histories[receive0] = listOf(HistoryEntry("mined", 95), HistoryEntry("paid", 96), HistoryEntry("oldmined", 10))
        val scan = WalletScanner(backend, ScriptType.P2PKH).utxos(account, checkCoinbaseAbove = 50)
        assertEquals(mapOf("mined" to true, "paid" to false, "oldmined" to false), scan.utxos.associate { it.utxo.txHash to it.coinbase })
        assertTrue("oldmined" !in backend.txRequests) // too deep to be immature: never looked up
    }

    /** An address used at [index] on [chain], paid [value] by its own transaction. */
    private fun used(backend: FakeBackend, account: HDKey, chain: Long, index: Long, value: Long) {
        val script = script(account, chain, index, ScriptType.P2WPKH)
        val txid = "tx-$chain-$index"
        backend.txs[txid] = TxDetail(txid, listOf(TxIn("ff".repeat(32), 0, TxOut("0014" + "dd".repeat(20), value + 1_000))),
            listOf(TxOut(script, value)), 0, 1_000, 3)
        backend.histories[script] = listOf(HistoryEntry(txid, 50))
        backend.balances[script] = Balance(value, 0)
        backend.utxos[script] = listOf(Utxo(txid, 0, 50, value))
    }

    /** Like desktop, the scan runs on until 20 unused addresses follow the last used one, so no fixed count of addresses. */
    @Test fun syncFindsAddressesPastTheFirstTwenty(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = FakeBackend()
        used(backend, account, 0, 15, 1_000)
        used(backend, account, 0, 34, 2_000)
        val snap = WalletScanner(backend).sync(account)
        assertEquals(Balance(3_000, 0), snap.balance)
        assertEquals(setOf("tx-0-15", "tx-0-34"), snap.history.map { it.txid }.toSet())
        assertEquals(35, snap.firstUnusedReceiveIndex)
    }

    /** Twenty unused addresses in a row end the walk: one used just past them is not reached, as on desktop. */
    @Test fun syncStopsAfterTwentyUnusedInARow(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = FakeBackend()
        used(backend, account, 0, 5, 1_000)
        used(backend, account, 0, 26, 2_000)
        assertEquals(Balance(1_000, 0), WalletScanner(backend).sync(account).balance)
    }

    /** Addresses handed out on the Receive screen stay watched: the walk runs 20 past them even when they are unused. */
    @Test fun syncWatchesHandedOutReceiveAddresses(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = FakeBackend()
        used(backend, account, 0, 55, 4_000)
        val snap = WalletScanner(backend).sync(account, watchReceiveTo = 40)
        assertEquals(Balance(4_000, 0), snap.balance)
        assertEquals(56, snap.firstUnusedReceiveIndex)
    }

    /** The next fresh address follows the highest used one (desktop's fresh node), not a gap below it. */
    @Test fun freshReceiveFollowsTheHighestUsed(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = FakeBackend()
        used(backend, account, 0, 0, 1_000)
        used(backend, account, 0, 2, 1_000)
        assertEquals(3, WalletScanner(backend).sync(account).firstUnusedReceiveIndex)
    }

    @Test fun utxosAndChangePastTheFirstTwenty(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = FakeBackend()
        used(backend, account, 0, 12, 1_000)
        used(backend, account, 0, 30, 5_000)
        used(backend, account, 1, 4, 2_000)
        used(backend, account, 1, 22, 6_000)
        val scan = WalletScanner(backend).utxos(account)
        assertEquals(setOf("tx-0-12" to 12, "tx-0-30" to 30, "tx-1-4" to 4, "tx-1-22" to 22),
            scan.utxos.map { it.utxo.txHash to it.index }.toSet())
        assertEquals(23, scan.nextChangeIndex)
    }

    /** Like sync, a coin on a handed-out receive address past the gap is listed when the walk covers the shown ones. */
    @Test fun utxosOnShownReceiveAddressesPastTheGap(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = FakeBackend()
        used(backend, account, 0, 25, 1_000)
        assertTrue(WalletScanner(backend).utxos(account).utxos.isEmpty())
        val scan = WalletScanner(backend).utxos(account, watchReceiveTo = 26)
        assertEquals(listOf("tx-0-25" to 25), scan.utxos.map { it.utxo.txHash to it.index })
    }

    @Test fun balancePastTheFirstTwenty(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = FakeBackend()
        used(backend, account, 0, 10, 1_000)
        used(backend, account, 0, 25, 7_000)
        assertEquals(Balance(8_000, 0), WalletScanner(backend).balance(account))
    }

    /** The sync says which addresses it found used, so Send can ask for coins on those alone (see the next test). */
    @Test fun syncRecordsTheUsedAddresses(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = FakeBackend()
        fundAndMove(backend, account, withPrevouts = true)
        assertEquals(UsedAddresses(receive = listOf(0, 1), change = listOf(0)), WalletScanner(backend).sync(account).used)
    }

    /**
     * Send after a fresh sync: only the used addresses and the receive addresses handed out are asked for coins, and no
     * address history is walked again (on peppool.space, 15 requests a minute, the full walk took minutes).
     */
    @Test fun utxosAtTheUsedAddressesAskNothingElse(): Unit = runBlocking {
        val account = master.derivePath("m/84'/2'/0'")
        val backend = FakeBackend()
        val type = ScriptType.P2WPKH
        backend.utxos[script(account, 0, 2, type)] = listOf(Utxo("a", 0, 50, 30_000))
        backend.utxos[script(account, 0, 3, type)] = listOf(Utxo("b", 1, 60, 7_000))  // handed out, paid since the sync
        backend.utxos[script(account, 1, 4, type)] = listOf(Utxo("c", 0, 90, 12_000)) // young: checked for a coinbase
        backend.txs["c"] = TxDetail("c", listOf(TxIn(null, null, null)), listOf(TxOut(script(account, 1, 4, type), 12_000)), 0, 1_000, 11)
        val scan = WalletScanner(backend, type).utxosAt(account, UsedAddresses(receive = listOf(0, 2), change = listOf(1, 4)),
            checkCoinbaseAbove = 80, watchReceiveTo = 4)
        assertEquals(emptyList(), backend.historyRequests, "no history walk")
        assertEquals(listOf(script(account, 0, 0, type), script(account, 0, 1, type), script(account, 0, 2, type), script(account, 0, 3, type),
            script(account, 1, 1, type), script(account, 1, 4, type)), backend.unspentRequests)
        assertEquals(listOf("a" to 0, "b" to 0, "c" to 1), scan.utxos.map { it.utxo.txHash to it.chain })
        assertEquals(listOf(2, 3, 4), scan.utxos.map { it.index })
        assertEquals(listOf(false, false, true), scan.utxos.map { it.coinbase })
        assertEquals(5, scan.nextChangeIndex, "after the highest used change address")
        assertEquals(listOf("c"), backend.txRequests, "only the young coin is looked up")
    }
}
