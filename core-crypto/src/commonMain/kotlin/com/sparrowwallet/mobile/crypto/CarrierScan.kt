package com.sparrowwallet.mobile.crypto

/**
 * Port of drongo's CarrierScan: decides, without an indexer, whether a coin may carry an inscription, runes or dunes.
 * Two hints:
 * - The transaction that created it writes one: an ord envelope in a witness (Litecoin, Bellscoin), a doginals-style
 *   envelope in a scriptSig (Dogecoin, Pepecoin, Junkcoin, early Bellscoin), a runestone or a dunestone. Every output
 *   of such a transaction but its OP_RETURNs is flagged.
 * - Its value is the coin's usual inscription postage. An inscription passed on by others leaves no trace in the
 *   transaction that delivers it, so the value is the only local hint left.
 * Both err towards flagging: a flagged coin is only held back. Dingocoin NFTs need no rule: their link outputs pay
 * platform-held asset addresses. vectors/carrier-vectors.txt is shared with drongo.
 */
object CarrierScan {
    // OP_FALSE OP_IF OP_PUSHBYTES_3 "ord"
    private val ENVELOPE = byteArrayOf(0x00, 0x63, 0x03, 0x6f, 0x72, 0x64)
    private val ORD = "ord".encodeToByteArray()
    // the push after OP_RETURN that starts a dunestone (ord-with-dunes; ord-junkcoin's junes use it too)
    private val DUNES_PROTOCOL = byteArrayOf(0x44)
    private val SCRIPT_ERROR = ScriptReader.Chunk(-1, null)

    // ord-litecoin writes 10000; doginals.js and its forks write 100000; Bellscoin's Taproot inscriptions 1000, its
    // earlier P2SH ones 100000
    private val POSTAGE = mapOf(
        Coin.LITECOIN to setOf(10_000L),
        Coin.BELLSCOIN to setOf(1_000L, 100_000L),
        Coin.DOGECOIN to setOf(100_000L),
        Coin.PEPECOIN to setOf(100_000L),
        Coin.JUNKCOIN to setOf(100_000L)
    )

    /** True if the coin may carry something; [creatingTx] may be null when it is not at hand. */
    fun mayCarry(coin: Coin, creatingTx: RawTx.Parsed?, index: Int, value: Long): Boolean {
        if(creatingTx != null) {
            if(index in creatingTx.outputs.indices && isOpReturn(creatingTx.outputs[index].script)) return false
            if(marksOutputs(creatingTx)) return true
        }
        return value in postage(coin)
    }

    fun postage(coin: Coin): Set<Long> = POSTAGE[coin] ?: emptySet()

    /** True if the transaction writes an inscription, runes or dunes. */
    fun marksOutputs(tx: RawTx.Parsed): Boolean =
        hasEnvelope(tx) || hasScriptSigEnvelope(tx) || hasRunestone(tx) || hasDunestone(tx)

    fun hasEnvelope(tx: RawTx.Parsed): Boolean = tx.witnesses.any { witness -> witness.any { contains(it, ENVELOPE) } }

    /**
     * A doginals-style scriptSig: it starts with a push of "ord", or (later transactions of a long inscription) ends
     * with the partial lock script, pubkey CHECKSIGVERIFY, OP_DROPs, OP_TRUE.
     */
    fun hasScriptSigEnvelope(tx: RawTx.Parsed): Boolean = tx.scriptSigs.any { scriptSig ->
        val pushes = ScriptReader.chunks(scriptSig)?.map { it.data } ?: return@any false
        pushes.isNotEmpty() && (pushes.first()?.contentEquals(ORD) == true || pushes.last()?.let(::isPartialLockScript) == true)
    }

    /**
     * True if the transaction writes runes or dunes: an indexer that does not index them cannot clear its outputs, and a
     * Clean trace of one stays "may carry runes".
     */
    fun writesTokens(tx: RawTx.Parsed): Boolean = hasRunestone(tx) || hasDunestone(tx)

    fun hasRunestone(tx: RawTx.Parsed): Boolean =
        tx.outputs.any { it.script.size >= 2 && it.script[0] == 0x6a.toByte() && it.script[1] == 0x5d.toByte() }

    /**
     * True if an output starts OP_RETURN, push "D" (dunes on Dogecoin, junes on Junkcoin), or the transaction holds a
     * dunestone ord-with-dunes would read, which also accepts a non-minimal push of "D" (drongo's Dunestone.decode).
     */
    fun hasDunestone(tx: RawTx.Parsed): Boolean =
        tx.outputs.any { it.script.size >= 3 && it.script[0] == 0x6a.toByte() && it.script[1] == 0x01.toByte() && it.script[2] == 0x44.toByte() } ||
            dunestonePayloadFound(tx)

    /**
     * ord-with-dunes' search for a dunestone, as drongo's Dunestone.findPayload: the first output whose first instruction
     * is OP_RETURN and whose second is a push of exactly "D", in any push form. Each output is read only as far as the
     * search needs (one instruction, or two after an OP_RETURN); a push that runs past its script in what is read, or in
     * the pushes after the dunestone's "D", means no dunestone at all.
     */
    private fun dunestonePayloadFound(tx: RawTx.Parsed): Boolean {
        for(output in tx.outputs) {
            val script = output.script
            val position = intArrayOf(0)
            val first = nextInstruction(script, position) ?: continue
            if(first === SCRIPT_ERROR) return false
            if(first.data != null || first.opcode != 0x6a) continue
            val second = nextInstruction(script, position) ?: continue
            if(second === SCRIPT_ERROR) return false
            if(second.data == null || !second.data.contentEquals(DUNES_PROTOCOL)) continue
            while(true) {
                val rest = nextInstruction(script, position) ?: return true
                if(rest === SCRIPT_ERROR) return false
            }
        }
        return false
    }

    /** One instruction at [position] (a push, OP_0 included, or a bare opcode), null at the end, or [SCRIPT_ERROR]. */
    private fun nextInstruction(script: ByteArray, position: IntArray): ScriptReader.Chunk? {
        var i = position[0]
        if(i >= script.size) return null
        val opcode = script[i].toInt() and 0xFF
        i++
        val length: Long
        if(opcode <= 0x4b) {
            length = opcode.toLong()
        } else if(opcode == 0x4c || opcode == 0x4d || opcode == 0x4e) {
            val size = if(opcode == 0x4c) 1 else if(opcode == 0x4d) 2 else 4
            if(script.size - i < size) return SCRIPT_ERROR
            length = (0 until size).fold(0L) { acc, b -> acc or ((script[i + b].toLong() and 0xFF) shl (8 * b)) }
            i += size
        } else {
            position[0] = i
            return ScriptReader.Chunk(opcode, null)
        }
        if(script.size - i < length) return SCRIPT_ERROR
        position[0] = i + length.toInt()
        return ScriptReader.Chunk(opcode, script.copyOfRange(i, i + length.toInt()))
    }

    private fun isPartialLockScript(script: ByteArray): Boolean {
        if(script.size < 36 || script[0] != 0x21.toByte() || script[34] != 0xad.toByte() || script.last() != 0x51.toByte()) return false
        return (35 until script.size - 1).all { script[it] == 0x75.toByte() }
    }

    private fun isOpReturn(script: ByteArray): Boolean = script.isNotEmpty() && script[0] == 0x6a.toByte()

    private fun contains(data: ByteArray, pattern: ByteArray): Boolean {
        if(data.size < pattern.size) return false
        outer@ for(i in 0..data.size - pattern.size) {
            for(j in pattern.indices) if(data[i + j] != pattern[j]) continue@outer
            return true
        }
        return false
    }
}
