package com.sparrowwallet.mobile.crypto

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Dogecoin mainnet dunestones under vectors/dunes, the same files as drongo's test resources, by txid. */
val DUNE_FIXTURES = listOf(
    "etching-billiondollardog.txt" to "cd0a877ea83f338b74c4f11d9be0104396bd6a357c0d05cf79318d758a42a570",
    "transfer-onedunelambo.txt" to "c04c331cff2af09baf4adf56cda4da6aa9733b4dac05e7ff18f4651cc7564a97"
)

/** The transaction in a vectors/dunes fixture: its one line that is not a # comment. */
fun dunesFixture(name: String, vectors: String = "../vectors"): RawTx.Parsed =
    RawTx.parse(File("$vectors/dunes/$name").readLines().single { it.isNotBlank() && !it.startsWith("#") }.trim().hexToBytes())

class CarrierScanTest {
    // Litecoin mainnet d61bf79134486f169c0e719fca6b76a8b34bb9413d54ebfdbff605289cb12fa5, a plain 1-in 2-out payment
    private val plainLtc = "02000000000101878a9c672c7b4d9ca186c3cbf6d3b045b592e8a1f7d3c5650d394291cd02fad30100000000fdffffff02141607" +
        "0400000000160014248050c08b32ad37711a73e3b237e4af914a71bcf45303a304000000160014accd53bf99da0a8241a53f570f570395b8b4146d0247" +
        "3044022018d94b3d4367acccf4bd8ab6965289ebd0b209d15ed6585ae974093e0dba1ca902206be66fc371eff5ecc273984c7d75731b2778ead7f818be" +
        "494ee5395fbfad0e3a012102a709654305b6593a2b92c6430365c9b12e29410a69c2763b47fbf79a6c16cffa0dec3000"

    /** The same real transactions drongo's CarrierScanTest reads, so both apps flag the same coins. */
    @Test
    fun mainnetVectorsMarkTheirOutputs() {
        val vectors = File("../vectors/carrier-vectors.txt").readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split(" ") }
        assertEquals(10, vectors.size)
        for((coin, kind, txid, marks, hex) in vectors) {
            val tx = RawTx.parse(hex.hexToBytes())
            assertEquals(txid, tx.txid, "$coin $kind")
            assertEquals(marks.toBoolean(), CarrierScan.marksOutputs(tx), "$coin $kind")
            if(marks.toBoolean()) {
                assertTrue(CarrierScan.mayCarry(Coin.valueOf(coin), tx, 0, tx.outputs[0].value) || tx.outputs[0].script[0] == 0x6a.toByte(), "$coin $kind")
            }
        }
    }

    @Test
    fun plainPaymentIsClean() {
        val tx = RawTx.parse(plainLtc.hexToBytes())
        assertFalse(CarrierScan.marksOutputs(tx))
        tx.outputs.forEachIndexed { i, out -> assertFalse(CarrierScan.mayCarry(Coin.LITECOIN, tx, i, out.value)) }
    }

    @Test
    fun opReturnOutputNeverCarries() {
        val runes = File("../vectors/carrier-vectors.txt").readLines().first { it.startsWith("LITECOIN runestone") }.split(" ")[4]
        val tx = RawTx.parse(runes.hexToBytes())
        assertFalse(CarrierScan.mayCarry(Coin.LITECOIN, tx, 0, 0))
        assertTrue(CarrierScan.mayCarry(Coin.LITECOIN, tx, 1, tx.outputs[1].value))
        assertTrue(CarrierScan.mayCarry(Coin.LITECOIN, tx, 2, tx.outputs[2].value))
    }

    /**
     * Real Dogecoin dunestones (drongo's fixtures, each with the explorer URL it can be read from): every output but the
     * OP_RETURN may carry dunes, on every coin and whatever its value. Output 2 of the etching and output 4 of the
     * transfer are change, not postage, so only the dune rule holds them.
     */
    @Test
    fun realDunestonesMarkEveryOutputButTheOpReturn() {
        for((name, txid) in DUNE_FIXTURES) {
            val tx = dunesFixture(name)
            assertEquals(txid, tx.txid, name)
            assertTrue(CarrierScan.hasDunestone(tx), name)
            assertFalse(CarrierScan.hasRunestone(tx), name)
            assertTrue(CarrierScan.writesTokens(tx), name)
            assertTrue(CarrierScan.marksOutputs(tx), name)
            for(coin in Coin.entries) {
                tx.outputs.forEachIndexed { i, out ->
                    assertEquals(out.script[0] != 0x6a.toByte(), CarrierScan.mayCarry(coin, tx, i, out.value), "$name $coin output $i")
                }
            }
        }
        for((name, change) in listOf("etching-billiondollardog.txt" to 2, "transfer-onedunelambo.txt" to 4)) {
            val tx = dunesFixture(name)
            assertEquals(tx.outputs.size - 1, change, name)
            for(coin in listOf(Coin.DOGECOIN, Coin.PEPECOIN, Coin.JUNKCOIN)) {
                assertFalse(tx.outputs[change].value in CarrierScan.postage(coin), "$name output $change is not postage")
                assertFalse(CarrierScan.mayCarry(coin, null, change, tx.outputs[change].value), "$name: the value alone does not flag it")
                assertTrue(CarrierScan.mayCarry(coin, tx, change, tx.outputs[change].value), "$name $coin change")
            }
        }
    }

    /**
     * The forms drongo's CarrierScan.hasDunestone recognises: OP_RETURN then a one-byte push of "D" (whatever follows), or a
     * dunestone ord-with-dunes reads (Dunestone.decode), which also accepts a non-minimal push of "D". Each output is read
     * only as far as that search needs, and a script error in what it reads hides a non-minimal one.
     */
    @Test
    fun dunestoneFormsAreTheDesktops() {
        val p2pkh = "76a914" + "11".repeat(20) + "88ac"
        val found = listOf(
            listOf(p2pkh, "6a0144"), listOf(p2pkh, "6a014400"), listOf(p2pkh, "6a014404"), listOf("04", "6a014400"),
            listOf(p2pkh, "6a4c0144"), listOf(p2pkh, "6a4c014400"), listOf(p2pkh, "6a4d010044"), listOf(p2pkh, "6a4e0100000044"),
            listOf(p2pkh, "6a4e01000000440102"),
            //an output the search reads only one or two instructions of is not read past them
            listOf("5104", "6a4c0144"), listOf(p2pkh, "6a014504", "6a4c0144")
        )
        for(scripts in found) {
            val tx = withOutputs(scripts)
            assertTrue(CarrierScan.hasDunestone(tx), "$scripts")
            assertTrue(CarrierScan.marksOutputs(tx), "$scripts")
            scripts.forEachIndexed { i, script ->
                assertEquals(!script.startsWith("6a"), CarrierScan.mayCarry(Coin.DOGECOIN, tx, i, 5_000_000), "$scripts output $i")
            }
        }
        val notFound = listOf(
            listOf(p2pkh), listOf(p2pkh, "6a"), listOf(p2pkh, "6a04deadbeef"), listOf(p2pkh, "6a0145"), listOf(p2pkh, "6a014500"),
            //a longer first push starting with "D", or "D" as a bare opcode position
            listOf(p2pkh, "6a024400"), listOf(p2pkh, "6a4c024400"), listOf(p2pkh, "6a0044"), listOf(p2pkh, "516a0144"),
            //a script error before the dunestone, in its "D" push, or in its own later pushes
            listOf("04", "6a4c0144"), listOf(p2pkh, "6a0201", "6a4c0144"), listOf(p2pkh, "6a4c01"), listOf(p2pkh, "6a4c014404"),
            listOf(p2pkh, "6a4d0100")
        )
        for(scripts in notFound) {
            val tx = withOutputs(scripts)
            assertFalse(CarrierScan.hasDunestone(tx), "$scripts")
            assertFalse(CarrierScan.marksOutputs(tx), "$scripts")
            assertFalse(CarrierScan.mayCarry(Coin.DOGECOIN, tx, 0, 5_000_000), "$scripts")
        }
    }

    /** A runestone still marks its transaction's outputs as before, and is not a dunestone. */
    @Test
    fun runestoneIsNotADunestone() {
        val tx = withOutputs(listOf("76a914" + "11".repeat(20) + "88ac", "6a5d00"))
        assertTrue(CarrierScan.hasRunestone(tx))
        assertFalse(CarrierScan.hasDunestone(tx))
        assertTrue(CarrierScan.writesTokens(tx))
        assertTrue(CarrierScan.mayCarry(Coin.LITECOIN, tx, 0, 5_000_000))
        assertFalse(CarrierScan.mayCarry(Coin.LITECOIN, tx, 1, 0))
    }

    private fun withOutputs(scripts: List<String>) =
        RawTx.Parsed("00".repeat(32), scripts.map { TxOutput(if(it.startsWith("6a")) 0 else 5_000_000, it.hexToBytes()) })

    /** An inscription passed on by others leaves no trace in the delivering transaction: its usual value is the hint. */
    @Test
    fun postageValues() {
        assertTrue(CarrierScan.mayCarry(Coin.LITECOIN, null, 0, 10_000))
        assertTrue(CarrierScan.mayCarry(Coin.DOGECOIN, null, 0, 100_000))
        assertTrue(CarrierScan.mayCarry(Coin.PEPECOIN, null, 0, 100_000))
        assertTrue(CarrierScan.mayCarry(Coin.JUNKCOIN, null, 0, 100_000))
        assertTrue(CarrierScan.mayCarry(Coin.BELLSCOIN, null, 0, 1_000))
        assertTrue(CarrierScan.mayCarry(Coin.BELLSCOIN, null, 0, 100_000))
        assertFalse(CarrierScan.mayCarry(Coin.LITECOIN, null, 0, 100_000))
        assertFalse(CarrierScan.mayCarry(Coin.LUCKYCOIN, null, 0, 100_000))
        assertFalse(CarrierScan.mayCarry(Coin.DINGOCOIN, null, 0, 100_000_000))
    }
}
