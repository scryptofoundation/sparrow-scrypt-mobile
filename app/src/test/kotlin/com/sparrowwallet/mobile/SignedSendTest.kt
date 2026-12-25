package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.Addresses
import com.sparrowwallet.mobile.crypto.Bip39
import com.sparrowwallet.mobile.crypto.BuiltTx
import com.sparrowwallet.mobile.crypto.ChainParams
import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.crypto.HDKey
import com.sparrowwallet.mobile.crypto.Network
import com.sparrowwallet.mobile.crypto.ScriptType
import com.sparrowwallet.mobile.crypto.Scripts
import com.sparrowwallet.mobile.crypto.SpendableInput
import com.sparrowwallet.mobile.crypto.Tx
import com.sparrowwallet.mobile.crypto.TxBuilder
import com.sparrowwallet.mobile.crypto.TxInput
import com.sparrowwallet.mobile.crypto.TxOutput
import com.sparrowwallet.mobile.crypto.toHex
import com.sparrowwallet.mobile.electrum.Balance
import com.sparrowwallet.mobile.electrum.ChainBackend
import com.sparrowwallet.mobile.electrum.ElectrumBackend
import com.sparrowwallet.mobile.electrum.ElectrumClient
import com.sparrowwallet.mobile.electrum.ElectrumProtocol
import com.sparrowwallet.mobile.electrum.EsploraBackend
import com.sparrowwallet.mobile.electrum.HistoryEntry
import com.sparrowwallet.mobile.electrum.RateLimitedException
import com.sparrowwallet.mobile.electrum.TxDetail
import com.sparrowwallet.mobile.electrum.Utxo
import com.sparrowwallet.mobile.electrum.WalletScanner
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/** Each chosen coin is compared with the transaction that made it (output number, amount and script) before signing. */
class SignedSendTest {
    private val differs = "Nothing was sent. Your server's answers about a coin of this wallet do not fit together. " +
        "Do not send with this server. Choose another one in the settings, best one of your own, then try again."
    private val unread = "Nothing was sent. The app could not check the coins of this payment, because the server gave no usable answer. " +
        "Try again later, or choose another server."

    private val master = HDKey.fromSeed(Bip39.seed(
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", ""))
    private val account = master.derivePath("m/44'/3'/0'")

    /** A wallet of one script type on a coin that has it, with amounts that suit the coin's fees. */
    private inner class Wallet(val type: ScriptType, val params: ChainParams, val rate: Long, val unit: Long) {
        fun key(index: Long): HDKey = account.deriveChild(0).deriveChild(index)
        fun script(index: Long): ByteArray = Scripts.outputScript(key(index).pubKey, type)
        val change: ByteArray = Scripts.outputScript(account.deriveChild(1).deriveChild(0).pubKey, type)
        val dest: ByteArray = Scripts.outputScript(master.derivePath("m/44'/3'/1'/0/0").pubKey, type)

        /** The transaction that made a coin: [value] to the address at [index] is its output 1, a payment elsewhere its output 0. */
        fun earlier(index: Long, value: Long): Tx =
            Tx(2, listOf(TxInput("ab".repeat(32), index)), listOf(TxOutput(3 * unit, dest), TxOutput(value, script(index))))

        /** The coin of [made] as a server lists it. */
        fun listed(made: Tx, index: Long, value: Long, vout: Long = 1): SpendableInput =
            SpendableInput(made.txid(), vout, value, key(index), type)
    }

    private val legacy = Wallet(ScriptType.P2PKH, ChainParams.of(Coin.DOGECOIN, Network.MAINNET), 50_600, 100_000_000)
    private val lucky = Wallet(ScriptType.P2PKH, ChainParams.of(Coin.LUCKYCOIN, Network.MAINNET), 50_600, 100_000_000)
    private val segwit = Wallet(ScriptType.P2WPKH, ChainParams.of(Coin.LITECOIN, Network.MAINNET), 10, 1_000_000)
    private val nested = Wallet(ScriptType.P2SH_P2WPKH, ChainParams.of(Coin.LITECOIN, Network.MAINNET), 10, 1_000_000)
    private val taproot = Wallet(ScriptType.P2TR, ChainParams.of(Coin.LITECOIN, Network.MAINNET), 10, 1_000_000)
    private val wallets = listOf(legacy, lucky, segwit, nested, taproot)

    /** A server that gives the transactions it holds, or [failure]; nothing else of it is asked. */
    private class Server(made: List<Tx>, private val failure: Exception? = null) : ChainBackend {
        val held = made.associate { it.txid() to it.serialize() }.toMutableMap()
        val asked = ArrayList<String>()
        override suspend fun rawTransaction(txid: String): ByteArray {
            asked.add(txid)
            failure?.let { throw it }
            return held[txid] ?: throw IOException("No such transaction")
        }
        override suspend fun connect() {}
        override suspend fun balance(script: ByteArray): Balance = throw UnsupportedOperationException()
        override suspend fun history(script: ByteArray): List<HistoryEntry> = throw UnsupportedOperationException()
        override suspend fun unspent(script: ByteArray): List<Utxo> = throw UnsupportedOperationException()
        override suspend fun transaction(txid: String): TxDetail = throw UnsupportedOperationException()
        override suspend fun broadcast(txHex: String): String = throw UnsupportedOperationException()
        override suspend fun tipHeight(): Long = throw UnsupportedOperationException()
        override suspend fun feeRate(targetBlocks: Int): Double? = throw UnsupportedOperationException()
        override fun close() {}
    }

    private fun send(wallet: Wallet, server: ChainBackend, coins: List<SpendableInput>, amount: Long, sendMax: Boolean = false,
                     known: MutableMap<String, ByteArray> = HashMap()): BuiltTx = runBlocking {
        signedSend({ block -> block(server) }, known, coins, wallet.dest, amount, wallet.rate, wallet.change, sendMax, wallet.params, chainTip = 200)
    }

    /** [send] must be refused with [words]. */
    private fun refused(words: String, send: () -> BuiltTx) {
        try {
            send()
        } catch(e: Exception) {
            assertEquals(words, PreviewFailure.sentence(e))
            return
        }
        fail("Not refused; expected: $words")
    }

    @Test
    fun aLegacyCoinListedWithAnotherAmountIsRefused() {
        for(wallet in listOf(legacy, lucky)) {
            val made = wallet.earlier(0, 1_000 * wallet.unit)
            refused(differs) { send(wallet, Server(listOf(made)), listOf(wallet.listed(made, 0, 10 * wallet.unit)), 5 * wallet.unit) }
        }
    }

    @Test
    fun aSegwitCoinListedWithAnotherAmountIsRefused() {
        for(wallet in listOf(segwit, nested, taproot)) {
            val made = wallet.earlier(0, 1_000 * wallet.unit)
            refused(differs) { send(wallet, Server(listOf(made)), listOf(wallet.listed(made, 0, 10 * wallet.unit)), 5 * wallet.unit) }
        }
    }

    /** A coin whose transaction carries Litecoin's MWEB flag and extension, which are not part of its txid. */
    @Test
    fun aCoinOfATransactionWithTheMwebFlagIsComparedToo() {
        val made = segwit.earlier(0, 10 * segwit.unit).also { it.mwebExtension = byteArrayOf(0) }
        val coins = listOf(segwit.listed(made, 0, 10 * segwit.unit))
        assertEquals(TxBuilder.build(coins, segwit.dest, 5 * segwit.unit, segwit.rate, segwit.change, false, segwit.params, true, 200).hex(),
            send(segwit, Server(listOf(made)), coins, 5 * segwit.unit).hex())
        refused(differs) { send(segwit, Server(listOf(made)), listOf(segwit.listed(made, 0, 11 * segwit.unit)), 5 * segwit.unit) }
    }

    /** Coins listed as they are: the same transaction as ever, and the fee shown is what the coins hold less what is paid. */
    @Test
    fun coinsListedAsTheyAreAreSent() {
        for(wallet in wallets) {
            for(sendMax in listOf(false, true)) {
                val values = listOf(10 * wallet.unit, 20 * wallet.unit)
                val made = values.mapIndexed { i, value -> wallet.earlier(i.toLong(), value) }
                val coins = made.mapIndexed { i, tx -> wallet.listed(tx, i.toLong(), values[i]) }
                val amount = if(sendMax) 0L else 25 * wallet.unit
                val built = send(wallet, Server(made), coins, amount, sendMax)
                assertEquals(values.sum() - built.tx.outputs.sumOf { it.value }, built.fee)
                assertEquals(built.tx.outputs[0].value, built.amount)
                assertEquals(if(sendMax) 1 else 2, built.tx.outputs.size)
                val asEver = TxBuilder.build(coins, wallet.dest, amount, wallet.rate, wallet.change, sendMax, wallet.params, keepOrder = true, chainTip = 200)
                assertEquals(asEver.hex(), built.hex())
            }
        }
    }

    @Test
    fun aCoinWhoseTransactionCannotBeReadIsRefused() {
        for(wallet in wallets) {
            val made = wallet.earlier(0, 10 * wallet.unit)
            val coins = listOf(wallet.listed(made, 0, 10 * wallet.unit))
            refused(unread) { send(wallet, Server(emptyList()), coins, 5 * wallet.unit) }
            refused(unread) { send(wallet, Server(listOf(made), java.net.SocketTimeoutException("slow")), coins, 5 * wallet.unit) }
            //another transaction than the one asked for is no answer
            val other = Server(emptyList()).also { it.held[made.txid()] = wallet.earlier(1, 10 * wallet.unit).serialize() }
            refused(unread) { send(wallet, other, coins, 5 * wallet.unit) }
        }
    }

    /** A server that asks to wait keeps its own sentence. */
    @Test
    fun aRateLimitKeepsItsOwnSentence() {
        val made = legacy.earlier(0, 10 * legacy.unit)
        refused(PreviewFailure.BUSY.sentence) {
            send(legacy, Server(listOf(made), RateLimitedException("wait")), listOf(legacy.listed(made, 0, 10 * legacy.unit)), 5 * legacy.unit)
        }
    }

    @Test
    fun aCoinListedWithAnotherOutputNumberOrScriptIsRefused() {
        for(wallet in wallets) {
            val made = wallet.earlier(0, 3 * wallet.unit)
            //output 0 holds the same amount but pays elsewhere; there is no output 2
            for(vout in listOf(0L, 2L, -1L)) {
                refused(differs) { send(wallet, Server(listOf(made)), listOf(wallet.listed(made, 0, 3 * wallet.unit, vout)), wallet.unit) }
            }
            //the right output, listed at another address of the wallet
            refused(differs) { send(wallet, Server(listOf(made)), listOf(wallet.listed(made, 1, 3 * wallet.unit)), wallet.unit) }
        }
    }

    @Test
    fun oneDifferingCoinRefusesASendOfAllCoins() {
        for(wallet in wallets) {
            val made = listOf(wallet.earlier(0, 10 * wallet.unit), wallet.earlier(1, 1_000 * wallet.unit))
            val coins = listOf(wallet.listed(made[0], 0, 10 * wallet.unit), wallet.listed(made[1], 1, 20 * wallet.unit))
            refused(differs) { send(wallet, Server(made), coins, 0, sendMax = true) }
        }
    }

    /** A payment another device signs carries each coin's transaction, and is built only of coins that are what it says. */
    @Test
    fun anUnsignedPaymentCarriesItsCoinsTransactions() {
        for(wallet in wallets) {
            fun unsigned(coins: List<SpendableInput>, server: Server) = runBlocking {
                unsignedSend({ block -> block(server) }, HashMap(), coins, wallet.dest, 25 * wallet.unit, wallet.rate, wallet.change, false, wallet.params)
            }
            val made = listOf(wallet.earlier(0, 10 * wallet.unit), wallet.earlier(1, 20 * wallet.unit))
            val coins = listOf(wallet.listed(made[0], 0, 10 * wallet.unit), wallet.listed(made[1], 1, 20 * wallet.unit))
            val built = unsigned(coins, Server(made))
            assertEquals(made.map { it.serialize().toHex() }, built.inputs.map { it.prevTx?.toHex() })
            assertTrue(built.tx.inputs.all { it.scriptSig.isEmpty() && it.witness.isEmpty() })
            val differing = listOf(coins[0], wallet.listed(made[1], 1, 21 * wallet.unit))
            assertEquals(differs, PreviewFailure.sentence(assertFailsWith<Exception> { unsigned(differing, Server(made)) }))
            assertEquals(unread, PreviewFailure.sentence(assertFailsWith<Exception> { unsigned(coins, Server(emptyList())) }))
        }
    }

    /** Only the chosen coins are looked up, each transaction once, and what was read is not asked for again. */
    @Test
    fun transactionsReadAreKeptForTheNextTry() {
        val made = (0L..2L).map { legacy.earlier(it, 10 * legacy.unit) }
        val coins = made.mapIndexed { i, tx -> legacy.listed(tx, i.toLong(), 10 * legacy.unit) }
        val server = Server(made).also { it.held.remove(made[1].txid()) }
        val known = HashMap<String, ByteArray>()
        refused(unread) { send(legacy, server, coins, 15 * legacy.unit, known = known) }
        server.held[made[1].txid()] = made[1].serialize()
        send(legacy, server, coins, 15 * legacy.unit, known = known)
        send(legacy, server, coins, 15 * legacy.unit, known = known)
        assertEquals(listOf(made[0], made[1], made[1]).map { it.txid() }, server.asked)
    }

    /** From the listing to the signed transaction with the real clients, against a small server on this machine. */
    @Test
    fun theElectrumClientsCoinsAreCompared() = throughClient(legacy, ::electrum)

    @Test
    fun theEsploraClientsCoinsAreCompared() = throughClient(lucky, ::esplora)

    /** Sends 5 of a coin of 1,000: listed as it is, listed as 10, and with its transaction not given. */
    private fun throughClient(wallet: Wallet, client: (Wallet, Tx, Long, Boolean) -> BuiltTx) {
        val made = wallet.earlier(0, 1_000 * wallet.unit)
        assertEquals(wallet.dest.toHex(), client(wallet, made, 1_000 * wallet.unit, true).tx.outputs[0].script.toHex())
        refused(differs) { client(wallet, made, 10 * wallet.unit, true) }
        refused(unread) { client(wallet, made, 1_000 * wallet.unit, false) }
    }

    /** Lists the wallet's coins on [backend] as the app does, and sends 5 of them. */
    private suspend fun listAndSend(wallet: Wallet, backend: ChainBackend): BuiltTx {
        backend.connect()
        try {
            val scan = WalletScanner(backend, wallet.type).utxos(account)
            val (tiers, change) = spendables(scan, tip = 200, account = account, scriptType = wallet.type, minConfirmations = 6) { CoinState.CLEAN }
            return signedSend({ block -> block(backend) }, HashMap(), tiers.candidates(includeHeld = false, sendMax = false), wallet.dest,
                5 * wallet.unit, wallet.rate, change, false, wallet.params, chainTip = 200)
        } finally {
            backend.close()
        }
    }

    /** Through an Electrum server that lists the coin of [made] as [value], and gives its transaction when [gives]. */
    private fun electrum(wallet: Wallet, made: Tx, value: Long, gives: Boolean): BuiltTx = runBlocking {
        val hash = ElectrumProtocol.scriptHash(wallet.script(0))
        ServerSocket(0).use { server ->
            answering(server) { method, params ->
                when(method) {
                    "server.version" -> "[\"ElectrumX 1.16.0\",\"1.4\"]"
                    "blockchain.scripthash.get_history" -> if(hash in params) "[{\"tx_hash\":\"${made.txid()}\",\"height\":100}]" else "[]"
                    "blockchain.scripthash.listunspent" ->
                        if(hash in params) "[{\"tx_hash\":\"${made.txid()}\",\"tx_pos\":1,\"height\":100,\"value\":$value}]" else "[]"
                    "blockchain.transaction.get" -> if(gives) "\"${made.serialize().toHex()}\"" else null
                    else -> null
                }
            }
            listAndSend(wallet, ElectrumBackend(ElectrumClient("127.0.0.1", server.localPort, useTls = false)))
        }
    }

    /** As [electrum], through an Esplora server. */
    private fun esplora(wallet: Wallet, made: Tx, value: Long, gives: Boolean): BuiltTx = runBlocking {
        val address = Addresses.fromScript(wallet.script(0), wallet.params)!!
        val status = "\"status\":{\"confirmed\":true,\"block_height\":100}"
        ServerSocket(0).use { server ->
            serving(server) { path ->
                when {
                    path == "/blocks/tip/height" -> "200"
                    path == "/address/$address/txs" -> "[{\"txid\":\"${made.txid()}\",$status}]"
                    path == "/address/$address/utxo" -> "[{\"txid\":\"${made.txid()}\",\"vout\":1,\"value\":$value,$status}]"
                    path.startsWith("/address/") -> "[]"
                    path == "/tx/${made.txid()}/hex" && gives -> made.serialize().toHex()
                    else -> null
                }
            }
            listAndSend(wallet, EsploraBackend("http://127.0.0.1:${server.localPort}", wallet.params))
        }
    }

    /** Answers each GET with the body [answer] gives, or with 404 for null, until the server is closed. */
    private fun serving(server: ServerSocket, answer: (path: String) -> String?) = thread(isDaemon = true) {
        while(true) {
            val peer: Socket = try {
                server.accept()
            } catch(e: IOException) {
                return@thread
            }
            runCatching {
                peer.use {
                    val reader = it.getInputStream().bufferedReader()
                    val out = it.getOutputStream()
                    while(true) {
                        val request = reader.readLine() ?: break
                        while(!reader.readLine().isNullOrEmpty()) {
                            //the headers say nothing this server needs
                        }
                        val body = answer(request.split(" ")[1])
                        val bytes = (body ?: "not found").encodeToByteArray()
                        out.write("HTTP/1.1 ${if(body != null) "200 OK" else "404 Not Found"}\r\nContent-Length: ${bytes.size}\r\n\r\n".encodeToByteArray() + bytes)
                        out.flush()
                    }
                }
            }
        }
    }

    /** Answers each request of one connection with the JSON [answer] gives, or with an error for null. */
    private fun answering(server: ServerSocket, answer: (method: String, params: String) -> String?) = thread(isDaemon = true) {
        server.accept().use { peer ->
            val reader = peer.getInputStream().bufferedReader()
            val writer = peer.getOutputStream().bufferedWriter()
            while(true) {
                val line = reader.readLine() ?: break
                val id = Regex("\"id\"\\s*:\\s*(\\d+)").find(line)!!.groupValues[1]
                val method = Regex("\"method\"\\s*:\\s*\"([^\"]+)\"").find(line)!!.groupValues[1]
                val params = Regex("\"params\"\\s*:\\s*(\\[.*])").find(line)?.groupValues?.get(1) ?: "[]"
                val result = answer(method, params)
                writer.write(if(result != null) "{\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":$result}\n"
                             else "{\"jsonrpc\":\"2.0\",\"id\":$id,\"error\":{\"code\":1,\"message\":\"none\"}}\n")
                writer.flush()
            }
        }
    }

    /** The step that signs without the comparison is for tests: nothing of the app calls it. */
    @Test
    fun theAppSignsOnlyComparedCoins() {
        val sources = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue(sources.size > 20, "the app's sources are read from ${File("src/main/kotlin").absolutePath}")
        val unproven = Regex("TxBuilder\\s*\\.\\s*build\\s*\\(|InputSigner")
        assertEquals(emptyList(), sources.filter { unproven.containsMatchIn(it.readText()) }.map { it.name })
    }

    /** Nor does it build a payment for another device but through [unsignedSend]. */
    @Test
    fun theAppBuildsUnsignedPaymentsOnlyOfComparedCoins() {
        val sources = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.toList()
        assertEquals(listOf("SignedSend.kt"), sources.filter { "buildUnsigned" in it.readText() }.map { it.name })
    }
}
