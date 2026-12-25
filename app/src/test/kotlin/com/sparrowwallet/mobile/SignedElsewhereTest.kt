package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.Bip39
import com.sparrowwallet.mobile.crypto.ChainParams
import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.crypto.HDKey
import com.sparrowwallet.mobile.crypto.Network
import com.sparrowwallet.mobile.crypto.Psbt
import com.sparrowwallet.mobile.crypto.PsbtSigner
import com.sparrowwallet.mobile.crypto.ScriptType
import com.sparrowwallet.mobile.crypto.Scripts
import com.sparrowwallet.mobile.crypto.SpendableInput
import com.sparrowwallet.mobile.crypto.Tx
import com.sparrowwallet.mobile.crypto.TxBuilder
import com.sparrowwallet.mobile.crypto.TxInput
import com.sparrowwallet.mobile.crypto.TxOutput
import com.sparrowwallet.mobile.crypto.UnsignedBuild
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What comes back signed is sent only when it is the payment on the screen. */
class SignedElsewhereTest {
    private val master = HDKey.fromSeed(Bip39.seed(ABANDON))
    private val hardened = 0x80000000L
    private val params = ChainParams.of(Coin.LITECOIN, Network.MAINNET)

    private inner class Wallet(val type: ScriptType) {
        val path = listOf(type.purpose.toLong() + hardened, 2L + hardened, hardened)
        val account = path.fold(master) { key, child -> key.deriveChild(child) }
        val change = account.deriveChild(1).deriveChild(0)
        val inputs = listOf(0L, 1L).map { index ->
            val key = account.deriveChild(0).deriveChild(index)
            val funding = Tx(2, listOf(TxInput((if(index == 0L) "aa" else "bb").repeat(32), 0)), listOf(TxOutput(3_000_000, script(key))))
            SpendableInput(funding.txid(), 0, 3_000_000, key, type, funding.serialize())
        }
        val build = TxBuilder.buildUnsigned(inputs, script(account.deriveChild(0).deriveChild(9)), 4_000_000, 2, script(change), params = params)

        fun script(key: HDKey) = Scripts.outputScript(key.pubKey, type)

        fun psbt(tx: Tx = build.tx, spending: List<SpendableInput> = build.inputs): String = Psbt.toBase64(Psbt.create(
            UnsignedBuild(tx, spending, build.amount, build.fee, build.change, build.coin), master.fingerprint,
            pathFor = { input -> path + listOf(0L, if(input.key.pubKey.contentEquals(inputs[0].key.pubKey)) 0L else 1L) }))

        fun signed(psbt: String): String =
            Psbt.toBase64(PsbtSigner.sign(Psbt.parse(Psbt.fromBase64(psbt)), master, params, path, type, chainTip = null))
    }

    private fun shown(psbt: String, blob: ByteArray? = null) = WalletRepository.UnsignedSendPreview("to", 4_000_000, 500, 2, null, psbt, blob)

    @Test fun thePaymentShownIsSentForEveryAddressType() {
        for(type in ScriptType.entries) {
            val w = Wallet(type)
            val tx = signedElsewhere(shown(w.psbt()), w.signed(w.psbt()))
            assertTrue(samePayment(w.build.tx, tx), "$type")
            assertTrue(tx.inputs.all { it.witness.isNotEmpty() || it.scriptSig.isNotEmpty() }, "$type: with its signatures")
            assertEquals(txidKnownBeforeSigning(type.name), tx.txid() == Tx(2, w.build.tx.inputs.map { TxInput(it.prevTxid, it.vout, it.sequence) },
                w.build.tx.outputs).txid(), "$type: signing changes the id of some")
        }
    }

    @Test fun aPegInGetsItsPrivatePartBack() {
        val w = Wallet(ScriptType.P2WPKH)
        val blob = byteArrayOf(1, 2, 3)
        assertContentEquals(blob, signedElsewhere(shown(w.psbt(), blob), w.signed(w.psbt())).mwebExtension)
    }

    @Test fun anyOtherPaymentIsRefused() {
        val w = Wallet(ScriptType.P2WPKH)
        val tx = w.build.tx
        val (pays, change) = tx.outputs
        val (first, second) = tx.inputs
        fun outputs(vararg outputs: TxOutput) = Tx(tx.version, tx.inputs, outputs.toList(), tx.locktime)
        fun inputs(vararg inputs: TxInput) = Tx(tx.version, inputs.toList(), tx.outputs, tx.locktime)
        val both = w.build.inputs
        val others = listOf(
            Triple("receiver", outputs(TxOutput(pays.value, change.script), change), both),
            Triple("amount", outputs(TxOutput(pays.value + 1, pays.script), TxOutput(change.value - 1, change.script)), both),
            Triple("fee", outputs(pays, TxOutput(change.value - 1_000, change.script)), both),
            Triple("one more output", outputs(pays, TxOutput(change.value - 600, change.script), TxOutput(600, pays.script)), both),
            Triple("outputs in another order", outputs(change, pays), both),
            Triple("one input less", inputs(first), both.take(1)),
            Triple("inputs in another order", inputs(second, first), both.reversed()),
            Triple("sequence", inputs(TxInput(first.prevTxid, first.vout, 0xFFFFFFFEL), second), both),
            Triple("version", Tx(1, tx.inputs, tx.outputs, tx.locktime), both),
            Triple("lock time", Tx(tx.version, tx.inputs, tx.outputs, 500_000), both)
        )
        val screen = shown(w.psbt()).apply { handOver.unclear = true }
        for((what, other, spending) in others) {
            val e = assertFailsWith<IllegalArgumentException>(what) { signedElsewhere(screen, w.signed(w.psbt(other, spending))) }
            assertEquals(OTHER_PAYMENT, e.message, what)
            assertTrue(screen.handOver.unclear, "$what: what is known of the payment stays")
        }
        assertFalse(samePayment(tx, inputs(TxInput(first.prevTxid, first.vout + 1), second)), "another output of the same transaction")
        assertTrue(samePayment(tx, signedElsewhere(screen, w.signed(w.psbt()))), "the right one still goes")
    }
}
