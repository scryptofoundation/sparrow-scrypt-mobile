package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.Bip39
import com.sparrowwallet.mobile.crypto.ChainParams
import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.crypto.ElectrumSeed
import com.sparrowwallet.mobile.crypto.HDKey
import com.sparrowwallet.mobile.crypto.Network
import com.sparrowwallet.mobile.crypto.Psbt
import com.sparrowwallet.mobile.crypto.ScriptType
import com.sparrowwallet.mobile.crypto.Scripts
import com.sparrowwallet.mobile.crypto.SpendableInput
import com.sparrowwallet.mobile.crypto.Tx
import com.sparrowwallet.mobile.electrum.UsedAddresses
import com.sparrowwallet.mobile.electrum.WalletScanner
import com.sparrowwallet.mobile.electrum.WalletSnapshot
import com.sparrowwallet.mobile.storage.VaultData
import kotlin.math.ceil

/** Per-coin rules the repository and screens share; pure so they are tested on the JVM. */
fun walletParams(coin: Coin, network: Network): ChainParams = ChainParams.of(coin, network)

/** A public wallet's script type. MWEB wallets never reach here; their paths stay Litecoin-only. */
fun walletScriptType(scriptType: String): ScriptType =
    ScriptType.entries.firstOrNull { it.name == scriptType }
        ?: throw IllegalArgumentException("Not a public wallet script type: $scriptType")

/** A wallet's master key from its seed and passphrase: an Electrum seed by Electrum's own stretch, any other by BIP39. */
fun walletMasterKey(data: VaultData): HDKey {
    val seed = if(data.seedType == "ELECTRUM") ElectrumSeed.toSeed(data.mnemonic, data.passphrase)
               else Bip39.seed(data.mnemonic, data.passphrase)
    return HDKey.fromSeed(seed)
}

/** The wallet's account key, at its derivation path. */
fun walletAccountKey(data: VaultData): HDKey = walletMasterKey(data).derivePath(data.derivationPath)

/** The wallet's account xpub, with its coin and network's header. */
fun walletAccountXpub(data: VaultData): String =
    walletAccountKey(data).xpub(walletParams(Coin.fromId(data.coin), Network.fromId(data.network)).xpubHeader)

/**
 * A server's fee estimate as whole sats (lits) per vbyte, never below the coin's relay floor.
 * The ceiling guards against absurd values while leaving room for coins whose floor is high
 * (Dogecoin estimates near 50,600 sat/vB, Dingocoin's floor is 100,000).
 */
fun clampFeeRate(coin: Coin, satPerVb: Double?): Long {
    val floor = ceil(coin.recommendedFeeRate).toLong()
    if(satPerVb == null || satPerVb.isNaN() || satPerVb <= 0) return if(coin == Coin.LITECOIN) 10L else floor
    return ceil(satPerVb).toLong().coerceIn(floor, maxOf(10_000L, floor * 100))
}

fun feeUnit(coin: Coin): String = if(coin == Coin.LITECOIN) "lit/vB" else "sat/vB"

/**
 * Whether the PSBT, external-signer and air-gapped paths support the wallet: every public script
 * type the coin has. MWEB wallets sign through mwebd and stay out.
 */
fun externalSigningSupported(coin: Coin, network: Network, scriptType: String): Boolean =
    ScriptType.entries.firstOrNull { it.name == scriptType }?.let { ChainParams.of(coin, network).supports(it) } == true

/**
 * Whether an unsigned transaction's txid is the one it will have: only when no input carries a
 * scriptSig, so Native Segwit and Taproot. Legacy and Nested Segwit inputs get theirs when finalized.
 */
fun txidKnownBeforeSigning(scriptType: String): Boolean =
    scriptType == ScriptType.P2WPKH.name || scriptType == ScriptType.P2TR.name

/**
 * A scanned coin as Send judges it: [height] 0 or below is unconfirmed; [coinbaseMaturity] only for a mined coin; its
 * [state] (see [coinState]), and [inscribed] when its check found inscriptions on it.
 */
data class ScannedCoin(val value: Long, val height: Int, val coinbaseMaturity: Int? = null,
                       val state: CoinState = CoinState.CLEAN, val inscribed: Boolean = false)

/**
 * Whether a coin at [height] can go in the next block: [minConfirmations] deep, and a coinbase also
 * [coinbaseMaturity] deep, or the network refuses the spend.
 */
fun spendableAt(tip: Long, height: Int, minConfirmations: Int, coinbaseMaturity: Int? = null): Boolean {
    if(height <= 0) return false
    val confirmations = tip - height + 1
    return confirmations >= minConfirmations && (coinbaseMaturity == null || confirmations >= coinbaseMaturity)
}

/**
 * The wallet's coins as Send sees them: [spendable] values and the total still [maturing] (newer,
 * unconfirmed, or a coinbase short of its maturity), which Send names so a fresh receive is not
 * read as "not enough funds".
 */
data class SendCoins(val spendable: List<Long>, val maturing: Long, val held: List<Long> = emptyList(),
                     val unchecked: List<Long> = emptyList(), val heldInscribed: Boolean = false) {
    /**
     * The coins a payment may use, in the order it takes them: the Clean [spendable] ones, then the [unchecked] ones,
     * then the [held] ones (which may carry an inscription) only when the user includes them.
     */
    fun usable(includeHeld: Boolean): List<Long> = if(includeHeld) spendable + unchecked + held else spendable + unchecked

    /** The coins Send max spends: the Clean ones, plus the unchecked and the held ones only when the user includes each. */
    fun sweepable(includeHeld: Boolean, includeUnchecked: Boolean): List<Long> =
        spendable + (if(includeUnchecked) unchecked else emptyList()) + (if(includeHeld) held else emptyList())

    /**
     * The coins a peg-in into MWEB may use: those of an ordinary send ([usable], or [sweepable] for send max) with the
     * held box unticked. Never held ones, whatever is ticked.
     */
    fun pegInUsable(sendMax: Boolean, includeUnchecked: Boolean): List<Long> =
        if(sendMax) sweepable(includeHeld = false, includeUnchecked = includeUnchecked) else usable(includeHeld = false)

    companion object {
        /**
         * Ready coins by state: Clean ones are [spendable], [held] ones may carry an inscription (Send leaves them out by
         * default), [unchecked] ones are used last. [heldInscribed] when every held coin has an Inscribed check.
         */
        fun split(coins: List<ScannedCoin>, tip: Long, minConfirmations: Int): SendCoins {
            val (ready, young) = coins.partition { spendableAt(tip, it.height, minConfirmations, it.coinbaseMaturity) }
            val held = ready.filter { it.state == CoinState.HELD }
            return SendCoins(ready.filter { it.state == CoinState.CLEAN }.map { it.value }, young.sumOf { it.value },
                held.map { it.value }, ready.filter { it.state == CoinState.UNCHECKED }.map { it.value },
                held.isNotEmpty() && held.all { it.inscribed })
        }
    }
}

/** The Send screen's words for the public side; the private (MWEB) side has its own. */
data class SendCopy(
    val subtitle: String,
    val addressLabel: String,
    val toSelf: String,
    val from: String,
    val available: String,
    val maxHint: String,
    val shortfall: String,
    val cannotCover: String,
    val showLayers: Boolean
)

/**
 * A Litecoin wallet is one wallet in two layers, public and private (MWEB), and the Send screen
 * says so. Coins without MWEB have one layer, so none of that wording applies.
 */
fun sendCopy(coin: Coin): SendCopy = if(coin.mweb) {
    SendCopy("ONE WALLET, TWO LAYERS", "Address (public or private)", "→ My Public", "Public layer",
        "Public", "Entire public balance", "not enough funds in either layer", "public coins can't cover this", true)
} else {
    SendCopy(coin.displayName.uppercase(), "Address", "→ My address", "This wallet",
        "Available", "Entire balance", "not enough funds", "not enough funds", false)
}

/**
 * Whether a coin scan taken at [scannedAtMs] can build a send at [nowMs]: the Send screen scans when
 * it opens, and scanning again for Preview doubled a slow server's wait. A coin spent since then
 * makes the broadcast fail, as a race with another wallet does today.
 */
internal fun reusableScan(scannedAtMs: Long?, nowMs: Long, maxAgeMs: Long = 120_000): Boolean =
    scannedAtMs != null && nowMs >= scannedAtMs && nowMs - scannedAtMs <= maxAgeMs

/** Coin scans per wallet, reused while [reusableScan] says they are fresh; never written to disk. */
internal class ScanCache<K, S> {
    private class Entry<S>(val scan: S, val tip: Long, val atMs: Long)
    private val entries = java.util.concurrent.ConcurrentHashMap<K, Entry<S>>()

    fun put(key: K, scan: S, tip: Long, nowMs: Long) {
        entries[key] = Entry(scan, tip, nowMs)
    }

    fun fresh(key: K, nowMs: Long): Pair<S, Long>? =
        entries[key]?.takeIf { reusableScan(it.atMs, nowMs) }?.let { it.scan to it.tip }

    fun clear(key: K) {
        entries.remove(key)
    }

    /** Drops every scan, when what decides a scan's held coins changes. */
    fun clearAll() {
        entries.clear()
    }
}

internal fun outpoint(input: SpendableInput): String = "${input.txid}:${input.vout}"

internal fun outpoint(utxo: WalletScanner.ChainUtxo): String = "${utxo.utxo.txHash}:${utxo.utxo.txPos}"

/**
 * Whether a PSBT built to sign elsewhere (which selects its coins again, with the checks as they are now) spends what
 * the review showed: the same coins, in any order, and the same amount (which a Send max can change). Otherwise the
 * user previews again rather than hand the signer coins it did not see. A preview without its coins never matches.
 */
internal fun psbtMatchesPreview(previewInputs: List<String>, previewAmount: Long, psbtInputs: List<String>, psbtAmount: Long): Boolean {
    val previewed = previewInputs.map { it.lowercase() }
    val signing = psbtInputs.map { it.lowercase() }
    return previewed.isNotEmpty() && previewed.size == signing.size && previewed.toSet() == signing.toSet() && previewAmount == psbtAmount
}

/** The outpoints a built transaction spends, for [SpendTiers.uncheckedIn]. */
internal fun spentOutpoints(tx: Tx): List<String> = tx.inputs.map { "${it.prevTxid}:${it.vout}" }

/** Said of a signed PSBT that is not the payment it was made for. */
internal const val OTHER_PAYMENT = "This signed PSBT is not the payment shown here, so it was not sent. Sign the PSBT from this screen and try again."

/** Whether [a] and [b] are the same transaction but for the signatures. */
internal fun samePayment(a: Tx, b: Tx): Boolean =
    a.version == b.version && a.locktime == b.locktime && a.inputs.size == b.inputs.size && a.outputs.size == b.outputs.size &&
        a.inputs.zip(b.inputs).all { (x, y) -> x.prevTxid == y.prevTxid && x.vout == y.vout && x.sequence == y.sequence } &&
        a.outputs.zip(b.outputs).all { (x, y) -> x.value == y.value && x.script.contentEquals(y.script) }

/** The transaction of [unsigned] as signed elsewhere ([signedBase64]); refused with [OTHER_PAYMENT] when it is another one. */
internal fun signedElsewhere(unsigned: WalletRepository.UnsignedSendPreview, signedBase64: String): Tx {
    val signed = Psbt.parse(Psbt.fromBase64(signedBase64))
    require(samePayment(Psbt.parse(Psbt.fromBase64(unsigned.psbtBase64)).tx, signed.tx)) { OTHER_PAYMENT }
    return Psbt.finalize(signed).also { it.mwebExtension = unsigned.mwebBlob }
}

/**
 * A wallet's ready inputs by [CoinState], each tier largest first. Every coin-selecting send path builds from
 * [candidates], so a coin is spent freely only when its state is [CoinState.CLEAN].
 */
internal class SpendTiers(clean: List<SpendableInput>, unchecked: List<SpendableInput>, held: List<SpendableInput>) {
    val clean = clean.sortedByDescending { it.value }
    val unchecked = unchecked.sortedByDescending { it.value }
    val held = held.sortedByDescending { it.value }
    private val uncheckedOutpoints = this.unchecked.map { outpoint(it) }.toSet()
    private val heldOutpoints = this.held.map { outpoint(it) }.toSet()

    /**
     * The coins a send may use, in the order it must take them (build with keepOrder): Clean first, then Unchecked, then
     * Held when the user includes them. Send max spends the Clean ones, plus the Unchecked ones only with
     * [includeUnchecked] and the held ones only with [includeHeld]. A peg-in into MWEB is an ordinary send in this
     * (Clean, then Unchecked, by the same rules), except that it never takes held ones, whatever is ticked: whatever a
     * coin carries would be lost there.
     */
    fun candidates(includeHeld: Boolean, sendMax: Boolean, pegIn: Boolean = false, includeUnchecked: Boolean = false): List<SpendableInput> {
        val heldIncluded = if(includeHeld && !pegIn) held else emptyList()
        return if(sendMax) clean + (if(includeUnchecked) unchecked else emptyList()) + heldIncluded else clean + unchecked + heldIncluded
    }

    /** How many of the [selected] outpoints are Unchecked coins, for the review's warning. */
    fun uncheckedIn(selected: List<String>): Int = selected.count { it in uncheckedOutpoints }

    /** The [selected] outpoints that are Unchecked coins, for the review's own check of them. */
    fun uncheckedOf(selected: List<String>): List<String> = selected.filter { it in uncheckedOutpoints }

    /** The [selected] outpoints that are held coins the user included. */
    fun heldOf(selected: List<String>): List<String> = selected.filter { it in heldOutpoints }

    /** How many of the [selected] outpoints are held coins the user included, for the review's note. */
    fun heldIn(selected: List<String>): Int = heldOf(selected).size

    companion object {
        fun of(coins: List<Pair<SpendableInput, CoinState>>): SpendTiers = SpendTiers(
            coins.filter { it.second == CoinState.CLEAN }.map { it.first },
            coins.filter { it.second == CoinState.UNCHECKED }.map { it.first },
            coins.filter { it.second == CoinState.HELD }.map { it.first }
        )
    }
}

/**
 * The spendable inputs of a scan (at least [minConfirmations] deep at [tip], and a coinbase as deep
 * as [coinbaseMaturity] gives for its height) as the wallet's script type, split by [state] into tiers, and the change
 * script at the first unused change index.
 */
internal fun spendables(scan: WalletScanner.UtxoScan, tip: Long, account: HDKey, scriptType: ScriptType,
                        minConfirmations: Int, coinbaseMaturity: (Int) -> Int = { 100 },
                        state: (WalletScanner.ChainUtxo) -> CoinState): Pair<SpendTiers, ByteArray> {
    val candidates = scan.utxos
        .filter { spendableAt(tip, it.utxo.height, minConfirmations, if(it.coinbase) coinbaseMaturity(it.utxo.height) else null) }
        .map {
            SpendableInput(
                it.utxo.txHash, it.utxo.txPos.toLong(), it.utxo.value,
                account.deriveChild(it.chain.toLong()).deriveChild(it.index.toLong()), scriptType
            ) to state(it)
        }
    val changePub = account.deriveChild(1).deriveChild(scan.nextChangeIndex.toLong()).pubKey
    return SpendTiers.of(candidates) to Scripts.outputScript(changePub, scriptType)
}

/** How old Home's sync may be for Send to ask for coins on the addresses it found, instead of walking them all again. */
const val SEND_REUSES_SYNC_MS = 30 * 60_000L

/**
 * The used addresses of [snapshot], taken at [takenAt], when Send may reuse them at [now]: the sync recorded them and
 * is at most [SEND_REUSES_SYNC_MS] old (Home does not sync again while it stays open, and a coin paid since to an address
 * the sync did not see is only left out of the list, never spent wrongly). Null means walk every address again (on a rate-limited server, peppool.space at
 * 15 requests a minute, that walk takes minutes).
 */
fun reusableAddresses(snapshot: WalletSnapshot?, takenAt: Long?, now: Long): UsedAddresses? {
    val used = snapshot?.used ?: return null
    val age = now - (takenAt ?: return null)
    return used.takeIf { age in 0..SEND_REUSES_SYNC_MS }
}
