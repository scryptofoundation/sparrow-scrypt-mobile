package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.crypto.track.InscriptionTracer
import com.sparrowwallet.mobile.crypto.track.Verdict
import com.sparrowwallet.mobile.electrum.inscriptions.CheckPolicy
import com.sparrowwallet.mobile.electrum.inscriptions.InscriptionCheck
import com.sparrowwallet.mobile.electrum.inscriptions.TrackerRun

/** What the payment review does about one coin the payment spends that has no standing inscription check. */
internal enum class ReviewStep {
    /** A check is going or queued for the wallet: wait for it. */
    WAIT,
    /** Start the wallet's ordinary check: the coin has no result, or its last one was cut short. */
    RUN,
    /** Only the deeper check can settle it. That costs up to a thousand server lookups, so the user starts it. */
    DEEPER,
    /** Nothing more to try: say why. */
    NONE
}

/** What the review does with its preview when a check ended and nothing else is running (see [ReviewCheck.afterCheck]). */
internal enum class AfterCheck {
    /** It is not this review's any more: sent, handed on as a PSBT, edited or built anew. */
    NOTHING,
    /** It may have gone out: it stays as it is, with [ReviewCheck.kept] beside it. */
    KEEP,
    /** It is built again with the checks as they are now. */
    REBUILD
}

/** One such coin: what the review does about it, and why it is unchecked, in the app's own words. */
internal data class ReviewCoin(val outpoint: String, val step: ReviewStep, val reason: String)

/**
 * The payment review checks the coins it spends instead of only saying they were not checked. A preview holds a signed
 * transaction, so a check that ends after it was built never changes what the review shows: the preview is built again
 * ([reviewPass] says when). Each coin gets one attempt a visit, so a coin that cannot be settled does not loop. The user
 * can send at any point: an unchecked coin is a warning, never a block.
 */
internal object ReviewCheck {
    const val ALL_CHECKED = "Coin check finished: this payment uses only checked coins."
    const val CHECK_DEEPER_NOW = "Check deeper now"

    /**
     * What becomes of the preview the pass looked at, once a check has ended and no send or build is running. [same]: it
     * still shows; [sent]; [movedOn]: its PSBT was handed on. One that may have gone out ([handOver]) is never built
     * again: the new one could spend other coins and pay a second time.
     */
    fun afterCheck(same: Boolean, sent: Boolean, movedOn: Boolean, handOver: HandOver): AfterCheck = when {
        !same || sent || movedOn -> AfterCheck.NOTHING
        handOver.unclear -> AfterCheck.KEEP
        else -> AfterCheck.REBUILD
    }

    /**
     * The review's line in the place of [note] for a preview that stays ([AfterCheck.KEEP]): what is known of its coins by
     * the stored [rows] and the outpoints an indexer [marked]. From memory, as the server may list the coins as spent by
     * now. A coin that was checked when the payment was built may have been cleared of "may carry runes" by an indexer, so
     * for it only a find counts. A coin the user included as held is no news.
     */
    fun kept(preview: WalletRepository.SendPreview, rows: Collection<InscriptionCheck>, marked: Set<String>): String {
        val checks = rows.associateBy { it.outpoint }
        if(found(preview.inputs, preview.uncheckedInputs, preview.heldInputs, checks, marked)) {
            return "The coin check has finished: a coin of this payment holds or may hold an inscription or runes. $MAY_BE_OUT " +
                "Do not confirm it again."
        }
        val open = preview.uncheckedInputs.count { coinState(checks[it], null, localMayCarry = false, hasAnyResults = true) != CoinState.CLEAN }
        return if(open == 0) "The coin check has finished and found nothing on the coins it checked. $MAY_BE_OUT"
            else "The coin check has finished. ${uncheckedWarning(open)} $MAY_BE_OUT"
    }

    /** Whether a coin of a payment is known by now to hold something, by the rules of [kept]. */
    private fun found(inputs: List<String>, unchecked: List<String>, held: List<String>, checks: Map<String, InscriptionCheck>, marked: Set<String>): Boolean =
        (inputs.toSet() + unchecked - held.toSet()).any { op ->
            val row = checks[op]
            op in marked || (row != null && (row.verdict == Verdict.INSCRIBED || row.runes ||
                (op in unchecked && row.reason == CheckPolicy.MAY_CARRY_RUNES)))
        }

    const val STOP_FOUND = "Not sent: a coin in this payment holds or may hold an inscription or runes. Go back and preview the payment again."
    const val STOP_FOUND_UNCLEAR = "Not sent again: a coin in this payment holds an inscription. The first try may already have gone out. " +
        "Check the wallet's transactions before you pay again."
    const val STOP_UNREADABLE = "Not sent: the stored coin checks could not be read. Check the wallet's coins again, then preview the payment again."

    /**
     * The last look right before a payment goes to a server: why it stops, or null. [snapshot] holds the stored results as
     * they are now, null when they could not be read; [unclear]: the payment may have gone out before.
     */
    fun stop(inputs: List<String>, unchecked: List<String>, held: List<String>, snapshot: InscriptionChecker.SendSnapshot?, unclear: Boolean): String? = when {
        snapshot == null || snapshot.unreadable -> STOP_UNREADABLE
        !found(inputs, unchecked, held, snapshot.rows.orEmpty(), snapshot.marks.keys) -> null
        unclear -> STOP_FOUND_UNCLEAR
        else -> STOP_FOUND
    }

    /**
     * [stop]'s answer for a PSBT: another device may have it, and may send it without this app hearing of it. So nothing says
     * that it was not sent, or to put the payment together again.
     */
    fun psbtStop(stop: String): String = "Do not sign or send this PSBT: " + when(stop) {
        STOP_FOUND, STOP_FOUND_UNCLEAR -> "a coin in this payment holds or may hold an inscription or runes."
        else -> "the stored coin checks could not be read. Check the wallet's coins again."
    } + " A device that has this PSBT may already have sent it. Check the wallet's transactions before you pay again."

    private const val MAY_BE_OUT = "The payment may already have gone out, so check the wallet's transactions first."

    /** What to do about a coin with the stored [row] (null: none). [tried]: it has had its attempt this visit. */
    fun step(row: InscriptionCheck?, busy: Boolean, tried: Boolean, coin: Coin, deeperAllowed: Boolean): ReviewStep = when {
        busy -> ReviewStep.WAIT
        tried -> ReviewStep.NONE
        row == null -> ReviewStep.RUN
        row.verdict == Verdict.UNCHECKED && CollectiblesModel.canCheckDeeper(row.reason ?: "", coin) ->
            if(deeperAllowed) ReviewStep.DEEPER else ReviewStep.NONE
        //a result that stands as Unchecked while its block is the coin's: tracing it again says the same
        TrackerRun.deadEnd(row) -> ReviewStep.NONE
        retryable(row) -> ReviewStep.RUN
        else -> ReviewStep.NONE
    }

    /**
     * Why the coin is unchecked, to follow "…for inscriptions: ". Always one of these sentences: a row's own reason can
     * carry a server's text, which the review never shows.
     */
    fun reason(row: InscriptionCheck?): String {
        val said = row?.reason
        return when {
            row == null -> "it has not been checked yet"
            row.verdict == Verdict.CLEAN && !row.proven -> "its block could not be read from the server"
            said == InscriptionTracer.BUDGET_USED -> "its history is too long for the quick check"
            said == InscriptionTracer.FEES_NEED_DEEPER -> "its history runs through a miner's coin, which only the deeper check follows"
            said == InscriptionTracer.DOES_NOT_ADD_UP -> "its history runs through a miner's coin whose amounts do not add up"
            said == TrackerRun.TIME_UP -> "the check ran out of time"
            said != null && said.startsWith(InscriptionTracer.SERVER_ERROR_PREFIX) -> "the server could not be asked"
            said == InscriptionTracer.HEIGHT_UNKNOWN -> "the server did not say which block it is in"
            said == InscriptionChecker.LOST_REASON -> "its earlier result was lost"
            said == CheckPolicy.MAY_CARRY_RUNES -> "it may carry runes"
            else -> "the check could not finish"
        }
    }

    /**
     * The review's line about the payment's unchecked coins. [coins] is the last pass's view of them, empty before the
     * first pass has looked ([count] then words the old warning); [progress] the wallet's running check.
     */
    fun note(coins: List<ReviewCoin>, count: Int, progress: Pair<Int, Int>?): String {
        if(coins.isEmpty()) {
            return uncheckedWarning(count)
        }
        val many = "${coins.size} ${if(coins.size == 1) "coin" else "coins"}"
        val why = coins.map { it.reason }.distinct().joinToString("; ")
        return when {
            coins.any { it.step == ReviewStep.WAIT || it.step == ReviewStep.RUN } ->
                "Checking $many this payment uses for inscriptions" +
                    (progress?.let { " (${it.first} of ${it.second} coins)" } ?: "") + ". Wait for the result, or send now."
            coins.any { it.step == ReviewStep.DEEPER } ->
                "This payment uses $many that ${if(coins.size == 1) "has" else "have"} not been checked for inscriptions: $why. " +
                    "A deeper check can take a few minutes."
            else -> "This payment uses $many that could not be checked for inscriptions: $why."
        }
    }
}

/**
 * One pass over a preview's unchecked [outpoints]: says what is known of each ([show]), waits for a check already going
 * for the wallet, or starts the wallet's check for the coins that need one and have not had their attempt ([tried], kept
 * by the caller for the visit) and waits for it. Returns true when a check ended that the preview has not seen, so the
 * preview must be built again; false when nothing was run or waited for. Waiting for someone else's run is not a coin's
 * attempt. Cancelling the pass stops the wait only: the run is the app's.
 */
internal suspend fun reviewPass(outpoints: List<String>, tried: MutableSet<String>, coin: Coin, deeperAllowed: Boolean,
                                rows: suspend () -> Map<String, InscriptionCheck>, busy: () -> Boolean,
                                startRun: () -> Unit, awaitIdle: suspend () -> Unit,
                                show: (List<ReviewCoin>) -> Unit): Boolean {
    val stored = rows()
    val going = busy()
    val coins = outpoints.map { op ->
        ReviewCoin(op, ReviewCheck.step(stored[op], going, op in tried, coin, deeperAllowed), ReviewCheck.reason(stored[op]))
    }
    show(coins)
    if(coins.any { it.step == ReviewStep.WAIT }) {
        awaitIdle()
        return true
    }
    val toRun = coins.filter { it.step == ReviewStep.RUN }
    if(toRun.isEmpty()) {
        return false
    }
    tried += toRun.map { it.outpoint }
    startRun()
    awaitIdle()
    return true
}

/**
 * What [read] gives once nothing is running ([awaitIdle]). What begins during the read ([busy]) is waited for too, and
 * then it is read again, so the caller decides on the state after both. Cancelling it ends the wait.
 */
internal suspend fun <T> readWhenIdle(awaitIdle: suspend () -> Unit, busy: () -> Boolean, read: suspend () -> T?): T? {
    while(true) {
        awaitIdle()
        val got = read()
        if(!busy()) return got
    }
}
