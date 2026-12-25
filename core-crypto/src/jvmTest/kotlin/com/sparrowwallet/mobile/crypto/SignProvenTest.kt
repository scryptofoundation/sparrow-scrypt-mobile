package com.sparrowwallet.mobile.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** [TxBuilder.signProven] signs only when every coin is what the transaction that made it says. */
class SignProvenTest {
    private val params = ChainParams.of(Coin.LITECOIN, Network.MAINNET)
    private val master = HDKey.fromSeed(Bip39.seed(
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", ""))
    private val types = listOf(ScriptType.P2PKH, ScriptType.P2SH_P2WPKH, ScriptType.P2WPKH, ScriptType.P2TR)
    private val dest = Scripts.p2wpkhOutput(master.derivePath("m/84'/2'/1'/0/0").pubKey)

    private fun key(index: Int) = master.derivePath("m/84'/2'/0'/0/$index")

    private fun earlier(index: Int, type: ScriptType): Tx = Tx(2, listOf(TxInput("ab".repeat(32), index.toLong())),
        listOf(TxOutput(5_000_000, dest), TxOutput(10_000_000, Scripts.outputScript(key(index).pubKey, type))))

    private fun coin(index: Int, type: ScriptType, prevTx: ByteArray? = earlier(index, type).serialize(), txid: String = earlier(index, type).txid(),
                     vout: Long = 1, value: Long = 10_000_000, owner: HDKey = key(index)) = SpendableInput(txid, vout, value, owner, type, prevTx)

    private fun unsigned(vararg coins: SpendableInput): UnsignedBuild =
        TxBuilder.buildUnsigned(coins.toList(), dest, 0, 10, dest, sendMax = true, params = params, keepOrder = true)

    private fun untouched(build: UnsignedBuild) = build.tx.inputs.all { it.scriptSig.isEmpty() && it.witness.isEmpty() }

    @Test fun provenCoinsAreSignedAsBuildSignsThem() {
        for(type in types) {
            val coins = arrayOf(coin(0, type), coin(1, type))
            val built = TxBuilder.signProven(unsigned(*coins), params, null)
            val plain = TxBuilder.build(coins.toList(), dest, 0, 10, dest, sendMax = true, params = params, keepOrder = true, chainTip = null)
            assertEquals(plain.hex(), built.hex())
            assertEquals(listOf(plain.amount, plain.fee, plain.change), listOf(built.amount, built.fee, built.change))
        }
    }

    /** Whatever differs, and wherever the coin stands among the others, no input is signed; the refusal names the coin. */
    @Test fun aCoinThatDiffersLeavesEveryInputUnsigned() {
        for(type in types) {
            val differing = listOf(coin(1, type, prevTx = null), coin(1, type, prevTx = byteArrayOf(1, 2, 3)), coin(1, type, prevTx = earlier(2, type).serialize()),
                coin(1, type, vout = 0), coin(1, type, vout = 2), coin(1, type, vout = -1), coin(1, type, vout = 1L shl 32),
                coin(1, type, value = 9_999_999), coin(1, type, value = 10_000_001), coin(1, type, owner = key(2)))
            for(bad in differing) {
                for(build in listOf(unsigned(coin(0, type), bad), unsigned(bad, coin(0, type)))) {
                    val failure = assertFailsWith<UnprovenCoinException> { TxBuilder.signProven(build, params, null) }
                    assertTrue(failure.message!!.startsWith("Coin ${bad.txid}:${bad.vout}: "), failure.message)
                    assertTrue(untouched(build))
                }
            }
        }
    }

    /** The coins proven are the coins the transaction spends, for the fee it says. */
    @Test fun theTransactionMustBeTheCoinsOwn() {
        val type = ScriptType.P2WPKH
        val build = unsigned(coin(0, type))
        val others = listOf(
            UnsignedBuild(build.tx, listOf(coin(1, type)), build.amount, build.fee, build.change, build.coin),
            UnsignedBuild(build.tx, listOf(coin(0, type), coin(1, type)), build.amount, build.fee, build.change, build.coin),
            UnsignedBuild(build.tx, build.inputs, build.amount, build.fee - 1, build.change, build.coin),
            UnsignedBuild(build.tx, build.inputs, build.amount, build.fee, build.change, Coin.DOGECOIN))
        for(other in others) {
            assertFailsWith<IllegalArgumentException> { TxBuilder.signProven(other, params, null) }
            assertTrue(untouched(other))
        }
    }
}
