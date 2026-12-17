package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.crypto.track.InscriptionTracer
import com.sparrowwallet.mobile.crypto.track.Verdict
import com.sparrowwallet.mobile.electrum.inscriptions.InscriptionCheck
import com.sparrowwallet.mobile.electrum.inscriptions.TrackerRun
import kotlinx.coroutines.runBlocking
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
        val rebuilt = effect.indexOf("buildPreview()")
        assertTrue(dropped >= 0 && rebuilt > dropped, "the review's effect builds the new preview without dropping the old one first")
        assertTrue(effect.indexOf("repo.sendCoins(") in 0 until dropped, "the coin notices are read again before the preview is dropped")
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
