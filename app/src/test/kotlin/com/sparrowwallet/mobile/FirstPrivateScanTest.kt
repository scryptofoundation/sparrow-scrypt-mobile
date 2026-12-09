package com.sparrowwallet.mobile

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** The wait for a wallet's first private coin scan refreshes the private layer alone, and only while it is needed. */
class FirstPrivateScanTest {
    @Test
    fun refreshesThePrivateLayerUntilTheScanCompletes() = runBlocking {
        var rounds = 0
        awaitFirstPrivateScan(complete = { rounds >= 3 }, busy = { false }, intervalMs = 0) { rounds++ }
        assertEquals(3, rounds)
    }

    @Test
    fun doesNothingWhenTheScanIsAlreadyComplete() = runBlocking {
        var rounds = 0
        awaitFirstPrivateScan(complete = { true }, busy = { false }, intervalMs = 0) { rounds++ }
        assertEquals(0, rounds)
    }

    @Test
    fun skipsARoundWhileAFullRefreshRuns() = runBlocking {
        var asked = 0
        var rounds = 0
        // busy on the first two rounds, as when the opening refresh is still running
        awaitFirstPrivateScan(complete = { rounds >= 1 }, busy = { asked++ < 2 }, intervalMs = 0) { rounds++ }
        assertEquals(1, rounds)
        assertEquals(3, asked)
    }

    @Test
    fun givesUpAfterTheRoundLimit() = runBlocking {
        var rounds = 0
        awaitFirstPrivateScan(complete = { false }, busy = { false }, maxPolls = 5, intervalMs = 0) { rounds++ }
        assertEquals(5, rounds)
    }
}
