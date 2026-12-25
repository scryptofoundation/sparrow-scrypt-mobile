package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.AirGappedException
import com.sparrowwallet.mobile.electrum.Balance
import com.sparrowwallet.mobile.electrum.BroadcastRefusedException
import com.sparrowwallet.mobile.electrum.ChainBackend
import com.sparrowwallet.mobile.electrum.ElectrumRpcException
import com.sparrowwallet.mobile.electrum.HistoryEntry
import com.sparrowwallet.mobile.electrum.RateLimitedException
import com.sparrowwallet.mobile.electrum.TxDetail
import com.sparrowwallet.mobile.electrum.Utxo
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the ordinary Send says when a broadcast fails: one of its own sentences, chosen by the kind of failure. */
class BroadcastFailureTest {
    /** Notes payments in memory only; [had]: this one was noted before. */
    private class Notes(var had: Boolean = false) : SendRecord {
        override suspend fun begin() = had.also { had = true }
        override suspend fun end() { had = false }
    }

    /** Text only a server could have written; none of it may reach a screen. */
    private val serverText = "sendrawtransaction RPC error: {\"code\":-26,\"message\":\"<b>call 555-0100</b> https://evil.example/claim\"}"

    private fun electrum(said: String) = ElectrumRpcException("Electrum error: {\"code\":1,\"message\":\"$said\"}", 1, said)

    private fun failed(asked: Boolean = true, failure: () -> Throwable): BroadcastFailedException = assertFailsWith<BroadcastFailedException> {
        runBlocking { fixedBroadcastFailure<String> { reached -> if(asked) reached(); throw failure() } }
    }

    @Test
    fun everySentenceIsFixedPlainAndItsOwn() {
        val sentences = BroadcastFailure.entries.map { it.sentence }
        assertEquals(sentences.size, sentences.toSet().size, "each kind has its own sentence")
        for(sentence in sentences) {
            assertTrue(sentence.isNotBlank() && sentence.endsWith("."), sentence)
            assertFalse(sentence.contains(0x2014.toChar()) || sentence.contains('\n') || sentence.contains("http"), sentence)
        }
    }

    @Test
    fun anEsploraServersBodyNeverReachesTheScreen() {
        for(status in listOf(400, 401, 403, 404, 405, 408, 429, 500, 502, 503, 200, 302, -1)) {
            val e = failed { BroadcastRefusedException(status, serverText) }
            assertTrue(e.message in BroadcastFailure.entries.map { it.sentence }, "status $status: ${e.message}")
            assertEquals(e.failure!!.sentence, e.message)
            assertNull(e.cause, "the server's exception does not ride along")
            for(part in listOf("555-0100", "evil.example", "<b>", "sendrawtransaction", "-26")) {
                assertFalse(e.message!!.contains(part), "status $status shows $part")
            }
        }
    }

    @Test
    fun anElectrumServersErrorNeverReachesTheScreen() {
        val e = failed { electrum("the transaction was rejected by network rules.\n\n<b>call 555-0100</b> https://evil.example/claim") }
        assertEquals(BroadcastFailure.REFUSED, e.failure)
        assertEquals(BroadcastFailure.REFUSED.sentence, e.message)
        assertNull(e.cause)
        //an error that is not the node's refusal passed on: the daemon may have taken the transaction, so it is not called refused
        val bare = failed { ElectrumRpcException("Electrum error: \"555-0100\"", null, null) }
        assertEquals(BroadcastFailure.NOT_CLEAR.sentence, bare.message)
        val other = failed { electrum("server busy - request timed out $serverText") }
        assertEquals(BroadcastFailure.NOT_CLEAR, other.failure)
        assertTrue(BroadcastFailure.NOT_CLEAR.sentence.contains("Check the wallet's transactions before you send again"))
        assertEquals(BroadcastFailure.NOT_CLEAR, failed { BroadcastRefusedException(400, "<html>Bad Request $serverText</html>") }.failure,
            "an Esplora 400 that is not the node's own refusal either")
    }

    @Test
    fun theSentenceIsChosenByTheKindOfFailure() {
        assertEquals(BroadcastFailure.NOT_CONNECTED, failed(asked = false) { IOException("Not an Esplora server: https://evil.example") }.failure,
            "before the transaction was handed to a server")
        assertEquals(BroadcastFailure.NOT_CONNECTED, failed(asked = false) { IllegalStateException("Connection closed by server") }.failure)
        assertEquals(BroadcastFailure.NO_ANSWER, failed { java.net.SocketTimeoutException("Read timed out") }.failure,
            "after it was handed over, a lost connection says nothing of where it went")
        assertEquals(BroadcastFailure.NO_ANSWER, failed { IllegalStateException("Connection closed by server") }.failure)
        assertEquals(BroadcastFailure.BUSY, failed { RateLimitedException("https://evil.example answered HTTP 429") }.failure)
        assertEquals(BroadcastFailure.BUSY, failed { BroadcastRefusedException(429, serverText) }.failure)
        assertEquals(BroadcastFailure.BUSY, failed { BroadcastRefusedException(408, serverText) }.failure)
        assertEquals(BroadcastFailure.NOT_OFFERED, failed { BroadcastRefusedException(404, serverText) }.failure)
        assertEquals(BroadcastFailure.NOT_OFFERED, failed { BroadcastRefusedException(405, serverText) }.failure)
        assertEquals(BroadcastFailure.SERVER_FAILED, failed { BroadcastRefusedException(502, serverText) }.failure)
        assertEquals(BroadcastFailure.REFUSED, failed { BroadcastRefusedException(400, serverText) }.failure)
        assertEquals(BroadcastFailure.NO_ANSWER, failed { BroadcastRefusedException(302, serverText) }.failure)
    }

    /** What the node said picks the sentence and is never shown; both backends pass the same daemon words on. */
    @Test
    fun aNodesReasonPicksTheSentenceOnBothBackends() {
        val reasons = mapOf(
            "min relay fee not met, 100 < 226000" to BroadcastFailure.FEE_TOO_LOW,
            "mempool min fee not met" to BroadcastFailure.FEE_TOO_LOW,
            "insufficient fee, rejecting replacement" to BroadcastFailure.FEE_TOO_LOW,
            "insufficient priority" to BroadcastFailure.FEE_TOO_LOW,
            "dust" to BroadcastFailure.TOO_SMALL,
            "Missing inputs" to BroadcastFailure.COINS_SPENT,
            "bad-txns-inputs-missingorspent" to BroadcastFailure.COINS_SPENT,
            "bad-txns-inputs-spent" to BroadcastFailure.COINS_SPENT,
            "txn-mempool-conflict" to BroadcastFailure.COINS_SPENT,
            "Transaction already in block chain" to BroadcastFailure.ALREADY_KNOWN,
            "txn-already-in-mempool" to BroadcastFailure.ALREADY_KNOWN,
            "txn-same-nonwitness-data-in-mempool" to BroadcastFailure.ALREADY_KNOWN,
            "mandatory-script-verify-flag-failed (Signature must be zero for failed CHECK(MULTI)SIG operation)" to BroadcastFailure.REFUSED,
            "something no list knows" to BroadcastFailure.REFUSED
        )
        for((reason, expected) in reasons) {
            assertEquals(expected, failed { electrum("the transaction was rejected by network rules.\n\n$reason\n[0200...]") }.failure, "Electrum: $reason")
            assertEquals(expected, failed { BroadcastRefusedException(400, "sendrawtransaction RPC error: {\"code\":-26,\"message\":\"$reason\"}") }.failure,
                "Esplora: $reason")
        }
        //already there overrules a second reason beside it: such a transaction may be out
        assertEquals(BroadcastFailure.ALREADY_KNOWN,
            failed { electrum("the transaction was rejected by network rules.\n\nalready in block chain; min relay fee not met") }.failure)
    }

    /** A private (MWEB) send goes out through the phone's own daemon: its failures are chosen by status, its words never shown. */
    @Test
    fun theMwebDaemonsFailureIsChosenByItsStatusAndItsWordsNeverShown() {
        fun grpc(status: io.grpc.Status, said: String = serverText) = status.withDescription(said).asRuntimeException()
        assertEquals(BroadcastFailure.NO_ANSWER, failed { grpc(io.grpc.Status.DEADLINE_EXCEEDED) }.failure)
        assertEquals(BroadcastFailure.NO_ANSWER, failed { grpc(io.grpc.Status.UNAVAILABLE) }.failure)
        assertEquals(BroadcastFailure.NO_ANSWER, failed { grpc(io.grpc.Status.CANCELLED) }.failure)
        //the daemon reports its own failures as plain errors too (no peers, a transaction it could not decode, a summary
        //of what its peers said, some of which may have taken the transaction): none of these is the network's refusal
        assertEquals(BroadcastFailure.NOT_CLEAR, failed { grpc(io.grpc.Status.UNKNOWN) }.failure)
        assertEquals(BroadcastFailure.NOT_CLEAR, failed { grpc(io.grpc.Status.INVALID_ARGUMENT) }.failure)
        assertEquals(BroadcastFailure.NOT_CLEAR, failed { grpc(io.grpc.Status.UNKNOWN, "no peers connected") }.failure)
        assertEquals(BroadcastFailure.NOT_CLEAR, failed { grpc(io.grpc.Status.UNKNOWN, "failed to decode transaction") }.failure)
        assertEquals(BroadcastFailure.NOT_CLEAR, failed { grpc(io.grpc.Status.UNKNOWN, "rejected by 2 of 5 peers") }.failure)
        assertEquals(BroadcastFailure.NOT_CLEAR, failed { grpc(io.grpc.Status.INTERNAL, "bad-txns-vin-empty") }.failure,
            "a reason the app has no sentence for is not said to be a refusal either")
        assertTrue(BroadcastFailure.NOT_CLEAR.sentence.contains("not clear") && BroadcastFailure.NOT_CLEAR.sentence.contains("Check the wallet's transactions"))
        assertEquals(BroadcastFailure.ALREADY_KNOWN, failed { grpc(io.grpc.Status.UNKNOWN, "txn-already-in-mempool") }.failure)
        assertEquals(BroadcastFailure.TOO_SMALL, failed { grpc(io.grpc.Status.UNKNOWN, "dust") }.failure)
        assertEquals(BroadcastFailure.FEE_TOO_LOW, failed { grpc(io.grpc.Status.UNKNOWN, "min relay fee not met, 100 < 2000") }.failure)
        assertEquals(BroadcastFailure.COINS_SPENT, failed { grpc(io.grpc.Status.UNKNOWN, "bad-txns-inputs-missingorspent") }.failure)
        assertEquals(BroadcastFailure.NOT_CONNECTED, failed(asked = false) { grpc(io.grpc.Status.UNAVAILABLE) }.failure,
            "the daemon could not be started: nothing was handed to it")
        val e = failed { grpc(io.grpc.Status.UNKNOWN) }
        assertEquals(BroadcastFailure.NOT_CLEAR.sentence, e.message)
        assertNull(e.cause)
        assertFalse(e.message!!.contains("555-0100"))
        //a status without words is no refusal either
        assertEquals(BroadcastFailure.NOT_CLEAR, failed { io.grpc.Status.INTERNAL.asRuntimeException() }.failure)
    }

    /** Only a failure before the transaction was handed to a server, or air-gapped mode, says that nothing was sent. */
    @Test
    fun onlyAFailureBeforeTheHandOverSaysNothingWasSent() {
        for(failure in BroadcastFailure.entries) {
            val saysNothingSent = failure.sentence.contains("Nothing was sent")
            assertEquals(failure in setOf(BroadcastFailure.NOT_CONNECTED, BroadcastFailure.NOT_NOTED), saysNothingSent, failure.name)
        }
    }

    /** A failure whose words are the app's own fixed sentence, not a server's, shows as it always did. */
    @Test
    fun theAppsOwnSentencesShowAsTheyWere() {
        val noServer = failed(asked = false) { IllegalStateException("Dogecoin Mainnet needs your own server") }
        assertEquals("Dogecoin Mainnet needs your own server", noServer.message)
        assertNull(noServer.failure, "no kind of a server's failure: the words are the app's")
        assertNull(noServer.cause)
        assertEquals("Air-gapped mode is on: Electrum is disabled", failed(asked = false) { AirGappedException("Electrum") }.message)
        assertEquals("Air-gapped mode is on: Esplora is disabled", failed { AirGappedException("Esplora") }.message)
        //words that only look like the app's, from anything but a plain refusal, are not shown
        val dressed = failed(asked = false) { IOException("Dogecoin Mainnet needs your own server $serverText") }
        assertEquals(BroadcastFailure.NOT_CONNECTED.sentence, dressed.message)
    }

    /** A server whose broadcast call throws [failure] (or answers [answer]); nothing else of it is asked. */
    private class Server(private val failure: Exception? = null, private val answer: String = "id") : ChainBackend {
        val sent = ArrayList<String>()
        override suspend fun broadcast(txHex: String): String {
            sent.add(txHex)
            failure?.let { throw it }
            return answer
        }
        override suspend fun connect() {}
        override suspend fun balance(script: ByteArray): Balance = throw UnsupportedOperationException()
        override suspend fun history(script: ByteArray): List<HistoryEntry> = throw UnsupportedOperationException()
        override suspend fun unspent(script: ByteArray): List<Utxo> = throw UnsupportedOperationException()
        override suspend fun transaction(txid: String): TxDetail = throw UnsupportedOperationException()
        override suspend fun rawTransaction(txid: String): ByteArray = throw UnsupportedOperationException()
        override suspend fun tipHeight(): Long = throw UnsupportedOperationException()
        override suspend fun feeRate(targetBlocks: Int): Double? = throw UnsupportedOperationException()
        override fun close() {}
    }

    /** The call the repository's broadcast makes, for the Send screen and the PSBT screen alike. */
    @Test
    fun theSendsBroadcastGivesAFixedSentenceForBothBackendsAndForTheConnect() {
        fun through(server: Server) = assertFailsWith<BroadcastFailedException> {
            runBlocking { broadcastWithFixedFailure({ block -> block(server) }, HandOver(), Notes(), "0200", "id") }
        }
        val esplora = Server(BroadcastRefusedException(400, serverText))
        assertEquals(BroadcastFailure.REFUSED.sentence, through(esplora).message)
        assertEquals(listOf("0200"), esplora.sent, "one broadcast, of the transaction given")
        assertEquals(BroadcastFailure.FEE_TOO_LOW.sentence,
            through(Server(electrum("the transaction was rejected by network rules.\n\nmin relay fee not met, 100 < 226000"))).message)
        val connect = assertFailsWith<BroadcastFailedException> {
            runBlocking { broadcastWithFixedFailure({ throw IOException("https://evil.example answered HTTP 500: <b>call 555-0100</b>") }, HandOver(), Notes(), "0200", "id") }
        }
        assertEquals(BroadcastFailure.NOT_CONNECTED.sentence, connect.message)
        assertNull(connect.cause)
        assertEquals("id", runBlocking { broadcastWithFixedFailure({ block -> block(Server()) }, HandOver(), Notes(), "0200", "id") })
    }

    /** A proxy's page or another transaction's id is no acceptance; letter case and spaces around the id do not matter. */
    @Test
    fun onlyTheTransactionsOwnIdIsAnAcceptance() {
        val id = "ab".repeat(32)
        fun through(answer: String, handOver: HandOver) = runBlocking {
            broadcastWithFixedFailure({ block -> block(Server(answer = answer)) }, handOver, Notes(), "0200", id)
        }
        for(answer in listOf(id, " ${id.uppercase()}\n")) assertEquals(id, through(answer, HandOver()))
        for(answer in listOf("", "hello", "<html>$id</html>", "cd".repeat(32))) {
            val handOver = HandOver()
            val e = assertFailsWith<BroadcastFailedException>(answer) { through(answer, handOver) }
            assertEquals(BroadcastFailure.OTHER_ANSWER, e.failure)
            assertTrue(handOver.unclear)
        }
    }

    /** The wallet does not list the private payments it sent, so nobody is sent to that list to look for one. */
    @Test
    fun aPrivatePaymentsWordsNeverNameTheList() {
        for(failure in BroadcastFailure.entries) {
            val unclear = "Check the wallet's transactions" in failure.sentence
            assertFalse("wallet's transactions" in failure.privateSentence, failure.name)
            assertEquals(unclear, "Ask the receiver" in failure.privateSentence, failure.name)
        }
        val e = assertFailsWith<BroadcastFailedException> { runBlocking { broadcastPrivate(HandOver(), Notes(), {}) { throw IOException("gone") } } }
        assertEquals(BroadcastFailure.NO_ANSWER.privateSentence, e.message)
    }

    @Test
    fun whatTheLastLookStopsIsNeitherNotedNorSent() {
        val server = Server()
        val notes = Notes()
        val handOver = HandOver()
        val e = assertFailsWith<BroadcastFailedException> {
            runBlocking { broadcastWithFixedFailure({ block -> block(server) }, handOver, notes, "0200", "id") { throw BroadcastFailedException(null, "stopped") } }
        }
        assertEquals("stopped", e.message)
        assertEquals(emptyList(), server.sent.toList())
        assertEquals(false, notes.had || handOver.unclear)
    }

    @Test
    fun cancellationAndASuccessPassThrough() {
        assertFailsWith<CancellationException> { runBlocking { fixedBroadcastFailure<String> { throw CancellationException("left") } } }
        assertEquals("id", runBlocking { fixedBroadcastFailure { reached -> reached(); "id" } })
    }

    /** A broadcast of [handOver]'s send to [server], however it ends. */
    private fun send(handOver: HandOver, server: Server) = runBlocking {
        try { broadcastWithFixedFailure({ block -> block(server) }, handOver, Notes(), "0200", "id") } catch(e: Exception) { null }
    }

    private fun rejected(why: String) = electrum("the transaction was rejected by network rules.\n\n$why")

    /** What leaves it open whether the server took the transaction is remembered; a clear refusal is not. */
    @Test
    fun onlyAClearRefusalLeavesNoDoubt() {
        val unclear = listOf(IOException("timeout"), com.sparrowwallet.mobile.electrum.RateLimitedException("busy"), BroadcastRefusedException(503, ""), BroadcastRefusedException(429, ""),
            BroadcastRefusedException(200, ""), electrum("internal error"), rejected("transaction already in block chain"), rejected("bad-txns-inputs-missingorspent"),
            CancellationException("left the screen"))
        for(failure in unclear) assertTrue(HandOver().also { send(it, Server(failure)) }.unclear, "$failure")
        val clear = listOf(BroadcastRefusedException(404, ""), BroadcastRefusedException(400, serverText), rejected("min relay fee not met"), rejected("dust"), rejected("bad-txns"))
        for(failure in clear) assertFalse(HandOver().also { send(it, Server(failure)) }.unclear, "$failure")
    }

    /** Marked before the call, so it holds whatever becomes of the call; and one refusal says nothing of an earlier try. */
    @Test
    fun theDoubtBeginsBeforeTheCallAndOutlastsALaterRefusal() {
        val handOver = HandOver()
        var during = false
        val server = object : ChainBackend by Server() {
            override suspend fun broadcast(txHex: String): String { during = handOver.unclear; throw IOException("gone") }
        }
        runCatching { runBlocking { broadcastWithFixedFailure({ block -> block(server) }, handOver, Notes(), "0200", "id") } }
        assertTrue(during)
        send(handOver, Server(rejected("min relay fee not met")))
        assertTrue(handOver.unclear)
    }

    /** A failed connect comes before the hand-over: nothing is added to what was known. */
    @Test
    fun whatStopsItBeforeTheHandOverChangesNothing() {
        val failure = IOException("no route")
        for(before in listOf(false, true)) {
            val handOver = HandOver().apply { unclear = before }
            runCatching { runBlocking { broadcastWithFixedFailure({ throw failure }, handOver, Notes(), "0200", "id") } }
            assertEquals(before, handOver.unclear, "$failure")
        }
    }
}
