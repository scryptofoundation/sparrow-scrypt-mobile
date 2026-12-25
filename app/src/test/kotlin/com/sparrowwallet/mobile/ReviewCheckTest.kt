package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.crypto.track.InscriptionTracer
import com.sparrowwallet.mobile.crypto.track.Verdict
import com.sparrowwallet.mobile.electrum.inscriptions.CheckPolicy
import com.sparrowwallet.mobile.electrum.inscriptions.InscriptionCheck
import com.sparrowwallet.mobile.electrum.inscriptions.TrackerRun
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The payment review checks the coins it spends: what it starts, what it waits for, and what it says. */
class ReviewCheckTest {
    private val op = "aa".repeat(32) + ":0"

    private fun row(verdict: Verdict, reason: String? = null, block: String? = "b1") =
        InscriptionCheck("aa".repeat(32), 0, verdict, InscriptionCheck.Source.BUILT_IN, false, emptyList(), reason, block, emptyList())

    private fun step(row: InscriptionCheck?, busy: Boolean = false, tried: Boolean = false, coin: Coin = Coin.DOGECOIN, deeper: Boolean = true) =
        ReviewCheck.step(row, busy, tried, coin, deeper)

    @Test fun aCoinWithNoResultGetsTheWalletsCheckOnceAVisit() {
        assertEquals(ReviewStep.RUN, step(null))
        assertEquals(ReviewStep.NONE, step(null, tried = true))
    }

    @Test fun aRunAlreadyGoingIsWaitedForWhateverTheRowSays() {
        assertEquals(ReviewStep.WAIT, step(null, busy = true))
        assertEquals(ReviewStep.WAIT, step(row(Verdict.UNCHECKED, InscriptionTracer.BUDGET_USED), busy = true, tried = true))
    }

    @Test fun aCheckThatWasCutShortIsTriedAgain() {
        assertEquals(ReviewStep.RUN, step(row(Verdict.UNCHECKED, TrackerRun.TIME_UP)))
        assertEquals(ReviewStep.RUN, step(row(Verdict.UNCHECKED, InscriptionTracer.SERVER_ERROR_PREFIX + ": refused")))
        assertEquals(ReviewStep.RUN, step(row(Verdict.UNCHECKED, InscriptionTracer.HEIGHT_UNKNOWN, block = null)))
        //clean, but its block could not be read: only a mined block makes a clean result stand
        assertEquals(ReviewStep.RUN, step(row(Verdict.CLEAN, block = null)))
    }

    @Test fun aHistoryTooLongForTheQuickCheckIsLeftForTheUserToCheckDeeper() {
        assertEquals(ReviewStep.DEEPER, step(row(Verdict.UNCHECKED, InscriptionTracer.BUDGET_USED)))
        assertEquals(ReviewStep.DEEPER, step(row(Verdict.UNCHECKED, InscriptionTracer.FEES_NEED_DEEPER)))
        assertEquals(ReviewStep.NONE, step(row(Verdict.UNCHECKED, InscriptionTracer.BUDGET_USED), deeper = false))
        assertEquals(ReviewStep.NONE, step(row(Verdict.UNCHECKED, InscriptionTracer.BUDGET_USED), tried = true))
    }

    /**
     * After lost results a deeper trace is enough only where the chain has no rune-like tokens (Bellscoin). Elsewhere an
     * indexer's answer is what settles it, and the wallet's ordinary check is what asks the indexer.
     */
    @Test fun lostResultsAreCheckedDeeperOnlyWhereATraceIsEnough() {
        assertEquals(ReviewStep.DEEPER, step(row(Verdict.UNCHECKED, InscriptionChecker.LOST_REASON), coin = Coin.BELLSCOIN))
        assertEquals(ReviewStep.RUN, step(row(Verdict.UNCHECKED, InscriptionChecker.LOST_REASON), coin = Coin.DOGECOIN))
    }

    @Test fun aResultThatStandsAsUncheckedIsNotTracedAgain() {
        assertEquals(ReviewStep.NONE, step(row(Verdict.UNCHECKED, InscriptionTracer.DOES_NOT_ADD_UP)))
    }

    /** A row's reason can carry a server's text: the review shows the app's own words only. */
    @Test fun reasonsAreTheAppsOwnWords() {
        val said = ReviewCheck.reason(row(Verdict.UNCHECKED, InscriptionTracer.SERVER_ERROR_PREFIX + ": <b>pay here</b>"))
        assertEquals("the server could not be asked", said)
        assertEquals("it has not been checked yet", ReviewCheck.reason(null))
        assertEquals("its history is too long for the quick check", ReviewCheck.reason(row(Verdict.UNCHECKED, InscriptionTracer.BUDGET_USED)))
        assertEquals("the check could not finish", ReviewCheck.reason(row(Verdict.UNCHECKED, "anything else a row may hold")))
    }

    @Test fun theNoteSaysWhatIsHappeningToTheCoins() {
        val checking = ReviewCheck.note(listOf(ReviewCoin(op, ReviewStep.RUN, "it has not been checked yet")), 1, 3 to 12)
        assertEquals("Checking 1 coin this payment uses for inscriptions (3 of 12 coins). Wait for the result, or send now.", checking)
        val deeper = ReviewCheck.note(listOf(ReviewCoin(op, ReviewStep.DEEPER, "its history is too long for the quick check")), 1, null)
        assertEquals("This payment uses 1 coin that has not been checked for inscriptions: its history is too long for the quick check. " +
            "A deeper check can take a few minutes.", deeper)
        val stuck = ReviewCheck.note(listOf(ReviewCoin(op, ReviewStep.NONE, "the server could not be asked"),
            ReviewCoin("bb".repeat(32) + ":1", ReviewStep.NONE, "the server could not be asked")), 2, null)
        assertEquals("This payment uses 2 coins that could not be checked for inscriptions: the server could not be asked.", stuck)
        //before the first pass has looked: what the review said before
        assertEquals(uncheckedWarning(1), ReviewCheck.note(emptyList(), 1, null))
    }

    /**
     * A preview holds a signed transaction. When a check ends, the Send screen must drop it before building the next
     * one, so a coin the check now holds back cannot be sent from the old review if the new one cannot be built.
     */
    @Test fun theSendScreenDropsTheOldPreviewBeforeBuildingTheNewOne() {
        val source = java.io.File("src/main/kotlin/com/sparrowwallet/mobile/MainActivity.kt").readText()
        val effect = source.substringAfter("val checked = reviewPass(").substringBefore("ScreenColumn {")
        val dropped = effect.indexOf("preview = null")
        val rebuilt = effect.indexOf("buildPreview(error)")
        assertTrue(dropped >= 0 && rebuilt > dropped, "the review's effect builds the new preview without dropping the old one first")
        assertTrue(effect.indexOf("repo.sendCoins(") in 0 until dropped, "the coin notices are read again before the preview is dropped")
    }

    /** Asked once nothing runs. A second transaction beside one that may have gone out could pay twice; anything else is built anew. */
    @Test fun whatACheckThatEndedDoesWithThePreview() {
        val clear = HandOver()
        val unclear = HandOver().apply { this.unclear = true }
        assertEquals(AfterCheck.REBUILD, ReviewCheck.afterCheck(same = true, sent = false, movedOn = false, clear), "refused, not connected, or never sent")
        assertEquals(AfterCheck.KEEP, ReviewCheck.afterCheck(same = true, sent = false, movedOn = false, unclear))
        for(handOver in listOf(clear, unclear)) {
            assertEquals(AfterCheck.NOTHING, ReviewCheck.afterCheck(same = true, sent = true, movedOn = false, handOver), "sent")
            assertEquals(AfterCheck.NOTHING, ReviewCheck.afterCheck(same = false, sent = false, movedOn = false, handOver), "edited, or built anew")
            assertEquals(AfterCheck.NOTHING, ReviewCheck.afterCheck(same = true, sent = false, movedOn = true, handOver), "its PSBT was handed on")
        }
    }

    /** What runs at the end of a check is waited for before the coins are read, and so is what begins during the read. */
    @Test fun theCoinsAreReadWhenNothingRuns() = runBlocking {
        var busy = true
        val steps = ArrayList<String>()
        val read = readWhenIdle(awaitIdle = { steps += "wait"; busy = false }, busy = { busy }) {
            steps += "read"
            if(steps.size == 2) busy = true
            steps.size
        }
        assertEquals(listOf("wait", "read", "wait", "read"), steps)
        assertEquals(4, read, "the last read counts")
        assertEquals(null, readWhenIdle<Int>({}, { false }) { null }, "a failed read is not tried again")
    }

    @Test fun leavingWhileItWaitsReadsNothing() = runBlocking {
        var reads = 0
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { readWhenIdle({ awaitCancellation() }, { true }) { reads++ } }
        waiting.cancelAndJoin()
        assertTrue(waiting.isCancelled)
        assertEquals(0, reads)
    }

    private val op2 = "bb".repeat(32) + ":0"

    private fun row2(verdict: Verdict, reason: String? = null) = row(verdict, reason).copy(txid = "bb".repeat(32))

    /** The line for a payment of [op], unchecked when it was put together, and [op2], checked or in [held]. */
    private fun kept(vararg rows: InscriptionCheck, held: List<String> = emptyList(), marked: Set<String> = emptySet()): String =
        ReviewCheck.kept(WalletRepository.SendPreview("to", 1, 1, 1, "id", "00", unchecked = 1, inputs = listOf(op, op2),
            uncheckedInputs = listOf(op), heldInputs = held), rows.toList(), marked)

    private fun stop(vararg rows: InscriptionCheck, held: List<String> = emptyList(), unclear: Boolean = false, unreadable: Boolean = false): String? =
        ReviewCheck.stop(listOf(op, op2), listOf(op), held, InscriptionChecker.SendSnapshot(rows.associateBy { it.outpoint }, emptyMap(), unreadable), unclear)

    /** What a check found since the payment was built stops it right before it goes to a server, whatever the screen shows. */
    @Test fun aCoinFoundToHoldSomethingSinceStopsThePayment() {
        assertEquals(null, stop(row(Verdict.CLEAN), row2(Verdict.CLEAN)))
        assertEquals(null, stop(), "the user may send unchecked coins")
        for(rows in listOf(arrayOf(row(Verdict.INSCRIBED)), arrayOf(row(Verdict.CLEAN), row2(Verdict.INSCRIBED)), arrayOf(row2(Verdict.CLEAN).copy(runes = true)),
            arrayOf(row(Verdict.UNCHECKED, CheckPolicy.MAY_CARRY_RUNES)))) {
            assertEquals(ReviewCheck.STOP_FOUND, stop(*rows))
            assertEquals(ReviewCheck.STOP_FOUND_UNCLEAR, stop(*rows, unclear = true))
        }
        assertEquals(null, stop(row2(Verdict.INSCRIBED), held = listOf(op2)), "included by the user")
        assertEquals(ReviewCheck.STOP_UNREADABLE, stop(row(Verdict.CLEAN), unreadable = true))
        assertEquals(ReviewCheck.STOP_UNREADABLE, ReviewCheck.stop(listOf(op), emptyList(), emptyList(), null, unclear = false))
    }

    /** Another device may have sent it by now, so the words for a stopped PSBT never say that it was not sent, nor to pay anew. */
    @Test fun aStoppedPsbtIsNotSaidToBeUnsent() {
        val found = "Do not sign or send this PSBT: a coin in this payment holds or may hold an inscription or runes. " +
            "A device that has this PSBT may already have sent it. Check the wallet's transactions before you pay again."
        val unread = "Do not sign or send this PSBT: the stored coin checks could not be read. Check the wallet's coins again. " +
            "A device that has this PSBT may already have sent it. Check the wallet's transactions before you pay again."
        val held = row(Verdict.INSCRIBED)
        assertEquals(found, ReviewCheck.psbtStop(stop(held)!!))
        assertEquals(found, ReviewCheck.psbtStop(stop(held, unclear = true)!!), "after a try that may have gone out")
        assertEquals(unread, ReviewCheck.psbtStop(stop(held, unreadable = true)!!))
        for(text in listOf(found, unread)) assertTrue(listOf("not sent", "preview").none { text.contains(it, ignoreCase = true) }, text)
        assertTrue(ReviewCheck.STOP_FOUND.startsWith("Not sent: ") && ReviewCheck.STOP_UNREADABLE.startsWith("Not sent: "), "an ordinary payment keeps its words")
    }

    /** The text of the function in WalletRepository.kt that begins with [head], up to the next one. */
    private fun repositoryFunction(head: String): String {
        val text = File("src/main/kotlin/com/sparrowwallet/mobile/WalletRepository.kt").readText()
        assertEquals(2, text.split(head).size, head)
        return head + text.substringAfter(head).substringBefore(" fun ")
    }

    /** Both kinds of payment get the last look in one place: a PSBT is told apart there, and an ordinary payment keeps its words. */
    @Test fun theLastLookKnowsWhichPaymentIsAPsbt() {
        assertTrue("psbt = true" in repositoryFunction("suspend fun finalizeAndBroadcast("), "signed on another device")
        val ordinary = repositoryFunction("suspend fun broadcast(data: VaultData, preview: SendPreview)")
        assertTrue("psbt = false" in ordinary && "psbt = true" !in ordinary, "signed here")
        assertTrue("if(psbt) ReviewCheck.psbtStop(it) else it" in repositoryFunction("private suspend fun broadcastNoted("))
    }

    private val out = "The payment may already have gone out, so check the wallet's transactions first."

    @Test fun aKeptPaymentWithACoinNowHeldIsNotToBeConfirmedAgain() {
        val line = "The coin check has finished: a coin of this payment holds or may hold an inscription or runes. $out Do not confirm it again."
        for(found in listOf(row(Verdict.INSCRIBED), row(Verdict.UNCHECKED, CheckPolicy.MAY_CARRY_RUNES), row(Verdict.UNCHECKED).copy(runes = true))) {
            assertEquals(line, kept(found, row2(Verdict.CLEAN)), "$found")
        }
        assertEquals(line, kept(row(Verdict.CLEAN), row2(Verdict.INSCRIBED)), "a coin that was checked before")
        assertEquals(line, kept(row(Verdict.CLEAN), row2(Verdict.CLEAN), marked = setOf(op)))
    }

    @Test fun aKeptPaymentWithACoinStillNotCheckedSaysSo() {
        val line = "The coin check has finished. ${uncheckedWarning(1)} $out"
        assertEquals(line, kept(row2(Verdict.CLEAN)))
        assertEquals(line, kept(row(Verdict.UNCHECKED, InscriptionTracer.BUDGET_USED), row2(Verdict.CLEAN)))
    }

    @Test fun aKeptPaymentWhoseCoinsAreCheckedSaysNothingWasFound() {
        val line = "The coin check has finished and found nothing on the coins it checked. $out"
        assertEquals(line, kept(row(Verdict.CLEAN), row2(Verdict.CLEAN)))
        assertEquals(line, kept(row(Verdict.CLEAN), row2(Verdict.UNCHECKED, CheckPolicy.MAY_CARRY_RUNES)), "an indexer had cleared it")
        assertEquals(line, kept(row(Verdict.CLEAN), row2(Verdict.INSCRIBED), held = listOf(op2)), "the user included it")
    }

    /** The wait, the coins, the decision, in that order; a kept preview keeps its error and says what was found. */
    @Test fun theSendScreenWaitsReadsAndThenDecides() {
        val source = java.io.File("src/main/kotlin/com/sparrowwallet/mobile/MainActivity.kt").readText()
        val effect = source.substringAfter("val checked = reviewPass(").substringBefore("ScreenColumn {")
        val order = listOf("readWhenIdle(", "snapshotFlow { busy }.first { !it }", "repo.sendCoins(", "ReviewCheck.afterCheck(preview === p, sentTxid != null, movedOn, p.handOver)",
            "AfterCheck.REBUILD ->", "preview = null", "buildPreview(error)").map { effect.indexOf(it) }
        assertTrue(order.all { it >= 0 } && order == order.sorted(), "$order")
        val kept = effect.substringAfter("AfterCheck.KEEP ->").substringBefore("AfterCheck.REBUILD ->")
        assertTrue("repo.keptReview(data, p)" in kept && "reviewCoins = emptyList()" in kept)
        assertFalse("error =" in effect, "the error line stays")
    }

    private class Wallet(var rows: Map<String, InscriptionCheck> = emptyMap(), var busy: Boolean = false) {
        var runs = 0
        var waits = 0
        val shown = ArrayList<List<ReviewStep>>()
        var onRun: () -> Unit = {}
    }

    private fun pass(w: Wallet, tried: MutableSet<String>, deeper: Boolean = true) = runBlocking {
        reviewPass(listOf(op), tried, Coin.DOGECOIN, deeper, rows = { w.rows }, busy = { w.busy },
            startRun = { w.runs++; w.busy = true; w.onRun() }, awaitIdle = { w.waits++; w.busy = false },
            show = { coins -> w.shown.add(coins.map { it.step }) })
    }

    @Test fun aPassStartsTheCheckWaitsForItAndAsksForANewPreview() {
        val w = Wallet()
        val tried = HashSet<String>()
        assertTrue(pass(w, tried), "a check ended that the preview has not seen")
        assertEquals(1, w.runs)
        assertEquals(1, w.waits)
        assertEquals(listOf(listOf(ReviewStep.RUN)), w.shown)
        assertEquals(setOf(op), tried)
    }

    /** The new preview's pass finds the coin still unchecked: it starts nothing and keeps the preview, so nothing loops. */
    @Test fun theSameCoinIsNotCheckedTwiceInAVisit() {
        val w = Wallet()
        val tried = HashSet<String>()
        pass(w, tried)
        assertFalse(pass(w, tried))
        assertEquals(1, w.runs)
        assertEquals(1, w.waits)
        assertEquals(listOf(ReviewStep.NONE), w.shown.last())
    }

    @Test fun aRunAlreadyGoingIsWaitedForWithoutStartingAnother() {
        val w = Wallet(busy = true)
        val tried = HashSet<String>()
        assertTrue(pass(w, tried))
        assertEquals(0, w.runs)
        assertEquals(1, w.waits)
        assertEquals(emptySet(), tried, "waiting for someone else's run is not this coin's attempt")
    }

    @Test fun aCoinOnlyTheDeeperCheckCanSettleStartsNothing() {
        val w = Wallet(rows = mapOf(op to row(Verdict.UNCHECKED, InscriptionTracer.BUDGET_USED)))
        assertFalse(pass(w, HashSet()))
        assertEquals(0, w.runs)
        assertEquals(0, w.waits)
        assertEquals(listOf(listOf(ReviewStep.DEEPER)), w.shown)
    }
}
