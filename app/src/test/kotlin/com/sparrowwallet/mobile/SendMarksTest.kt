package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.electrum.Balance
import com.sparrowwallet.mobile.electrum.ChainBackend
import com.sparrowwallet.mobile.electrum.ElectrumRpcException
import com.sparrowwallet.mobile.electrum.TxOut
import com.sparrowwallet.mobile.electrum.TxSummary
import com.sparrowwallet.mobile.electrum.WalletSnapshot
import com.sparrowwallet.mobile.electrum.WalletSpend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A payment that may have gone out is noted before a server gets it, outlasts the app, and is asked about before the next one. */
class SendMarksTest {
    private val dir: File = Files.createTempDirectory("marks").toFile()
    private val cipher = TestCipher()
    private val store = SendMarkStore(dir, cipher)
    private val to = "ltc1qw508d6qejxtdg4y5r3zarvary0c5xw7kgmn4n9"
    private val coinA = "aa".repeat(32) + ":0"
    private val script = "0014" + "11".repeat(20)

    private fun mark(id: String = "a1", coins: List<String> = listOf(coinA)) = SendMark(id, to, 50_000_000, 1_000, coins, script, 50_000_000)

    /** The same files, read by an app that was started again. */
    private fun restarted() = SendMarkStore(dir, cipher)

    /** A server that answers a broadcast with [answer]; nothing else is asked of it. */
    private fun server(answer: suspend () -> String): ChainBackend {
        val rest = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ChainBackend::class.java)) { _, m, _ -> error("not asked: ${m.name}") } as ChainBackend
        return object : ChainBackend by rest {
            override suspend fun broadcast(txHex: String): String = answer()
        }
    }

    private suspend fun send(mark: SendMark = mark(), handOver: HandOver = HandOver(), into: SendMarkStore = store, answer: suspend () -> String): String {
        handOver.markIds.add(mark.id)
        return broadcastWithFixedFailure({ block -> block(server(answer)) }, handOver, StoredSend(into, { "w" }, mark), "00", mark.id)
    }

    private fun refused() = ElectrumRpcException("refused", 1, "the transaction was rejected by network rules.\n\nmin relay fee not met")

    @Test fun theMarkIsOnTheDiskBeforeTheServerGetsThePayment() = runBlocking {
        var seen = emptyList<SendMark>()
        send { seen = restarted().load("w").open; "a1" }
        assertEquals(listOf(mark()), seen)
        assertEquals(SendMarks(), restarted().load("w"), "the server took it")
    }

    @Test fun aPaymentThatCannotBeNotedIsNotSent() = runBlocking {
        val blocked = File(dir, "file").apply { writeText("") }
        var asked = false
        val handOver = HandOver()
        val e = assertFailsWith<BroadcastFailedException> { send(handOver = handOver, into = SendMarkStore(File(blocked, "marks"), cipher)) { asked = true; "a1" } }
        assertEquals(BroadcastFailure.NOT_NOTED, e.failure)
        assertFalse(asked)
        assertFalse(handOver.unclear)
        //nor is one of a wallet that was deleted or closed meanwhile
        assertFailsWith<BroadcastFailedException> {
            broadcastWithFixedFailure({ block -> block(server { asked = true; "a1" }) }, HandOver(), StoredSend(store, { null }, mark()), "00", "a1")
        }
        assertFalse(asked)
    }

    @Test fun anUnclearPaymentIsStillNotedAfterARestart() = runBlocking {
        assertFailsWith<BroadcastFailedException> { send { throw IOException("timeout") } }
        assertEquals(listOf(mark()), restarted().load("w").open)
        assertEquals(SendMarks(), restarted().load("other"), "of this wallet only")
    }

    @Test fun leavingWhileItIsSentKeepsTheMark() = runBlocking {
        val reached = CompletableDeferred<Unit>()
        val sending = launch { send { reached.complete(Unit); awaitCancellation() } }
        reached.await()
        sending.cancelAndJoin()
        assertEquals(listOf(mark()), restarted().load("w").open)
    }

    @Test fun onlyAClearRefusalOfTheFirstTryTakesTheMarkAway(): Unit = runBlocking {
        assertFailsWith<BroadcastFailedException> { send { throw refused() } }
        assertEquals(SendMarks(), restarted().load("w"))
        assertFailsWith<BroadcastFailedException> { send { throw IOException("timeout") } }
        //also when the app was started again in between, so that nothing in memory knows of the first try
        val again = HandOver()
        assertFailsWith<BroadcastFailedException> { send(handOver = again, into = restarted()) { throw refused() } }
        assertEquals(listOf(mark()), restarted().load("w").open)
        assertTrue(again.unclear)
    }

    @Test fun aFailedConnectNotesNothing(): Unit = runBlocking {
        assertFailsWith<BroadcastFailedException> { broadcastWithFixedFailure({ throw IOException("no route") }, HandOver(), StoredSend(store, { "w" }, mark()), "00", "a1") }
        assertEquals(SendMarks(), restarted().load("w"))
    }

    @Test fun theFileTellsNothingAndADamagedOneIsNeverNone() {
        store.add("w", mark())
        val file = dir.listFiles()!!.single()
        val text = file.readBytes().decodeToString()
        for(part in listOf(to, "50000000", coinA, "a1\"")) assertFalse(part in text, part)
        assertEquals("SendMark", mark().toString())
        file.writeBytes(file.readBytes().also { it[20] = (it[20] + 1).toByte() })
        assertTrue(restarted().load("w").unreadable)
        store.add("w", mark("b2"))
        assertEquals(SendMarks(listOf(mark("b2")), unreadable = true), restarted().load("w"), "the loss is kept beside a new mark")
        file.writeBytes(ByteArray(3))
        assertTrue(restarted().load("w").unreadable)
        store.delete("w")
        assertEquals(SendMarks(), restarted().load("w"))
    }

    @Test fun aFileThatCannotBeReadJustNowIsNotWrittenOver() {
        store.add("w", mark())
        val locked = SendMarkStore(dir, object : StoreCipher {
            override fun seal(plain: ByteArray) = cipher.seal(plain)
            override fun open(blob: ByteArray): ByteArray = throw java.security.ProviderException("the keystore is busy")
        })
        assertTrue(locked.load("w").unreadable)
        assertFailsWith<java.security.ProviderException> { locked.add("w", mark("b2")) }
        assertEquals(listOf(mark()), store.load("w").open)
    }

    private fun snapshot(listed: List<String> = emptyList(), spends: List<WalletSpend> = emptyList()) = WalletSnapshot(Balance(0, 0),
        listed.map { TxSummary(it, 100, 1, -1, 1) }, 0, spends = spends)

    /** As for a coin with a block a minute. */
    private val hour = 60

    private fun settled(snapshot: WalletSnapshot, vararg marks: SendMark = arrayOf(mark())) = SendMarks.settle(marks.toList(), snapshot, hour)

    @Test fun aMarkEndsOnlyOnWhatTheChainShows() {
        assertEquals(emptyList(), settled(snapshot(listed = listOf("a1"))))
        assertEquals(listOf(mark()), settled(snapshot()), "an empty history")
        assertEquals(listOf(mark()), settled(snapshot(listed = listOf("ff"))), "another payment")
        assertEquals(listOf(mark("b2")), settled(snapshot(listed = listOf("a1")), mark(), mark("b2")), "the other one stays")
        val elsewhere = listOf(TxOut("0014" + "22".repeat(20), 50_000_000))
        for(height in listOf(0, -1)) assertEquals(listOf(mark()), settled(snapshot(spends = listOf(WalletSpend("ff", height, listOf(coinA), elsewhere, 0)))), "not confirmed")
        assertEquals(listOf(mark()), settled(snapshot(spends = listOf(WalletSpend("ff", 100, listOf(coinA), elsewhere, hour - 1)))), "its block can still be replaced")
        assertEquals(MarkEnd.PRIVATE_SPENT, settled(snapshot(spends = listOf(WalletSpend("ff", 100, listOf(coinA), elsewhere, hour)))).single().end, "whoever it pays")
        assertEquals(MarkEnd.PRIVATE_SPENT, settled(snapshot(spends = listOf(WalletSpend("ff", 100, listOf(coinA), listOf(TxOut(script, 1)), hour)))).single().end, "another amount")
        val same = settled(snapshot(spends = listOf(WalletSpend("ff", 100, listOf(coinA), elsewhere + TxOut(script, 50_000_000), 1))))
        assertEquals(MarkEnd.OTHER_ID, same.single().end)
        assertEquals(emptyList(), SendMarks(same).open, "settled: nothing is asked any more")
        val private = mark().copy(privateFrom = 100)
        assertEquals(listOf(private), settled(snapshot(listed = listOf("a1")), private), "a private payment is not the public server's to settle")
    }

    /** One block less, and it is asked about as one that may have gone out; a payment the history lists is not asked about at any depth. */
    @Test fun theCoinsAreSaidToBeSpentAfterAboutAnHour() {
        for(coin in Coin.entries) {
            val depth = SendMarks.settledDepth(coin)
            assertEquals(if(coin == Coin.LITECOIN) 24 else 60, depth, coin.name)
            fun after(deep: Int) = SendMarks.settle(listOf(mark()), snapshot(spends = listOf(spend(otherScript, deep = deep))), depth)
            assertEquals(listOf(mark()), after(depth - 1), coin.name)
            assertEquals(listOf(mark().copy(end = MarkEnd.PRIVATE_SPENT)), after(depth), coin.name)
            for(deep in listOf(0, 1, depth - 1, depth)) {
                val listed = WalletSnapshot(Balance(0, 0), listOf(TxSummary("A1", if(deep == 0) 0 else 100, 1, -1, deep)), 0)
                assertEquals(emptyList(), SendMarks.settle(listOf(mark()), listed, depth), "${coin.name}, listed, $deep blocks")
            }
        }
    }

    /** The sync gives the depth of the wallet's own coin. */
    @Test fun aSyncSettlesByTheDepthOfItsCoin() {
        val text = File("src/main/kotlin/com/sparrowwallet/mobile/WalletRepository.kt").readText()
        assertEquals(1, Regex("SendMarks\\.settle\\(").findAll(text).count())
        assertTrue("SendMarks.settle(it, snapshot, SendMarks.settledDepth(coin(data)))" in text)
    }

    /** A note as the version before this one wrote it, with the end that is not written any more: it is asked about. */
    @Test fun anEndWrittenByAnEarlierVersionIsAskedAbout() {
        val stored = """{"v":1,"marks":[{"id":"a1","toAddress":"$to","amount":50000000,"at":1000,"coins":["$coinA"],""" +
            """"paysScript":"$script","paysValue":50000000,"end":"NOT_SENT"}]}"""
        store.add("w", mark())
        store.update("w") { marks -> marks.map { it.copy(end = MarkEnd.NOT_SENT) } }
        val file = dir.listFiles()!!.single()
        assertEquals(stored, cipher.open(file.readBytes()).decodeToString(), "the text on the disk")
        file.writeBytes(cipher.seal(stored.encodeToByteArray()))

        val read = restarted().load("w")
        assertFalse(read.unreadable)
        assertEquals(emptyList(), EarlierSends.ended(read, Coin.LITECOIN))
        assertEquals(emptyList(), read.marks - read.open.toSet(), "none is forgotten when the Send screen opens")
        val others = EarlierSends.others(read, HandOver())
        assertEquals(listOf("The coins of your earlier payment of 0.5 LTC to ${shortAddress(to)} have been spent. Either it " +
            "went out, or a later payment used them. Ask the receiver before you pay again.", EarlierSends.TWICE), EarlierSends.lines(others, Coin.LITECOIN))
        assertFalse(EarlierSends.mayGoOn(others, emptySet(), ticked = false), "a new payment needs the tick")
        assertTrue(EarlierSends.mayGoOn(others, emptySet(), ticked = true))
        store.update("w") { marks -> marks - read.overAfterYes.toSet() }
        assertEquals(emptyList(), restarted().load("w").marks, "over after the yes")
    }

    /** A phone that never kept such notes has none, and that is not a loss. */
    @Test fun aPhoneWithoutNotesOpensWithNone() {
        assertEquals(SendMarks(), SendMarkStore(File(dir, "none"), cipher).load("w"))
    }

    /** The app has no way to know it, so no text of it says so. */
    @Test fun noTextSaysThatAPaymentDidNotGoOut() {
        val sources = File("src/main").walkTopDown().filter { it.extension in setOf("kt", "java", "xml") }.toList()
        assertTrue(sources.size > 20, "the app's sources are read from ${File("src/main").absolutePath}")
        val said = listOf("did not go out", "no longer can")
        assertEquals(emptyList(), sources.filter { file -> file.readText().let { text -> said.any { text.contains(it, ignoreCase = true) } } }.map { it.name })
    }

    private val coinB = "bb".repeat(32) + ":1"
    private val pegIn = "5920" + "33".repeat(32)

    /** A confirmed transaction that spends [coin] and pays [scripts]. */
    private fun spend(vararg scripts: String, coin: String = coinA, deep: Int = hour, value: Long = 1) =
        WalletSpend("ff$coin", 100, listOf(coin), scripts.map { TxOut(it, value) }, deep)

    private fun endOf(vararg spends: WalletSpend, of: SendMark = mark(coins = listOf(coinA, coinB))) =
        settled(snapshot(spends = spends.toList()), of).single().end

    private val otherScript = "0014" + "22".repeat(20)

    @Test fun aPrivateReceiverIsNotSaidToBeUnpaid() {
        val toPrivate = mark().copy(toAddress = "ltcmweb1qq", paysScript = "5920" + "44".repeat(32))
        assertEquals(MarkEnd.PRIVATE_SPENT, endOf(spend(pegIn), of = toPrivate))
    }

    @Test fun aPaymentWithNoKnownScriptIsNotSaidToBeUnsent() {
        assertEquals(MarkEnd.PRIVATE_SPENT, endOf(spend(otherScript), of = mark().copy(paysScript = null, paysValue = 0)))
    }

    @Test fun everyTransactionThatSpendsItsCoinsIsLookedAt() {
        assertEquals(MarkEnd.PRIVATE_SPENT, endOf(spend(otherScript), spend(otherScript, script, coin = coinB)), "the second pays the address")
        assertEquals(MarkEnd.OTHER_ID, endOf(spend(otherScript), spend(script, coin = coinB, value = 50_000_000)), "the second is the payment")
    }

    @Test fun aMoveIntoThePrivatePartLeavesItOpen() {
        assertEquals(MarkEnd.PRIVATE_SPENT, endOf(spend(otherScript, pegIn)))
    }

    @Test fun anOutputThatCannotBeReadLeavesItOpen() {
        for(unread in listOf("", "null", "001")) assertEquals(MarkEnd.PRIVATE_SPENT, endOf(spend(otherScript, unread)), "script '$unread'")
        assertEquals(MarkEnd.PRIVATE_SPENT, endOf(spend()), "no outputs")
    }

    @Test fun aYoungTransactionBesideADeepOneLeavesItOpen() {
        val (deep, young) = spend(otherScript) to spend(otherScript, coin = coinB, deep = hour - 1)
        assertEquals(MarkEnd.PRIVATE_SPENT, endOf(deep, young))
        assertEquals(MarkEnd.PRIVATE_SPENT, endOf(young, deep), "in the other order")
        for(height in listOf(0, -1)) {
            val waiting = WalletSpend("fe", height, listOf(coinB), listOf(TxOut(script, 1)), 0)
            assertEquals(MarkEnd.PRIVATE_SPENT, endOf(deep, waiting), "not confirmed yet, height $height")
            assertEquals(null, endOf(waiting), "it alone says nothing")
        }
    }

    @Test fun deepTransactionsThatPayOthersLeaveItOpenToo() {
        assertEquals(MarkEnd.PRIVATE_SPENT, endOf(spend(otherScript), spend(otherScript, "76a914" + "22".repeat(20) + "88ac", coin = coinB)))
    }

    /** A public payment whose coins are spent is asked about as a private one is, and still ends when it is found. */
    @Test fun aPublicPaymentWithSpentCoinsIsAskedAboutUntilItIsFoundOrAYes() {
        store.add("w", mark())
        val seen = EarlierSends.ids(others())
        store.update("w") { SendMarks.settle(it, snapshot(spends = listOf(spend(script))), hour) }
        val others = others(into = restarted())
        for(coin in listOf(Coin.LITECOIN, Coin.DOGECOIN)) {
            assertEquals(listOf("The coins of your earlier payment of ${formatAmountShort(coin, 50_000_000)} to ${shortAddress(to)} have been spent. Either it " +
                "went out, or a later payment used them. Ask the receiver before you pay again.", EarlierSends.TWICE), EarlierSends.lines(others, coin))
        }
        assertEquals(emptyList(), EarlierSends.ended(others, Coin.LITECOIN), "not said without the box")
        assertFalse(EarlierSends.mayGoOn(others, seen, ticked = false), "news since an earlier yes")
        val spent = others.marks.single()
        assertEquals(listOf(spent), settled(snapshot(), spent), "nothing new")
        assertEquals(listOf(spent), settled(snapshot(spends = listOf(spend(otherScript))), spent), "a later answer that lists less")
        assertEquals(emptyList(), settled(snapshot(listed = listOf("a1")), spent), "found listed")
        assertEquals(MarkEnd.OTHER_ID, settled(snapshot(spends = listOf(spend(script, value = 50_000_000))), spent).single().end, "found under another id")
        store.update("w") { marks -> marks - others().overAfterYes.toSet() }
        assertEquals(emptyList(), restarted().load("w").marks, "over after the yes")
    }

    private fun others(own: HandOver = HandOver(), into: SendMarkStore = store) = EarlierSends.others(into.load("w"), own)

    @Test fun aNewPaymentBesideAnUnclearOneNeedsTheTickAndTheSameOneDoesNot() = runBlocking {
        val first = HandOver()
        assertTrue(EarlierSends.mayGoOn(others(first), emptySet(), ticked = false), "nothing is open")
        assertFailsWith<BroadcastFailedException> { send(handOver = first) { throw IOException("timeout") } }
        assertTrue(EarlierSends.mayGoOn(others(first), emptySet(), ticked = false), "the same payment confirmed again")
        for(others in listOf(others(), others(into = restarted()))) {
            assertFalse(EarlierSends.mayGoOn(others, emptySet(), ticked = false), "a payment built anew, even the same one")
            assertTrue(EarlierSends.mayGoOn(others, emptySet(), ticked = true))
        }
        assertFalse(EarlierSends.mayGoOn(null, emptySet(), ticked = true), "not read yet")
        assertFalse(EarlierSends.mayGoOn(SendMarks(unreadable = true), emptySet(), ticked = false))
    }

    /** The external signing screen asks only about what came after the yes on the Send screen. */
    @Test fun aYesCountsForThePaymentsItWasGivenFor() {
        store.add("w", mark())
        val seen = EarlierSends.ids(others())
        assertNull(EarlierSends.ask(others(), seen))
        store.add("w", mark("b2"))
        assertEquals(listOf("b2"), assertNotNull(EarlierSends.ask(others(), seen)).marks.map { it.id })
        assertFalse(EarlierSends.mayGoOn(others(), seen, ticked = false))
        assertNotNull(EarlierSends.ask(others().copy(unreadable = true), EarlierSends.ids(others())))
    }

    @Test fun theLinesNameEveryPaymentAndWhatBecameOfIt() {
        val line = "An earlier payment of 0.5 LTC to ${shortAddress(to)} may have gone out."
        assertEquals(listOf(line, line, EarlierSends.WARNING), EarlierSends.lines(SendMarks(listOf(mark(), mark("b2"))), Coin.LITECOIN))
        assertEquals(listOf(EarlierSends.UNREADABLE, EarlierSends.WARNING), EarlierSends.lines(SendMarks(unreadable = true), Coin.DOGECOIN))
        assertEquals(listOf("Your earlier payment of 0.5 LTC to ${shortAddress(to)}: This payment went out, under another transaction id."),
            EarlierSends.ended(SendMarks(listOf(mark("b2"), mark().copy(end = MarkEnd.OTHER_ID))), Coin.LITECOIN))
    }

    /** The wallet does not list the private payments it sent: each kind has its own words, also side by side. */
    @Test fun aPrivatePaymentIsNotToBeLookedForInTheList() {
        val list = "Check the wallet's transactions"
        val spent = private.copy(id = "c3", end = MarkEnd.PRIVATE_SPENT)
        val what = "0.5 LTC to ${shortAddress(to)}"
        val privateLine = "An earlier private payment of $what may have gone out. This phone does not list the private payments it sends, " +
            "so a missing entry proves nothing. Ask the receiver first."
        val onlyPrivate = EarlierSends.lines(SendMarks(listOf(private, spent)), Coin.LITECOIN)
        assertEquals(privateLine, onlyPrivate.first())
        assertEquals(EarlierSends.TWICE, onlyPrivate.last())
        assertTrue(onlyPrivate.none { list in it }, "$onlyPrivate")
        assertEquals(listOf("An earlier payment of $what may have gone out. $list first.", privateLine, EarlierSends.TWICE),
            EarlierSends.lines(SendMarks(listOf(private, mark("b2"))), Coin.LITECOIN))
        assertEquals(listOf("${EarlierSends.UNREADABLE} ${EarlierSends.UNREADABLE_PRIVATE}", EarlierSends.TWICE),
            EarlierSends.lines(SendMarks(unreadable = true), Coin.LITECOIN))
        assertEquals("An earlier payment of $what may have gone out. $list first.",
            EarlierSends.lines(SendMarks(listOf(mark("b2")), unreadable = true), Coin.LITECOIN).first())
        val unclear = HandOver().apply { unclear = true }
        assertEquals(EarlierSends.STILL_OPEN_PRIVATE, EarlierSends.stillOpen(unclear, null, private = true))
        assertFalse(list in EarlierSends.STILL_OPEN_PRIVATE)
        assertEquals(EarlierSends.STILL_OPEN_PRIVATE, EarlierSends.stillOpen(unclear, BroadcastFailure.FEE_TOO_LOW.privateSentence, private = true))
        assertNull(EarlierSends.stillOpen(unclear, BroadcastFailure.NO_ANSWER.privateSentence, private = true), "it says so itself")
    }

    /** Names that differ only in letters outside A to Z are two wallets, with notes of their own. */
    @Test fun walletsWithNamesInOtherLettersDoNotShareTheirNotes() {
        val (one, two) = "\u041a\u043e\u0442" to "\u0414\u043e\u043c"
        store.add(one, mark())
        assertEquals(SendMarks(), store.load(two))
        store.delete(two)
        assertEquals(SendMarks(listOf(mark())), restarted().load(one))
        assertEquals(SendMarks(listOf(mark())), store.load(" $one "), "the name as typed")
    }

    /** Whatever else the screen has to say, a payment that may be out is named as long as it is. */
    @Test fun nothingHidesThatThePaymentMayBeOut() {
        val unclear = HandOver().apply { unclear = true }
        val saidItself = listOf(BroadcastFailure.NO_ANSWER, BroadcastFailure.BUSY, BroadcastFailure.SERVER_FAILED, BroadcastFailure.COINS_SPENT,
            BroadcastFailure.ALREADY_KNOWN, BroadcastFailure.NOT_CLEAR, BroadcastFailure.OTHER_ANSWER)
        val others = (BroadcastFailure.entries - saidItself.toSet()).map { it.sentence } + PreviewFailure.entries.map { it.sentence } +
            listOf(null, "Air-gapped mode is on", "Coin checks changed since Preview. Preview again.")
        for(error in others) assertEquals(EarlierSends.STILL_OPEN, EarlierSends.stillOpen(unclear, error), "$error")
        for(failure in saidItself) assertNull(EarlierSends.stillOpen(unclear, failure.sentence), "$failure says it")
        for(error in others + saidItself.map { it.sentence }) assertNull(EarlierSends.stillOpen(HandOver(), error), "it never left: $error")
    }

    private val private = mark().copy(privateFrom = 100, paysScript = null, paysValue = 0)

    private fun scanned(height: Int, utxosAt: Int = height, complete: Boolean = true, error: String? = null) = MwebdService.MwebSnapshot(
        MwebdService.SyncStatus(height, height, utxosAt), emptyList(), scanError = error, initialScanComplete = complete)

    /** A private coin that is missing while the daemon reads the chain, as after a restart, is not a spent one. */
    @Test fun aPrivateMarkEndsOnlyWhenTheFinishedScanReportsItsCoinAsSpent() {
        for((what, snapshot) in listOf("not finished" to scanned(120, complete = false), "outputs still behind" to scanned(120, utxosAt = 110),
            "not as far as when it was built" to scanned(99), "just started" to scanned(0), "failing" to scanned(120, error = "unavailable"))) {
            assertEquals(emptyList(), SendMarks.answerable(listOf(private), snapshot), what)
        }
        val answerable = SendMarks.answerable(listOf(private, mark("b2"), private.copy(id = "c3", end = MarkEnd.PRIVATE_SPENT)), scanned(100))
        assertEquals(listOf(private), answerable, "neither a public nor a settled one")
        assertEquals(listOf(private), SendMarks.settlePrivate(listOf(private), answerable, emptySet()), "in no list, and not reported as spent")
        assertEquals(listOf(private), SendMarks.settlePrivate(listOf(private), emptyList(), setOf(coinA)), "not to be answered yet")
        assertEquals(MarkEnd.PRIVATE_SPENT, SendMarks.settlePrivate(listOf(private), answerable, setOf(coinA)).single().end)
    }

    @Test fun aPrivatePaymentIsNotedLikeAPublicOne(): Unit = runBlocking {
        val handOver = HandOver().apply { markIds.add(private.id) }
        fun record() = StoredSend(store, { "w" }, private)
        assertFailsWith<BroadcastFailedException> { broadcastPrivate(handOver, record(), { throw IOException("no daemon") }) { _: Unit -> "id" } }
        assertEquals(SendMarks(), restarted().load("w"), "the daemon did not start: it never left")
        //what the daemon says for its peers is never a clear refusal: another peer may have taken it
        val said = io.grpc.Status.UNKNOWN.withDescription("min relay fee not met").asRuntimeException()
        assertFailsWith<BroadcastFailedException> { broadcastPrivate(handOver, record(), {}) { throw said } }
        assertEquals(listOf(private), restarted().load("w").open)
        assertTrue(handOver.unclear)
        assertFalse(EarlierSends.mayGoOn(others(), emptySet(), ticked = false), "a public payment is asked about as well")
        assertEquals("id", broadcastPrivate(handOver, record(), {}) { "id" })
        assertEquals(SendMarks(), restarted().load("w"))
    }

    /** Spent private coins leave open whether the receiver was paid: said with the box, until a payment was sent after the yes. */
    @Test fun spentPrivateCoinsAreAskedAboutOnce() {
        store.add("w", private)
        val seen = EarlierSends.ids(others())
        store.update("w") { SendMarks.settlePrivate(it, it, setOf(coinA)) }
        val others = others(into = restarted())
        assertEquals("The coins of your earlier payment of 0.5 LTC to ${shortAddress(to)} have been spent. Either it went out, or a later payment " +
            "used them. Ask the receiver before you pay again.", EarlierSends.lines(others, Coin.LITECOIN).first())
        assertEquals(emptyList(), EarlierSends.ended(others, Coin.LITECOIN), "not said without the box")
        assertFalse(EarlierSends.mayGoOn(others, emptySet(), ticked = false))
        assertFalse(EarlierSends.mayGoOn(others, seen, ticked = false), "news since an earlier yes")
        assertTrue(EarlierSends.mayGoOn(others, emptySet(), ticked = true))
        store.add("w", mark("b2"))
        store.update("w") { marks -> marks - others().overAfterYes.toSet() }
        assertEquals(listOf(mark("b2")), restarted().load("w").marks, "what may still be out stays")
    }

    /** What the phone throws for a key it has made invalid for good. Made by reflection: its constructors are not there in a unit test. */
    private fun keyGone(): Exception {
        val unsafe = Class.forName("sun.misc.Unsafe")
        val instance = unsafe.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafe.getMethod("allocateInstance", Class::class.java)
            .invoke(instance, Class.forName(InscriptionStore.KEY_PERMANENTLY_INVALIDATED)) as Exception
    }

    /** A cipher whose key is gone for good until it is renewed, or for ever when [stays]. */
    private inner class DeadCipher(private val stays: Boolean = false) : StoreCipher {
        private val gone = keyGone()
        private var dead = true
        var renewals = 0
        override fun seal(plain: ByteArray): ByteArray = if(dead) throw gone else cipher.seal(plain)
        override fun open(blob: ByteArray): ByteArray = if(dead) throw gone else cipher.open(blob)
        override fun renew() { renewals++; dead = stays }
    }

    /** A key the phone has made invalid for good: the loss is kept, and payments go on being noted with a new one. */
    @Test fun aKeyThatIsGoneForGoodCountsAsDamaged() {
        store.add("w", mark())
        val renewing = SendMarkStore(dir, DeadCipher())
        assertTrue(renewing.load("w").unreadable)
        assertFalse(renewing.add("w", mark("b2")))
        assertEquals(SendMarks(listOf(mark("b2")), unreadable = true), renewing.load("w"))
    }

    @Test fun aWalletWithNoNotesYetRenewsAKeyThatIsGoneForGood() {
        val dying = DeadCipher()
        val renewing = SendMarkStore(dir, dying)
        assertFalse(renewing.add("w", mark()))
        assertEquals(1, dying.renewals)
        assertEquals(SendMarks(listOf(mark())), renewing.load("w"), "nothing was lost")
    }

    /** What [SendMarkStore.add] throws stops the payment (see [aPaymentThatCannotBeNotedIsNotSent]). */
    @Test fun aKeyThatStaysGoneStillRefusesThePayment() {
        val none = DeadCipher(stays = true)
        assertFails { SendMarkStore(dir, none).add("w", mark()) }
        assertEquals(1, none.renewals)
        assertEquals(emptyList(), dir.listFiles()!!.toList(), "no file is left")
        //notes that are there stay as they are
        store.add("w", mark())
        val noted = DeadCipher(stays = true)
        assertFails { SendMarkStore(dir, noted).add("w", mark("b2")) }
        assertEquals(1, noted.renewals)
        assertTrue(SendMarkStore(dir, noted).load("w").unreadable)
        assertEquals(SendMarks(listOf(mark())), store.load("w"))
    }

    @Test fun aKeyThatFailsJustNowIsNotRenewed() {
        var renewals = 0
        val busy = SendMarkStore(dir, object : StoreCipher {
            override fun seal(plain: ByteArray): ByteArray = throw java.security.ProviderException("the keystore is busy")
            override fun open(blob: ByteArray): ByteArray = cipher.open(blob)
            override fun renew() { renewals++ }
        })
        assertFailsWith<java.security.ProviderException> { busy.add("w", mark()) }
        assertEquals(0, renewals)
    }

    @Test fun deletingAWalletLeavesNothingOfIt() {
        store.add("w", mark())
        File(dir, dir.listFiles()!!.single().name + ".123.tmp").writeText("left by a write that was cut off")
        store.delete("w")
        assertEquals(emptyList(), dir.listFiles()!!.toList())
    }
}
