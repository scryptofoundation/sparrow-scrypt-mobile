package com.sparrowwallet.mobile.electrum

/** A confirmed + unconfirmed balance, in litoshis (1e-8 LTC). */
data class Balance(val confirmed: Long, val unconfirmed: Long) {
    val total: Long get() = confirmed + unconfirmed
}

data class HistoryEntry(val txHash: String, val height: Int)

data class Utxo(val txHash: String, val txPos: Int, val height: Int, val value: Long)

/** One wallet transaction, summarized for the history list. */
data class TxSummary(
    val txid: String,
    val height: Int,          // <= 0 means unconfirmed
    val timestamp: Long?,     // unix seconds, null while unconfirmed
    val delta: Long,          // net litoshis in(+)/out(-) of this wallet
    val confirmations: Int,
    /**
     * Set when the transaction only moved the wallet's own coins: every input spends one of its coins and every output
     * pays one of its addresses, so [delta] is the fee alone. The amount paid to its receive addresses, or the whole of
     * the outputs when none of them is a receive address. Null for any other transaction.
     */
    val movedToSelf: Long? = null
)

/** The indexes of the receive and change addresses a sync found with any history, lowest first. */
data class UsedAddresses(val receive: List<Int>, val change: List<Int>)

/** Everything the Home screen needs from one server round-trip. */
data class WalletSnapshot(
    val balance: Balance,
    val history: List<TxSummary>,
    val firstUnusedReceiveIndex: Int,
    /** The addresses this sync found used, so Send can ask for coins on those alone; null when not known. */
    val used: UsedAddresses? = null,
    /** The transactions of the history that spend one of the coins the sync was asked to look for. */
    val spends: List<WalletSpend> = emptyList()
)

/** A transaction that spends [coins] (outpoints) of the wallet. [height] <= 0 means unconfirmed. */
data class WalletSpend(val txid: String, val height: Int, val coins: List<String>, val outputs: List<TxOut>, val confirmations: Int)
