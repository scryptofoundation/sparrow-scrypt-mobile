package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.AirGappedException
import com.sparrowwallet.mobile.crypto.BuiltTx
import com.sparrowwallet.mobile.crypto.ChainParams
import com.sparrowwallet.mobile.crypto.SpendableInput
import com.sparrowwallet.mobile.crypto.TxBuilder
import com.sparrowwallet.mobile.crypto.UnprovenCoinException
import com.sparrowwallet.mobile.crypto.UnsignedBuild
import com.sparrowwallet.mobile.electrum.ChainBackend
import com.sparrowwallet.mobile.electrum.RateLimitedException
import com.sparrowwallet.mobile.electrum.verifiedRawTransaction
import kotlinx.coroutines.CancellationException

/** Why a payment was not signed: what its coins were compared with. The words stand here alone. */
enum class CoinCheck(val sentence: String) {
    DIFFERS("Nothing was sent. Your server's answers about a coin of this wallet do not fit together. " +
        "Do not send with this server. Choose another one in the settings, best one of your own, then try again."),
    UNREAD("Nothing was sent. The app could not check the coins of this payment, because the server gave no usable answer. " +
        "Try again later, or choose another server.")
}

/** The app's own refusal to sign, in the fixed words of [check]; the [cause] is never shown. */
class CoinCheckException(val check: CoinCheck, cause: Exception) : IllegalStateException(check.sentence, cause)

/**
 * As [signedSend], but left unsigned, for a PSBT another device signs. Its coins are compared all the same, and carry
 * the transactions that made them, by which the other device can compare them too.
 */
internal suspend fun unsignedSend(
    connect: suspend (suspend (ChainBackend) -> Unit) -> Unit,
    known: MutableMap<String, ByteArray>,
    candidates: List<SpendableInput>,
    destScript: ByteArray,
    amount: Long,
    feeRate: Long,
    changeScript: ByteArray,
    sendMax: Boolean,
    params: ChainParams
): UnsignedBuild {
    val unsigned = TxBuilder.buildUnsigned(candidates, destScript, amount, feeRate, changeScript, sendMax, params, keepOrder = true)
    val missing = unsigned.inputs.map { it.txid }.distinct().filter { it !in known }
    if(missing.isNotEmpty()) {
        try {
            connect { client ->
                for(txid in missing) {
                    known[txid] = verifiedRawTransaction(txid, client.rawTransaction(txid))
                }
            }
        } catch(e: CancellationException) {
            throw e
        } catch(e: RateLimitedException) {
            throw e
        } catch(e: AirGappedException) {
            throw e
        } catch(e: Exception) {
            throw CoinCheckException(CoinCheck.UNREAD, e)
        }
    }
    val build = unsigned.withPrevTxs { known[it.txid] }
    inOwnWords { build.inputs.forEach { it.requireProven() } }
    return build
}

/** Runs [step], a refusal of a coin that is not what its transaction says given as the app's own. */
private inline fun <T> inOwnWords(step: () -> T): T = try {
    step()
} catch(e: UnprovenCoinException) {
    throw CoinCheckException(CoinCheck.DIFFERS, e)
}

/**
 * Chooses coins of [candidates] in their order, builds the payment and signs it with the wallet's own keys. Every
 * ordinary payment and every peg-in the phone signs is made here. [connect] runs a block with a connection to the wallet's server, and
 * [known] keeps the transactions read for the chosen coins, by txid.
 *
 * Before anything is signed each chosen coin is compared with the transaction that made it ([TxBuilder.signProven]).
 * One that differs, or whose transaction cannot be read, ends it with a [CoinCheckException]. What was read until then
 * stays in [known], so the next try goes on from there. A rate limit and air-gapped mode keep their own words.
 */
internal suspend fun signedSend(
    connect: suspend (suspend (ChainBackend) -> Unit) -> Unit,
    known: MutableMap<String, ByteArray>,
    candidates: List<SpendableInput>,
    destScript: ByteArray,
    amount: Long,
    feeRate: Long,
    changeScript: ByteArray,
    sendMax: Boolean,
    params: ChainParams,
    chainTip: Long?
): BuiltTx {
    val unsigned = unsignedSend(connect, known, candidates, destScript, amount, feeRate, changeScript, sendMax, params)
    return inOwnWords { TxBuilder.signProven(unsigned, params, chainTip) }
}
