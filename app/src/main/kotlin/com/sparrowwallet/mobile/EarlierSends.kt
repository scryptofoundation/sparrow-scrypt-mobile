package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.Coin

/**
 * What the Send screen and the external signing screen say and ask about earlier payments that may have gone out. A new
 * payment beside one could pay the same person twice, so it is sent only after the user said that they have checked. The
 * same payment confirmed again cannot, and asks nothing.
 */
internal object EarlierSends {
    const val BOX = "I have checked. Send this payment too."
    private const val CHECK_LIST = "Check the wallet's transactions first."
    const val TWICE = "If you pay the same person again, both payments may go through, and that cannot be undone."
    const val WARNING = "$CHECK_LIST $TWICE"
    const val UNREADABLE = "An earlier payment may have gone out, but its details could not be read on this phone. " +
        "Check the wallet's transactions before you pay again."
    /** Follows [UNREADABLE] for a coin with private payments: one of them may be what could not be read. */
    const val UNREADABLE_PRIVATE = "Private payments sent from this phone are not listed there: ask the receiver."
    const val STILL_OPEN_PRIVATE = "An earlier attempt to send this private payment may have gone out. $ASK_RECEIVER"
    const val STILL_OPEN = "An earlier attempt to send this payment may have gone out. Check the wallet's transactions before you send again."

    /** Stands for the marks that could not be read, among the [ids]. */
    private const val UNKNOWN = "?"

    /** The payments in [marks] that are not the one of [own], and whether some could not be read. */
    fun others(marks: SendMarks, own: HandOver): SendMarks = marks.copy(marks = marks.open.filter { it.id !in own.markIds })

    /** What became of a payment since a yes is news, and asked about again. */
    private fun key(mark: SendMark) = if(mark.end == null) mark.id else "${mark.id} ${mark.end}"

    /** What the user says yes to when they tick the box for [others]. */
    fun ids(others: SendMarks): Set<String> = others.marks.mapTo(HashSet(), ::key).also { if(others.unreadable) it.add(UNKNOWN) }

    /** Those of [others] to ask about: the user has not said yes to them for this payment yet ([seen]). Null when there are none. */
    fun ask(others: SendMarks, seen: Set<String> = emptySet()): SendMarks? =
        SendMarks(others.marks.filter { key(it) !in seen }, others.unreadable && UNKNOWN !in seen).takeIf { it.marks.isNotEmpty() || it.unreadable }

    /** Whether the payment may go on to a server or a signer. [others]: null while they are not known yet. */
    fun mayGoOn(others: SendMarks?, seen: Set<String>, ticked: Boolean): Boolean = others != null && (ticked || ask(others, seen) == null)

    /**
     * One line for each of [others], with what to do about it, and the warning. The wallet's list does not show the private
     * payments the phone sent, and does not say whom a payment that spent the coins paid, so only the other ones are to be
     * looked for there.
     */
    fun lines(others: SendMarks, coin: Coin): List<String> {
        val (askReceiver, public) = others.marks.partition { it.privateFrom != null || it.end == MarkEnd.PRIVATE_SPENT }
        val unreadable = listOfNotNull((if(coin == Coin.LITECOIN) "$UNREADABLE $UNREADABLE_PRIVATE" else UNREADABLE).takeIf { others.unreadable })
        val publicLines = public.map { "An earlier payment of ${what(it, coin)} may have gone out." }
        if(askReceiver.isEmpty() && (unreadable.isEmpty() || coin != Coin.LITECOIN)) return publicLines + unreadable + WARNING
        val askLines = askReceiver.map {
            if(it.end == MarkEnd.PRIVATE_SPENT) "The coins of your earlier payment of ${what(it, coin)} have been spent. Either it went out, " +
                "or a later payment used them. Ask the receiver before you pay again."
            else "An earlier private payment of ${what(it, coin)} may have gone out. This phone does not list the private payments it sends, " +
                "so a missing entry proves nothing. Ask the receiver first."
        }
        //with one the receiver is asked about, or one that may be, each line says for itself where to look
        return publicLines.map { "$it $CHECK_LIST" } + unreadable + askLines + TWICE
    }

    /** What became of the settled ones in [marks], to be said once. */
    fun ended(marks: SendMarks, coin: Coin): List<String> = marks.marks.mapNotNull { mark ->
        when(mark.end) {
            null, MarkEnd.PRIVATE_SPENT, MarkEnd.NOT_SENT -> null
            MarkEnd.OTHER_ID -> "Your earlier payment of ${what(mark, coin)}: This payment went out, under another transaction id."
        }
    }

    private fun what(mark: SendMark, coin: Coin) = "${formatAmountShort(coin, mark.amount)} to ${shortAddress(mark.toAddress)}"

    /**
     * The line that stays while the payment of [own] may already have gone out, whatever else the screen has to say: null
     * when it has not, and where [error] is the send's own message that says so. [private]: it pays out of the private side.
     */
    fun stillOpen(own: HandOver, error: String?, private: Boolean = false): String? =
        (if(private) STILL_OPEN_PRIVATE else STILL_OPEN).takeIf { own.unclear && error !in UNCLEAR_SENTENCES }

    private val UNCLEAR_SENTENCES = (BroadcastFailure.entries - BroadcastFailure.CLEAR -
        setOf(BroadcastFailure.NOT_CONNECTED, BroadcastFailure.NOT_NOTED)).flatMap { listOf(it.sentence, it.privateSentence) }
}
