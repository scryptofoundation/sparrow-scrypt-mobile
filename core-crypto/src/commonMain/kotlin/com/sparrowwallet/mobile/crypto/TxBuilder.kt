package com.sparrowwallet.mobile.crypto

import kotlin.math.ceil

/**
 * A utxo the wallet can spend, paired with the key that owns it and the wallet's script type.
 * [prevTx] is the serialized transaction that created it, for a PSBT's signer (Legacy needs it).
 */
class SpendableInput(
    val txid: String, // display (big-endian) hex
    val vout: Long,
    val value: Long,  // smallest units (litoshis, sats)
    val key: HDKey,
    val scriptType: ScriptType,
    val prevTx: ByteArray? = null
) {
    /**
     * Compares the coin with [prevTx], the transaction that made it: its txid, the output number, the amount, and the
     * script, which must be the one [key] is paid at under [scriptType]. Throws [UnprovenCoinException] when anything
     * differs or [prevTx] is missing. This holds for every script type.
     */
    fun requireProven() {
        val raw = prevTx ?: throw UnprovenCoinException(this, "its transaction is missing")
        val tx = try {
            RawTx.parse(raw)
        } catch(e: Exception) {
            throw UnprovenCoinException(this, "its transaction cannot be read")
        }
        if(!tx.txid.equals(txid, ignoreCase = true)) {
            throw UnprovenCoinException(this, "its transaction has another id")
        }
        if(vout < 0 || vout >= tx.outputs.size) {
            throw UnprovenCoinException(this, "its transaction has no such output")
        }
        val output = tx.outputs[vout.toInt()]
        if(output.value != value) {
            throw UnprovenCoinException(this, "its transaction has another amount")
        }
        if(!output.script.contentEquals(Scripts.outputScript(key.pubKey, scriptType))) {
            throw UnprovenCoinException(this, "its transaction has another script")
        }
    }
}

/** A coin that is not what the transaction that made it says (see [SpendableInput.requireProven]); it names the coin. */
class UnprovenCoinException(coin: SpendableInput, reason: String) : IllegalArgumentException("Coin ${coin.txid}:${coin.vout}: $reason")

class BuiltTx(val tx: Tx, val amount: Long, val fee: Long, val change: Long) {
    val vsize: Int get() {
        val base = tx.serialize(false).size
        val total = tx.serialize(true).size
        return (base * 3 + total + 3) / 4
    }
    fun hex(): String = tx.serialize().toHex()
}

/** The same selection as [BuiltTx] but left unsigned, for the PSBT / external-signer flow. */
class UnsignedBuild(
    val tx: Tx,
    val inputs: List<SpendableInput>,
    val amount: Long,
    val fee: Long,
    val change: Long,
    /** The coin it spends, marked in the PSBT made from it. */
    val coin: Coin
) {
    /**
     * What the fee comes to per estimated vbyte once signed. Above the rate asked for where the coin charges
     * whole kilobytes (Dingocoin), so it agrees with what a signer's review shows.
     */
    val paidFeeRate: Long
        get() = fee / TxBuilder.estimateVsize(inputs.map { it.scriptType }, tx.outputs.map { it.script.size })

    /** The same build with each coin's transaction as [prevTx] gives it. */
    fun withPrevTxs(prevTx: (SpendableInput) -> ByteArray?): UnsignedBuild =
        UnsignedBuild(tx, inputs.map { SpendableInput(it.txid, it.vout, it.value, it.key, it.scriptType, prevTx(it)) }, amount, fee, change, coin)
}

/**
 * Builds and signs a single-key spend on any coin: largest-first coin selection, fee from a
 * rate against the estimated vsize (charged on the coin's fee size, whole kilobytes on
 * Dingocoin), change back to the wallet (dropped into the fee when below the coin's dust
 * limit). Signing goes through [InputSigner], verified byte-for-byte against desktop drongo
 * in SignedTxCoinParityTest and TxParityTest.
 */
object TxBuilder {
    /** Litecoin's dust limit, for the call sites that predate the coin axis. */
    const val DUST_LIMIT = 546L

    /**
     * Selects, assembles and signs without comparing the coins with their transactions: for tests. The app signs with
     * [signProven]. [chainTip] is the tip of the chain the transaction is meant for, as the wallet's
     * own server gave it (null: not known); with [params] it says which signature hash the chain takes
     * ([ChainSig.of]). The caller always says it.
     */
    fun build(
        candidates: List<SpendableInput>,
        destScript: ByteArray,
        amount: Long,
        feeRatePerVb: Long,
        changeScript: ByteArray,
        sendMax: Boolean = false,
        params: ChainParams,
        keepOrder: Boolean = false,
        chainTip: Long?
    ): BuiltTx {
        val unsigned = buildUnsigned(candidates, destScript, amount, feeRatePerVb, changeScript, sendMax, params, keepOrder)
        return sign(unsigned, ChainSig.of(params, chainTip))
    }

    /**
     * Signs [unsigned] once every one of its coins is proven by the transaction that made it
     * ([SpendableInput.requireProven]); before that no input is signed. The transaction must spend exactly those coins,
     * and its fee must be what they hold less what it pays. [chainTip] as for [build].
     */
    fun signProven(unsigned: UnsignedBuild, params: ChainParams, chainTip: Long?): BuiltTx {
        val inputs = unsigned.inputs
        require(inputs.isNotEmpty() && unsigned.coin == params.coin) { "Not a transaction of ${params.coin.displayName}" }
        require(inputs.all { it.scriptType == inputs[0].scriptType }) { "All inputs must share the wallet's script type" }
        require(unsigned.tx.inputs.map { it.prevTxid to it.vout } == inputs.map { it.txid to it.vout }) { "The transaction spends other coins" }
        inputs.forEach { it.requireProven() }
        require(inputs.sumOf { it.value } - unsigned.tx.outputs.sumOf { it.value } == unsigned.fee) { "The fee is not what the coins leave" }
        return sign(unsigned, ChainSig.of(params, chainTip))
    }

    /**
     * Selection and transaction assembly without signing: the PSBT source. With [keepOrder] the coins are taken in the
     * order given instead of largest first, so a caller can spend its preferred coins before the others.
     */
    fun buildUnsigned(
        candidates: List<SpendableInput>,
        destScript: ByteArray,
        amount: Long,
        feeRatePerVb: Long,
        changeScript: ByteArray,
        sendMax: Boolean = false,
        params: ChainParams,
        keepOrder: Boolean = false
    ): UnsignedBuild {
        val coin = params.coin
        val floor = ceil(coin.recommendedFeeRate).toLong()
        require(feeRatePerVb >= floor) {
            if(coin == Coin.LITECOIN) "Fee rate must be at least $floor lit/vB" else "Fee rate must be at least $floor sat/vB for ${coin.displayName}"
        }
        val unit = if(coin == Coin.LITECOIN) "litoshi" else coin.subunit
        val units = if(coin == Coin.LITECOIN) "litoshis" else coin.subunit
        val dust = params.dustLimit
        val sorted = candidates.filter { it.value > 0 }.let { if(keepOrder) it else it.sortedByDescending { c -> c.value } }
        require(sorted.isNotEmpty()) { "No spendable coins" }
        require(sorted.all { it.scriptType == sorted[0].scriptType }) { "All inputs must share the wallet's script type" }
        val inputType = sorted[0].scriptType
        require(params.supports(inputType)) { "${coin.displayName} has no $inputType inputs" }
        fun fee(inputs: Int, outputScriptSizes: List<Int>) =
            coin.feeSize(estimateVsize(List(inputs) { inputType }, outputScriptSizes)) * feeRatePerVb

        if(sendMax) {
            val total = sorted.sumOf { it.value }
            val fee = fee(sorted.size, listOf(destScript.size))
            val sendValue = total - fee
            require(sendValue >= dust) { "Balance is too small to cover the network fee" }
            return assemble(sorted, listOf(TxOutput(sendValue, destScript)), sendValue, fee, 0, coin)
        }

        require(amount >= dust) { "Amount is below the $dust $unit dust limit" }
        val selected = ArrayList<SpendableInput>()
        var total = 0L
        var fee = 0L
        for(input in sorted) {
            selected.add(input)
            total += input.value
            fee = fee(selected.size, listOf(destScript.size, changeScript.size))
            if(total >= amount + fee) {
                break
            }
        }
        require(total >= amount + fee) { "Insufficient funds: need ${amount + fee} $units, have $total spendable" }

        var change = total - amount - fee
        val outputs = ArrayList<TxOutput>()
        outputs.add(TxOutput(amount, destScript))
        if(change >= dust) {
            outputs.add(TxOutput(change, changeScript))
        } else {
            fee += change
            change = 0
        }
        return assemble(selected, outputs, amount, fee, change, coin)
    }

    private fun assemble(
        inputs: List<SpendableInput>,
        outputs: List<TxOutput>,
        amount: Long,
        fee: Long,
        change: Long,
        coin: Coin
    ): UnsignedBuild {
        val tx = Tx(2, inputs.map { TxInput(it.txid, it.vout) }, outputs)
        return UnsignedBuild(tx, inputs, amount, fee, change, coin)
    }

    /** Estimated vsize for a tx spending only P2WPKH inputs (72-byte signatures assumed). */
    fun estimateVsize(inputCount: Int, outputScriptSizes: List<Int>): Long =
        estimateVsize(List(inputCount) { ScriptType.P2WPKH }, outputScriptSizes)

    /**
     * Estimated vsize with 72-byte signatures: a P2PKH input is 148 bytes, a P2SH-P2WPKH input
     * 64 bytes plus a 108-byte witness, a P2WPKH input 41 plus 108, a P2TR input 41 plus a 66-byte
     * witness (64-byte signature). An output is 8 + script size + its length prefix (a P2TR
     * output is 43). The segwit marker and flag count only when some input has a witness.
     */
    fun estimateVsize(inputTypes: List<ScriptType>, outputScriptSizes: List<Int>): Long {
        val inputBase = inputTypes.sumOf {
            when(it) {
                ScriptType.P2PKH -> 148
                ScriptType.P2SH_P2WPKH -> 64
                ScriptType.P2WPKH -> 41
                ScriptType.P2TR -> 41
            }.toInt()
        }
        val segwitInputs = inputTypes.count { it != ScriptType.P2PKH }
        val base = 4 + varIntSize(inputTypes.size) + inputBase +
            varIntSize(outputScriptSizes.size) + outputScriptSizes.sumOf { 8 + varIntSize(it) + it } + 4
        // per input: P2WPKH count(1) + sig(1+72) + pubkey(1+33); P2TR count(1) + sig(1+64)
        val witnessInputs = inputTypes.sumOf { if(it == ScriptType.P2TR) 66 else if(it == ScriptType.P2PKH) 0 else 108 }
        val witness = if(segwitInputs > 0) 2 + witnessInputs else 0
        return ((base * 4 + witness + 3) / 4).toLong()
    }

    private fun varIntSize(n: Int): Int = when {
        n < 0xFD -> 1
        n <= 0xFFFF -> 3
        else -> 5
    }

    private fun sign(unsigned: UnsignedBuild, chainSig: ChainSig): BuiltTx {
        val inputs = unsigned.inputs
        InputSigner.signAll(unsigned.tx, inputs.map { it.key }, inputs[0].scriptType, inputs.map { it.value }, chainSig)
        return BuiltTx(unsigned.tx, unsigned.amount, unsigned.fee, unsigned.change)
    }
}
