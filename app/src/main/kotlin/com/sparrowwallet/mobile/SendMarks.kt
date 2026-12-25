package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.crypto.sha256
import com.sparrowwallet.mobile.crypto.toHex
import com.sparrowwallet.mobile.electrum.WalletSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** How the chain answered what became of a payment that may have gone out (see [SendMarks.settle]). */
@Serializable
enum class MarkEnd {
    /** It confirmed, under another transaction id. */
    OTHER_ID,
    /**
     * Said that it could not go out any more. It is not written any more, and one of an earlier version is read as
     * [PRIVATE_SPENT].
     */
    NOT_SENT,
    /** The coins it spends are spent, and it is not clear whether its receiver was paid. Public payments end so too: the name is in the file. */
    PRIVATE_SPENT
}

/**
 * A payment that was handed to a server, or to the phone's own daemon, with no clear refusal: it may have gone out. [id]
 * is its transaction id; [toAddress] and [amount] (in the coin's units) are what the user saw; [at] when it was handed
 * over (milliseconds). [coins] are the outpoints it spends, or a private payment's output ids. [paysScript] and
 * [paysValue] are the output that pays, to know the payment again under another id. [privateFrom] is the height the
 * daemon had reached when a private payment was built, null for a public one. [end]: settled, and not yet shown.
 */
@Serializable
data class SendMark(val id: String, val toAddress: String, val amount: Long, val at: Long, val coins: List<String>,
                    val paysScript: String? = null, val paysValue: Long = 0, val privateFrom: Int? = null, val end: MarkEnd? = null) {
    /** Never the address or the amount: a mark must not reach a log. */
    override fun toString(): String = "SendMark"
}

/** The marks of a wallet. [unreadable]: there may be more, which could not be read. */
data class SendMarks(val marks: List<SendMark> = emptyList(), val unreadable: Boolean = false) {
    /** Those to ask about before another payment: they may have gone out. [MarkEnd.PRIVATE_SPENT] does not say whether the receiver was paid. */
    val open: List<SendMark> get() = marks.filter { it.end == null || it.end == MarkEnd.PRIVATE_SPENT }

    /** Those that are over once another payment was sent beside them, after the user's yes. */
    val overAfterYes: List<SendMark> get() = marks.filter { it.end == MarkEnd.PRIVATE_SPENT }

    companion object {
        /** How many blocks about an hour are: a younger block can still be replaced. */
        fun settledDepth(coin: Coin): Int = when(coin) {
            Coin.LITECOIN -> 24
            Coin.DOGECOIN, Coin.PEPECOIN, Coin.LUCKYCOIN, Coin.BELLSCOIN, Coin.DINGOCOIN, Coin.JUNKCOIN -> 60
        }

        /**
         * [marks] by what a sync of the wallet read from its server ([snapshot]). A payment the history lists is known,
         * so its mark goes. Confirmed transactions that spend one of its coins settle it: one that pays the same is the same
         * payment under another id. Else, once one is [depth] blocks deep, it is [MarkEnd.PRIVATE_SPENT], whoever it pays: that
         * does not say whether this one went out. That still ends when the payment is found. Nothing else settles it: neither that the server does not list it, nor a transaction not yet confirmed.
         */
        fun settle(marks: List<SendMark>, snapshot: WalletSnapshot, depth: Int): List<SendMark> {
            val listed = snapshot.history.mapTo(HashSet()) { it.txid.lowercase() }
            return marks.mapNotNull { mark ->
                if(mark.privateFrom != null || (mark.end != null && mark.end != MarkEnd.PRIVATE_SPENT)) return@mapNotNull mark
                if(mark.id.lowercase() in listed) return@mapNotNull null
                val coins = mark.coins.mapTo(HashSet()) { it.lowercase() }
                val spends = snapshot.spends.filter { s -> s.coins.any { it.lowercase() in coins } }
                val same = mark.paysScript != null && spends.any { s -> s.height > 0 && s.outputs.any { it.scriptHex.equals(mark.paysScript, ignoreCase = true) && it.value == mark.paysValue } }
                when {
                    same -> mark.copy(end = MarkEnd.OTHER_ID)
                    //what was unclear once stays so: a later answer may only list less
                    spends.none { it.height > 0 && it.confirmations >= depth } -> mark
                    else -> mark.copy(end = MarkEnd.PRIVATE_SPENT)
                }
            }
        }

        /**
         * The open private payments in [marks] whose coins the daemon can answer for: its scan of the chain has finished
         * ([snapshot]), and reaches at least as far as when the payment was built, so it knew those coins as unspent once.
         * Before that a coin it does not list may only not have been read yet, as after the app was started again.
         */
        fun answerable(marks: List<SendMark>, snapshot: MwebdService.MwebSnapshot): List<SendMark> =
            if(!snapshot.status.synced || !snapshot.initialScanComplete || snapshot.scanError != null) emptyList()
            else marks.filter { it.end == null && it.privateFrom != null && snapshot.status.mwebUtxosHeight >= it.privateFrom }

        /** [marks], with those of the [answerable] ones settled that spend a coin the daemon then reported as [spent]. */
        fun settlePrivate(marks: List<SendMark>, answerable: List<SendMark>, spent: Set<String>): List<SendMark> =
            marks.map { mark -> if(mark in answerable && mark.coins.any { it in spent }) mark.copy(end = MarkEnd.PRIVATE_SPENT) else mark }
    }
}

/**
 * One encrypted file per wallet with its [SendMark]s, sealed as the inscription results are. It is written before a payment
 * is handed over and is on the disk when [add] returns, so a payment that may be out is known however the app ends.
 */
class SendMarkStore(private val dir: File, private val cipher: StoreCipher) {
    /** [lost]: an earlier file could not be read, so there may have been other marks. */
    @Serializable
    private data class MarkFile(val v: Int, val marks: List<SendMark>, val lost: Boolean = false)

    /** [deadKey]: the phone has made the key invalid for good. */
    private class Damaged(val deadKey: Boolean = false) : Exception()

    private val json = Json { ignoreUnknownKeys = true }

    /** Named by a hash: two names that differ only in letters a file name may not hold are two wallets. */
    private fun fileFor(wallet: String) = File(dir, sha256(walletFileName(wallet).encodeToByteArray()).toHex() + ".bin")

    /** The wallet's marks. A file that is there and cannot be read never counts as "none". */
    @Synchronized
    fun load(wallet: String): SendMarks = try {
        read(wallet).let { SendMarks(it.marks, it.lost) }
    } catch(e: Exception) {
        SendMarks(unreadable = true)
    }

    /**
     * Keeps [mark], in the place of one with its id; returns whether there was one already. Throws when it could not be
     * written, and then the payment must not be handed over. A damaged file is replaced, and its loss is kept; one that
     * cannot be read just now is not touched, which throws. A key that is gone for good is renewed, once a call.
     */
    @Synchronized
    fun add(wallet: String, mark: SendMark): Boolean {
        var renewed = false
        val file = try { read(wallet) } catch(e: Damaged) {
            if(e.deadKey) {
                cipher.renew()
                renewed = true
            }
            MarkFile(VERSION, emptyList(), lost = true)
        }
        val had = file.marks.any { it.id == mark.id && it.end == null }
        if(!had) write(wallet, file.copy(marks = file.marks.filter { it.id != mark.id } + mark), mayRenew = !renewed)
        return had
    }

    @Synchronized
    fun remove(wallet: String, id: String) = update(wallet) { marks -> marks.filter { it.id != id } }

    /** Replaces the marks by what [change] makes of them, when that is something else. Throws when they cannot be read or written. */
    @Synchronized
    fun update(wallet: String, change: (List<SendMark>) -> List<SendMark>) {
        val file = read(wallet)
        val changed = change(file.marks)
        if(changed != file.marks) write(wallet, file.copy(marks = changed))
    }

    @Synchronized
    fun delete(wallet: String) {
        val file = fileFor(wallet)
        file.delete()
        //what a write left behind when the app ended in it
        dir.listFiles { f -> f.name.startsWith(file.name + ".") && f.name.endsWith(".tmp") }?.forEach { it.delete() }
    }

    private fun read(wallet: String): MarkFile {
        val file = fileFor(wallet)
        if(!file.exists()) return MarkFile(VERSION, emptyList())
        val sealed = file.readBytes()
        if(sealed.size < MIN_SEALED_BYTES) throw Damaged()
        val plain = try { cipher.open(sealed) } catch(e: javax.crypto.AEADBadTagException) { throw Damaged() } catch(e: Exception) {
            throw if(keyGone(e)) Damaged(deadKey = true) else e
        }
        val read = try { json.decodeFromString(MarkFile.serializer(), plain.decodeToString()) } catch(e: Exception) { throw Damaged() }
        if(read.v != VERSION) throw Damaged()
        return read.copy(marks = read.marks.map { if(it.end == MarkEnd.NOT_SENT) it.copy(end = MarkEnd.PRIVATE_SPENT) else it })
    }

    private fun keyGone(e: Exception) = e.javaClass.name == InscriptionStore.KEY_PERMANENTLY_INVALIDATED

    /** [mayRenew]: a key that is gone for good is renewed and [content] sealed once more; a second failure throws. */
    private fun write(wallet: String, content: MarkFile, mayRenew: Boolean = false) {
        val plain = json.encodeToString(MarkFile.serializer(), content).encodeToByteArray()
        val sealed = try { cipher.seal(plain) } catch(e: Exception) {
            if(!mayRenew || !keyGone(e)) throw e
            cipher.renew()
            cipher.seal(plain)
        }
        dir.mkdirs()
        val target = fileFor(wallet)
        val temp = File.createTempFile(target.name + ".", ".tmp", dir)
        try {
            FileOutputStream(temp).use { it.write(sealed); it.fd.sync() }
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch(e: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temp.delete()
        }
    }

    companion object {
        const val KEY_ALIAS = "sparrow-send-marks"
        private const val VERSION = 1
        /** A sealed file holds at least its 12-byte IV and 16-byte tag. */
        private const val MIN_SEALED_BYTES = 28
    }
}

/** Where a payment that is handed over is noted. */
interface SendRecord {
    /** Notes it, before it is handed over; returns whether it was noted already. Throws when it cannot be noted. */
    suspend fun begin(): Boolean

    /** It is settled at once: accepted, or clearly refused at the first try. */
    suspend fun end()
}

/** The [mark] of a payment, kept in [store] for the wallet named [wallet]: null when it is not open any more, and then nothing is sent. */
class StoredSend(private val store: SendMarkStore, private val wallet: () -> String?, private val mark: SendMark) : SendRecord {
    override suspend fun begin(): Boolean = withContext(Dispatchers.IO) { store.add(checkNotNull(wallet()), mark) }

    override suspend fun end() {
        //a mark that does not go now goes when a sync finds the payment
        withContext(NonCancellable + Dispatchers.IO) { runCatching { wallet()?.let { store.remove(it, mark.id) } } }
    }
}
