package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.Coin
import kotlin.test.Test
import kotlin.test.assertEquals

/** A payment to the wallet's own address reads as a transfer, like a bank's between two of one person's accounts. */
class TransferDisplayTest {
    @Test fun aPaymentToYourselfIsATransferNotASend() {
        assertEquals(TxKind.TRANSFER, kindFor(-18_995_086, null, moved = 100_000_000))
        assertEquals("Transfer to yourself", kindTitle(TxKind.TRANSFER))
        assertEquals(TxKind.SENT, kindFor(-118_995_086, null, moved = null))
        assertEquals(TxKind.RECEIVED, kindFor(100_000_000, null, moved = null))
    }

    /** The Move to Private and Move to Public labels the app writes itself still decide. */
    @Test fun aMoveBetweenLayersKeepsItsOwnName() {
        assertEquals(TxKind.MOVE_PRIVATE, kindFor(-500, "Move to Private", moved = 100))
        assertEquals(TxKind.MOVE_PUBLIC, kindFor(-500, "Move to Public", moved = 100))
    }

    @Test fun theRowSaysWhatMovedAndThatTheAmountIsTheFee() {
        assertEquals("1.0 moved", transferNote(100_000_000))
        assertEquals("fee · $0.01", activityFiat(TxKind.TRANSFER, -18_995_086, 0.0443))
        assertEquals("fee", activityFiat(TxKind.TRANSFER, -18_995_086, null))
        assertEquals("$0.04", activityFiat(TxKind.SENT, -100_000_000, 0.0443))
    }

    @Test fun theDetailScreenNamesBothAmounts() {
        assertEquals(listOf("Moved to your own address" to "1.00000000 DOGE", "Network fee" to "0.18995086 DOGE"),
            transferRows(Coin.DOGECOIN, 100_000_000, -18_995_086))
    }
}
