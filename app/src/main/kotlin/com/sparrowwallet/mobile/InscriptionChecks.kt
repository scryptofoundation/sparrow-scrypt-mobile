package com.sparrowwallet.mobile

import android.content.SharedPreferences
import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.crypto.Network
import com.sparrowwallet.mobile.crypto.NetworkPolicy
import com.sparrowwallet.mobile.electrum.SocksProxy
import com.sparrowwallet.mobile.crypto.track.Verdict
import com.sparrowwallet.mobile.electrum.WalletScanner
import com.sparrowwallet.mobile.electrum.indexer.IndexerOutput
import com.sparrowwallet.mobile.electrum.indexer.Indexers
import com.sparrowwallet.mobile.electrum.indexer.InscriptionIndexer
import com.sparrowwallet.mobile.electrum.inscriptions.CheckPolicy
import com.sparrowwallet.mobile.electrum.inscriptions.InscriptionCheck
import com.sparrowwallet.mobile.electrum.inscriptions.TrackerRun
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.net.URI

/**
 * Where a coin's inscription checks go, per coin and network like desktop: the coin's public indexer, the user's own,
 * or Built-in (on-chain only, no indexer). With nothing saved a coin uses its public indexer where it has one, as on
 * desktop; which server each feature asks is listed on the Server screen ([serversInUse]).
 */
sealed interface InscriptionSetting {
    /** The indexer to ask, or null on Built-in or when the coin has no public indexer on this network. */
    fun url(coin: Coin, network: Network): String?

    fun stored(): String

    data object Public : InscriptionSetting {
        override fun url(coin: Coin, network: Network): String? = Indexers.publicUrl(coin, network)
        override fun stored() = PUBLIC
    }

    data class YourOwn(val customUrl: String) : InscriptionSetting {
        override fun url(coin: Coin, network: Network): String = customUrl.trimEnd('/')
        override fun stored() = "$CUSTOM_PREFIX$customUrl"
    }

    data object BuiltIn : InscriptionSetting {
        override fun url(coin: Coin, network: Network): String? = null
        override fun stored() = BUILT_IN
    }

    companion object {
        const val PUBLIC = "public"
        const val BUILT_IN = "builtin"
        /** What the old app's Save wrote whether or not the user chose it: counts as nothing saved. */
        private const val OLD_OFF = "off"
        private const val CUSTOM_PREFIX = "custom:"

        /** Whether [stored] counts as a saved choice: absent and the old "off" do not. */
        fun isSaved(stored: String?): Boolean = stored != null && stored != OLD_OFF

        /**
         * A saved value, for a coin and network that has a public indexer ([hasPublic]) or not. Anything unreadable
         * (a Your own URL that [checkYourOwnUrl] refuses included) reads as Built-in; a saved "public" where no public
         * indexer exists does too. With nothing saved (absent, or the old "off") it is Public where one exists, unless
         * [defaultChoice] is "builtin": an older app asked once which to use, and that answer still stands.
         */
        fun parse(stored: String?, hasPublic: Boolean, defaultChoice: String?): InscriptionSetting = when {
            !isSaved(stored) -> if(hasPublic && defaultChoice != BUILT_IN) Public else BuiltIn
            stored == PUBLIC -> if(hasPublic) Public else BuiltIn
            stored!!.startsWith(CUSTOM_PREFIX) -> yourOwnSetting(stored.removePrefix(CUSTOM_PREFIX)) ?: BuiltIn
            else -> BuiltIn
        }
    }
}

/**
 * The stored inscription settings: one per coin and network (`inscriptions.<coin>.<network>`), and the answer an older
 * app's one-time question left (`inscriptions.default`), which still decides for coins with nothing saved.
 */
internal class InscriptionPrefs(
    private val prefs: SharedPreferences,
    /** Told after each save (the app clears the indexer readers, so the new choice takes effect at once). */
    private val changed: () -> Unit = {}
) {
    private fun stored(coin: Coin, network: Network): String? = prefs.getString(key(coin, network), null)

    private fun hasPublic(coin: Coin, network: Network): Boolean = Indexers.publicUrl(coin, network) != null

    fun setting(coin: Coin, network: Network): InscriptionSetting =
        InscriptionSetting.parse(stored(coin, network), hasPublic(coin, network), defaultChoice())

    fun save(coin: Coin, network: Network, setting: InscriptionSetting) {
        prefs.edit().putString(key(coin, network), setting.stored()).apply()
        changed()
    }

    /** What an older app's one-time question was answered with ("public" or "builtin"), or null. Read only: it is no longer asked. */
    fun defaultChoice(): String? =
        prefs.getString(DEFAULT_KEY, null)?.takeIf { it == InscriptionSetting.PUBLIC || it == InscriptionSetting.BUILT_IN }

    companion object {
        const val DEFAULT_KEY = "inscriptions.default"

        fun key(coin: Coin, network: Network) = "inscriptions.${coin.id}.${network.id}"
    }
}

/** The public indexer's host for the coin and network, or null when it has none. */
fun publicIndexerHost(coin: Coin, network: Network): String? = Indexers.publicUrl(coin, network)?.let(::indexerHost)

/**
 * Which server each feature of a coin asks, as the settings stand: the plain answer to "who does this app talk to",
 * shown on the Server screen. [walletHost] is the wallet server's host (null when none is set), [ownServer] whether the
 * user entered it, [explorerHost] where transaction links open, [proxy] whether a proxy is set for the coin.
 */
fun serversInUse(coin: Coin, network: Network, walletHost: String?, ownServer: Boolean, checks: InscriptionSetting,
                 explorerHost: String?, proxy: Boolean, airGapped: Boolean): List<Pair<String, String>> {
    if(airGapped) return listOf("Air-gapped" to "No server is contacted")
    val rows = ArrayList<Pair<String, String>>()
    rows.add("Wallet history and sending" to (walletHost?.let { "$it (" + (if(ownServer) "your own server" else "public server") + ")" } ?: "None set"))
    val indexer = checks.url(coin, network)
    rows.add("Inscriptions and runes" to when {
        indexer == null -> "No server: checked on-chain through the wallet server"
        checks == InscriptionSetting.Public -> indexerHost(indexer) + " (public indexer)"
        else -> indexerHost(indexer) + " (your own indexer)"
    })
    if(coin == Coin.LITECOIN) {
        rows.add("Private (MWEB) coins" to "Litecoin network peers, read by the app's own MWEB client")
        if(network != Network.MAINNET) {
            val litVm = com.sparrowwallet.mobile.electrum.litvm.LitVmNetwork.LITEFORGE_TESTNET
            rows.add("LitVM (test mode)" to indexerHost(litVm.rpcUrl) + ", " + indexerHost(litVm.explorerUrl))
        }
    }
    rows.add("Prices" to "api.coingecko.com")
    rows.add("Block explorer links" to (explorerHost?.let { "$it (opens in your browser)" } ?: "None"))
    if(proxy) rows.add("Route" to "The wallet server, inscription checks, prices, MWEB and LitVM go through the proxy you have set")
    return rows
}

/** An indexer URL's host name, or the URL itself when it has none. */
fun indexerHost(url: String): String = runCatching { URI(url).host }.getOrNull() ?: url

/** The Server screen's choices, in this order; Public only where the coin has a public indexer. */
enum class InscriptionChoice {
    PUBLIC, YOUR_OWN, BUILT_IN;

    companion object {
        fun of(setting: InscriptionSetting): InscriptionChoice = when(setting) {
            InscriptionSetting.Public -> PUBLIC
            is InscriptionSetting.YourOwn -> YOUR_OWN
            InscriptionSetting.BuiltIn -> BUILT_IN
        }
    }
}

fun inscriptionChoices(publicUrl: String?): List<InscriptionChoice> =
    listOfNotNull(InscriptionChoice.PUBLIC.takeIf { publicUrl != null }, InscriptionChoice.YOUR_OWN, InscriptionChoice.BUILT_IN)

fun inscriptionChoiceLabel(choice: InscriptionChoice, publicUrl: String?): String = when(choice) {
    InscriptionChoice.PUBLIC -> "Public (${publicUrl?.let(::indexerHost) ?: ""})"
    InscriptionChoice.YOUR_OWN -> "Your own"
    InscriptionChoice.BUILT_IN -> "Built-in"
}

/** A typed or stored Your own URL: [Ok] with the URL to keep, or [Refused] with the reason. */
sealed interface YourOwnUrl {
    data class Ok(val url: String) : YourOwnUrl
    data class Refused(val reason: String) : YourOwnUrl
}

/**
 * Checks a Your own URL: surrounding whitespace trimmed, http or https in any case (kept lowercased), parsed by
 * [URI] with a host and no user name or password.
 */
fun checkYourOwnUrl(raw: String): YourOwnUrl {
    val url = raw.trim()
    val uri = try {
        URI(url)
    } catch(e: java.net.URISyntaxException) {
        return if(url.lowercase().startsWith("http://") || url.lowercase().startsWith("https://")) YourOwnUrl.Refused(NOT_A_URL)
        else YourOwnUrl.Refused(NOT_HTTP)
    }
    val scheme = uri.scheme?.lowercase()
    if(scheme != "http" && scheme != "https") return YourOwnUrl.Refused(NOT_HTTP)
    if(uri.rawUserInfo != null) return YourOwnUrl.Refused("The indexer URL cannot hold a user name or password")
    if(uri.host.isNullOrEmpty()) return YourOwnUrl.Refused(NOT_A_URL)
    return YourOwnUrl.Ok(scheme + url.substring(uri.scheme.length))
}

private const val NOT_HTTP = "The indexer URL must start with http:// or https://"
private const val NOT_A_URL = "Not a valid indexer URL"

/** The Your own setting for a typed URL, or null when [checkYourOwnUrl] refuses it. */
fun yourOwnSetting(url: String): InscriptionSetting.YourOwn? =
    (checkYourOwnUrl(url) as? YourOwnUrl.Ok)?.let { InscriptionSetting.YourOwn(it.url) }

/**
 * The Server screen's Save for the inscription choice. [shown] is the setting the screen opened with (the effective
 * one) and [shownProxy] the proxy saved then; [chosen] and [proxy] are what is being saved.
 * - Unchanged (and, for Your own, through the same proxy): nothing is contacted and nothing is written for it, so a
 *   coin with nothing saved keeps following the notice's answer. [save] gets null.
 * - Public or Built-in: [save] gets it.
 * - A new or changed Your own URL, or a changed proxy: [checkYourOwnIndexer] first; a refusal is returned and [save]
 *   is not called (the server fields are not saved either). With the URL unchanged and only the proxy changed, an
 *   indexer that cannot be reached (offline, a timeout) does not block saving the proxy; a refusal still does.
 * [save] saves the server fields, and the inscription setting when it is not null. Returns the refusal or null.
 */
suspend fun saveInscriptionChoice(shown: InscriptionSetting, shownProxy: SocksProxy?, chosen: InscriptionSetting,
                                  proxy: SocksProxy?, airGapped: Boolean, open: suspend (String) -> InscriptionIndexer,
                                  save: (InscriptionSetting?) -> Unit): String? {
    if(chosen == shown && (chosen !is InscriptionSetting.YourOwn || proxy == shownProxy)) {
        save(null)
        return null
    }
    if(chosen is InscriptionSetting.YourOwn) {
        checkYourOwnIndexer(chosen.customUrl.trimEnd('/'), airGapped, unreachableIsOk = chosen == shown, open = open)?.let { return it }
    }
    save(chosen)
    return null
}

/**
 * Save's check of a Your own indexer: opens it with [open] (in the app, [Indexers.open], which checks its chain and kind)
 * and closes the reader. Returns null when it opened, else the reason to show (the exception's message). With
 * [unreachableIsOk] (an unchanged URL whose proxy changed), a server that cannot be reached is not a reason: only a
 * refusal ([com.sparrowwallet.mobile.electrum.indexer.IndexerException]: another chain, a block 0 mismatch, an unsupported
 * kind, plain http through a proxy, an error answer) is. Air-gapped, it contacts nothing. Cancellation is rethrown.
 */
suspend fun checkYourOwnIndexer(url: String, airGapped: Boolean, unreachableIsOk: Boolean = false,
                                open: suspend (String) -> InscriptionIndexer): String? {
    if(airGapped) return "Off in air-gapped mode"
    val reader = try {
        open(url)
    } catch(e: CancellationException) {
        throw e
    } catch(e: com.sparrowwallet.mobile.electrum.indexer.IndexerException) {
        return e.message ?: "Could not reach the indexer"
    } catch(e: Throwable) {
        return if(unreachableIsOk && e is Exception) null else e.message ?: "Could not reach the indexer"
    }
    reader.close()
    return null
}

/**
 * What the coin's indexer (today's setting, Public or Custom) says: carries (true), clean (false), or no answer (null:
 * checks off, not indexed, unreachable). An indexer that does not index tokens (Nintondo: inscriptions only) cannot
 * clear a coin whose transaction [writesTokens] (a runestone or dunestone), so that "clean" reads as carries.
 */
inline fun indexerCarries(serverAnswer: Boolean?, tokensIndexed: Boolean = true, writesTokens: () -> Boolean = { false }): Boolean? =
    when(serverAnswer) {
        true -> true
        false -> !tokensIndexed && writesTokens()
        null -> null
    }

/**
 * Whether an open [indexer] counts as runes-aware for [coin] (see [coinState] rule 3 (b)): the reader says its rune
 * index is on (an ord server; Nintondo never says so), and only on Litecoin. ord reads `runes` alone, never dunes or
 * junes, so off Litecoin a Runes index says nothing about the chain's tokens. Until a dunes-aware parse exists, no other
 * coin has one. Read it after the pass's outputs call succeeded: ord's reader re-reads its status on each call.
 */
fun runesAwareIndexer(coin: Coin, indexer: InscriptionIndexer?): Boolean =
    indexerMayVouch(coin) && indexer != null && indexer.runesAware

/**
 * Whether any indexer's "nothing" can decide a coin Clean on [coin]'s chain: only where a reader can be runes-aware (see
 * [runesAwareIndexer]), which is Litecoin. There a Clean row may be the indexer's word over a trace cut short, or the
 * trace of a later coin that stopped at such a row. On every other chain a Clean row is the trace's own conclusion, down
 * to the rows it stopped at.
 */
fun indexerMayVouch(coin: Coin): Boolean = coin == Coin.LITECOIN

/**
 * What Send makes of one indexer [output] for the coin at [outpoint]: true when it carries anything (inscriptions, runes
 * or something unlisted), null when there is no usable answer (none, an entry for another outpoint, or not indexed),
 * false only for an indexed answer that carries nothing. On a chain with rune-like tokens ([runeLike]) a clean that is
 * not [runesAware] is no answer either, so it can never stand in for the postage-value hold (an ord server on Dogecoin,
 * Pepecoin or Junkcoin cannot see dunes, whatever its rune index says).
 */
fun sendAnswer(output: IndexerOutput?, outpoint: String, runesAware: Boolean, runeLike: Boolean): Boolean? = when {
    output == null || output.outpoint != outpoint -> null
    output.carries -> true
    !output.indexed -> null
    runeLike && !runesAware -> null
    else -> false
}

/**
 * The indexer readers Send asks, one per coin, network, URL and proxy, each obtained only through [open] (in the app
 * [Indexers.open], whose chain check, block 0 included, is what makes its answers usable). A reader is opened at most
 * once per pass (under a lock of its own key, so a slow indexer never holds up another) and asked once per pass for all
 * the coins it has no kept answer for, within [passDeadlineMs] overall. Answers for confirmed coins are kept with their
 * reader (an unspent output's answer does not change), and only consulted once the reader is in hand. Any failure (the
 * open, or the reader's call: unreachable, 429, wrong chain, unreadable, closed, past the deadline) is no answer for
 * every coin of the pass, and drops and closes the reader with its kept answers. A failed open is remembered for
 * [FAILED_OPEN_MS], so a dead indexer is not tried again on every Send. Cancellation is rethrown.
 *
 * [clear] (a server or inscription setting changed) closes every reader, the ones lent to a check run included
 * ([lend]): a closed reader refuses every further call, so a pass or a run still going asks nothing more over the old
 * URL or proxy.
 */
internal class IndexerReaders(
    private val now: () -> Long = System::currentTimeMillis,
    private val passDeadlineMs: Long = SEND_PASS_DEADLINE_MS,
    private val open: suspend (String, Coin, Network, SocksProxy?) -> InscriptionIndexer =
        { url, coin, network, proxy -> Indexers.open(url, coin, network, proxy) }
) {
    /**
     * One pass's answers by outpoint (see [sendAnswer]), whether its clean answers are runes-aware, and whether a clean
     * one also rules out tokens written by the coin's creating transaction ([tokensIndexed]: any reader but Nintondo's,
     * as before part B; see [indexerCarries]).
     */
    class Answers(val byOutpoint: Map<String, Boolean?>, val runesAware: Boolean, val tokensIndexed: Boolean = true) {
        fun of(outpoint: String): Boolean? = byOutpoint[outpoint]
    }

    private data class Key(val coin: Coin, val network: Network, val url: String, val proxy: SocksProxy?)

    private val readers = java.util.concurrent.ConcurrentHashMap<Key, InscriptionIndexer>()
    private val kept = java.util.concurrent.ConcurrentHashMap<Key, java.util.concurrent.ConcurrentHashMap<String, IndexerOutput>>()
    private val locks = java.util.concurrent.ConcurrentHashMap<Key, kotlinx.coroutines.sync.Mutex>()
    private val failedAt = java.util.concurrent.ConcurrentHashMap<Key, Long>()
    /** When a holds-only reader last answered "unknown" for a coin, by outpoint (in memory: see [answers]). */
    private val unknownAt = java.util.concurrent.ConcurrentHashMap<Key, java.util.concurrent.ConcurrentHashMap<String, Long>>()
    private val lent = java.util.concurrent.ConcurrentHashMap.newKeySet<InscriptionIndexer>()
    /** Readers whose open is still in flight (a Send pass's or a check run's, see [openWithin]): [clear] closes them too. */
    internal val opening: MutableSet<InscriptionIndexer> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Bumped by [clear], so a reader opened before a settings change and lent after it is closed at once. */
    @Volatile var generation = 0
        private set

    /**
     * The answers for [coins] under [setting]: none, with nothing contacted, on Built-in, with no indexer for the coin,
     * when [airGapped], or for no coins.
     *
     * A reader that can only add holds (Nintondo's, or one that is not runes-aware on a chain with rune-like tokens) is
     * asked only about coins not in [decided] (coins the stored results already hold) and not answered "unknown" for
     * less than [InscriptionChecker.ASKED_FRESH_MS] ago; it is asked in pieces (a coin at a time when it
     * [InscriptionIndexer.asksOneAtATime]), and a pass cut by its deadline keeps the CARRYING answers received before the
     * cut, or before an error in a later piece (a hold is always safe): any other answer from that pass is dropped, and
     * the coins not reached have none. A reader that can vouch for "nothing" is asked about every coin in one pass, and a
     * pass cut short gives no answers. A
     * timeout or a 429 is remembered like a failed open, so the next pass does not stall on it again. An unasked coin has
     * no answer, exactly as an unknown one.
     */
    suspend fun answers(setting: InscriptionSetting, coin: Coin, network: Network, proxy: SocksProxy?,
                        coins: List<com.sparrowwallet.mobile.electrum.Utxo>, airGapped: Boolean = NetworkPolicy.blocked,
                        gen: Int = generation, decided: Set<String> = emptySet()): Answers {
        //[gen] is the generation the setting and proxy were read in (the caller takes it before reading them): once a
        //change bumps it, this pass opens and asks nothing
        //One deadline for the whole pass, the open included; past it the reader is closed, which ends a blocked request
        val deadline = System.nanoTime() + passDeadlineMs * 1_000_000L
        val expired = { System.nanoTime() >= deadline }
        val outpoints = coins.map { "${it.txHash}:${it.txPos}" }
        val url = setting.url(coin, network)
        val tokensIndexed = url == null || !Indexers.isNintondo(url)
        val none = Answers(outpoints.associateWith { null }, false, tokensIndexed)
        if(url == null || airGapped || coins.isEmpty()) return none
        val key = Key(coin, network, url, proxy)
        val reader = reader(key, gen, expired) ?: return none
        val keptHere = kept.computeIfAbsent(key) { java.util.concurrent.ConcurrentHashMap() }
        val runeLike = com.sparrowwallet.mobile.crypto.track.ChainRules.hasRuneLikeTokens(coin)
        val holdsOnly = !tokensIndexed || (runeLike && !runesAwareIndexer(coin, reader))
        val unknownHere = unknownAt.computeIfAbsent(key) { java.util.concurrent.ConcurrentHashMap() }
        val freshFrom = now() - InscriptionChecker.ASKED_FRESH_MS
        val ask = outpoints.distinct().filter { op ->
            !keptHere.containsKey(op) && (!holdsOnly || (op !in decided && (unknownHere[op]?.let { it < freshFrom } ?: true)))
        }
        val outputs = HashMap<String, IndexerOutput>()
        val pieces = if(!holdsOnly) listOf(ask) else ask.chunked(if(reader.asksOneAtATime) 1 else 100)
        for(piece in pieces) {
            if(piece.isEmpty()) continue
            val answered = try {
                stopWhenTimeUp(expired) { reader.outputs(piece) }
            } catch(e: CancellationException) {
                throw e
            } catch(e: com.sparrowwallet.mobile.electrum.RateLimitedException) {
                //A 429 is remembered like a failed open
                failedAt[key] = now()
                drop(key, reader)
                if(!holdsOnly) return none
                //Like the deadline: the carrying answers already in stand
                outputs.entries.removeAll { !it.value.carries }
                break
            } catch(e: Exception) {
                drop(key, reader)
                if(!holdsOnly) return none
                //An error in a later piece (a failed request, a reader closed by a settings change) is like the deadline
                outputs.entries.removeAll { !it.value.carries }
                break
            }
            if(answered == null) {
                //Past the deadline: remembered like a failed open, and the reader is closed (which ends a blocked request)
                failedAt[key] = now()
                drop(key, reader)
                if(!holdsOnly) return none
                //Only the carrying answers of a cut-short pass stand
                outputs.entries.removeAll { !it.value.carries }
                break
            }
            outputs.putAll(answered)
        }
        val runesAware = runesAwareIndexer(coin, reader)
        if(holdsOnly) {
            val at = now()
            for((op, output) in outputs) {
                if(output.carries) unknownHere.remove(op) else if(!output.indexed) unknownHere[op] = at
            }
        }
        val confirmed = coins.filter { it.height > 0 }.map { "${it.txHash}:${it.txPos}" }.toSet()
        val byOutpoint = LinkedHashMap<String, Boolean?>()
        for(outpoint in outpoints) {
            val output = outputs[outpoint]?.takeIf { it.outpoint == outpoint } ?: keptHere[outpoint]
            if(outpoint in outputs && output != null && output.indexed && outpoint in confirmed) keptHere[outpoint] = output
            byOutpoint[outpoint] = sendAnswer(output, outpoint, runesAware, runeLike)
        }
        return Answers(byOutpoint, runesAware, tokensIndexed)
    }

    /**
     * The open reader for [key], opening it once if needed (before [expired]; an open that finishes later is closed); null
     * (and nothing kept for it) when it cannot be opened, when it failed to open less than [FAILED_OPEN_MS] ago, or when
     * the settings changed since the pass read them ([gen]), whether before it got its key's lock, while it opened, or
     * as it was put in the map (then it is taken out and closed, so it cannot escape [clear]).
     */
    private suspend fun reader(key: Key, gen: Int, expired: () -> Boolean): InscriptionIndexer? =
        locks.computeIfAbsent(key) { kotlinx.coroutines.sync.Mutex() }.withLock {
            if(gen != generation) return@withLock null
            readers[key]?.let { return@withLock it }
            failedAt[key]?.let { if(now() - it < FAILED_OPEN_MS) return@withLock null }
            kept.remove(key)
            val reader = try {
                openWithin(expired, opening) { open(key.url, key.coin, key.network, key.proxy) }
            } catch(e: CancellationException) {
                throw e
            } catch(e: Exception) {
                null
            }
            if(reader == null) {
                //An open a settings change cut short is not a failure of the indexer
                if(gen == generation) failedAt[key] = now()
                return@withLock null
            }
            failedAt.remove(key)
            readers[key] = reader
            if(gen != generation) {
                readers.remove(key, reader)
                runCatching { reader.close() }
                return@withLock null
            }
            reader
        }

    private fun drop(key: Key, reader: InscriptionIndexer) {
        if(readers.remove(key, reader)) {
            kept.remove(key)
        }
        runCatching { reader.close() }
    }

    /**
     * Registers a check run's own reader, opened when [generation] was [openedAt], so [clear] closes it too. Returns false
     * (and closes it) when the settings changed since it was opened.
     */
    fun lend(reader: InscriptionIndexer, openedAt: Int): Boolean {
        lent.add(reader)
        if(openedAt != generation) {
            lent.remove(reader)
            runCatching { reader.close() }
            return false
        }
        return true
    }

    fun giveBack(reader: InscriptionIndexer) {
        lent.remove(reader)
    }

    /**
     * Closes every reader (the lent ones and those still opening too) and forgets every answer and failure: a server or
     * inscription setting changed.
     */
    fun clear() {
        generation++
        val open = ArrayList(readers.values) + ArrayList(lent) + ArrayList(opening)
        readers.clear()
        kept.clear()
        failedAt.clear()
        unknownAt.clear()
        open.forEach { runCatching { it.close() } }
    }

    companion object {
        /** How long a failed open is remembered before the indexer is tried again. */
        const val FAILED_OPEN_MS = 60_000L

        /** The most one Send pass waits for its indexer answers in all (Nintondo is asked one coin at a time). */
        const val SEND_PASS_DEADLINE_MS = 30_000L
    }
}

/** The coin's server proxy, which indexer requests take too; null when none is set. */
fun indexerProxy(server: WalletRepository.ServerSettings?): SocksProxy? =
    server?.takeIf { it.useProxy }?.let { SocksProxy(it.proxyHost, it.proxyPort) }

/** The proxy for a coin's prices, given its settings per network in order of preference: the first one that sets a proxy. */
fun priceProxy(settings: List<WalletRepository.ServerSettings?>): SocksProxy? = settings.firstNotNullOfOrNull(::indexerProxy)

/**
 * Send's decision for each of the [ready] coins (outpoint to coin): the effective [setting]'s indexer asked once through
 * [readers] (nothing on Built-in or [airGapped], nor when [generation], taken before the setting and proxy were read,
 * is stale), then [classifyCoins] with the wallet's stored [results] (ignored for a coin the check does not cover).
 * [marks] are the indexer marks the check run kept for coins its last listing left out: a ready coin with no row of its
 * own but such a mark gets a row carrying that mark ([InscriptionCheck.runes], held by [coinState] rule 2), exactly as
 * its stored row would have. [writesTokens] reads whether the coin's creating transaction writes a runestone or
 * dunestone; [localMayCarry] is the local guess, asked only when nothing else decides.
 */
internal suspend fun classifySend(ready: Map<String, com.sparrowwallet.mobile.electrum.Utxo>, results: Map<String, InscriptionCheck>?,
                                  coin: Coin, network: Network, setting: InscriptionSetting, proxy: SocksProxy?,
                                  readers: IndexerReaders, airGapped: Boolean,
                                  writesTokens: suspend (com.sparrowwallet.mobile.electrum.Utxo) -> Boolean,
                                  localMayCarry: suspend (com.sparrowwallet.mobile.electrum.Utxo) -> Boolean,
                                  marks: Map<String, KeptMark> = emptyMap(),
                                  generation: Int = readers.generation): CoinStates {
    val covered = com.sparrowwallet.mobile.crypto.track.ChainRules.covers(coin)
    //Coins the stored results already hold (Inscribed, marked, or with a kept mark): a holds-only reader is not asked
    val decided = if(!covered) emptySet() else
        results.orEmpty().values.filter { it.verdict == Verdict.INSCRIBED || it.runes }.map { it.outpoint }.toSet() + marks.keys
    val answers = readers.answers(setting, coin, network, proxy, ready.values.toList(), airGapped, generation, decided)
    return classifyCoins(ready.keys.toList(), if(covered) withKeptMarks(results, marks, ready) else null, covered,
        com.sparrowwallet.mobile.crypto.track.ChainRules.hasRuneLikeTokens(coin), answers.runesAware,
        { op -> indexerCarries(answers.of(op), answers.tokensIndexed) { writesTokens(ready.getValue(op)) } }
    ) { op -> localMayCarry(ready.getValue(op)) }
}

/**
 * Send's [classifySend] writesTokens: whether the coin's [creatingTx] (null when the server cannot give it) writes a
 * runestone or dunestone ([com.sparrowwallet.mobile.crypto.CarrierScan.writesTokens]).
 */
internal suspend fun sendWritesTokens(creatingTx: suspend () -> com.sparrowwallet.mobile.crypto.RawTx.Parsed?): Boolean =
    creatingTx()?.let { com.sparrowwallet.mobile.crypto.CarrierScan.writesTokens(it) } == true

/**
 * Send's [classifySend] localMayCarry: the coin's value is its chain's postage, or its [creatingTx] marks its outputs
 * (an inscription, a runestone or a dunestone; [com.sparrowwallet.mobile.crypto.CarrierScan.mayCarry]). A postage value
 * needs no transaction read; a transaction the server cannot give leaves the value rule.
 */
internal suspend fun sendLocalMayCarry(coin: Coin, utxo: com.sparrowwallet.mobile.electrum.Utxo,
                                       creatingTx: suspend () -> com.sparrowwallet.mobile.crypto.RawTx.Parsed?): Boolean {
    if(utxo.value in com.sparrowwallet.mobile.crypto.CarrierScan.postage(coin)) return true
    return com.sparrowwallet.mobile.crypto.CarrierScan.mayCarry(coin, creatingTx(), utxo.txPos, utxo.value)
}

/** The kept-mark reason on a row Send builds for a listed coin that has only its kept mark. */
const val KEPT_MARK_REASON = "An indexer said this coin carries something"

/**
 * [results] with a row for each of the [ready] coins that has a kept mark in [marks] and no row: Unchecked, carrying the
 * mark ([InscriptionCheck.runes]) and its rune balances. A coin with a row keeps it. Null [results] (no readable file)
 * stays null: the marks live in that file.
 */
private fun withKeptMarks(results: Map<String, InscriptionCheck>?, marks: Map<String, KeptMark>,
                          ready: Map<String, com.sparrowwallet.mobile.electrum.Utxo>): Map<String, InscriptionCheck>? {
    if(results == null || marks.isEmpty()) return results
    val rows = results.values.associateBy { it.outpoint }
    val added = HashMap<String, InscriptionCheck>()
    for((outpoint, utxo) in ready) {
        val mark = marks[outpoint] ?: continue
        if(outpoint in rows) continue
        added[outpoint] = InscriptionCheck(utxo.txHash, utxo.txPos, Verdict.UNCHECKED, InscriptionCheck.Source.BUILT_IN, true,
            emptyList(), KEPT_MARK_REASON, null, emptyList(), runeList = mark.runeList)
    }
    return if(added.isEmpty()) results else results + added
}

/**
 * The reader a check run uses, and the source its answers count as. [reader] null with a [source] means the setting
 * names an indexer that could not be opened: the run falls back to Built-in and says the indexer is unreachable.
 */
class CheckIndexer(val reader: InscriptionIndexer?, val source: InscriptionCheck.Source?)

/** The source a check run's indexer answers count as under [setting]: null when it names none (Built-in, air-gapped). */
fun checkSource(setting: InscriptionSetting, coin: Coin, network: Network, airGapped: Boolean): InscriptionCheck.Source? = when {
    airGapped || setting.url(coin, network) == null -> null
    setting is InscriptionSetting.YourOwn -> InscriptionCheck.Source.YOUR_OWN
    else -> InscriptionCheck.Source.PUBLIC
}

/**
 * Opens the check run's reader for [setting] with [open] (in the app [Indexers.open]): none on Built-in, with no indexer
 * for the coin, or when [airGapped], contacting nothing. A failed open (unreachable, wrong chain, an unsupported kind,
 * plain http through the proxy, a malformed URL) is no reader, not an error; so is an open still going when [timeUp]
 * says the run's time is up or after [INDEXER_DEADLINE_MS] (see [openWithin]: it is stopped and what it holds closed).
 * While it opens, the reader is in [track] (the readers' [IndexerReaders.opening]), so a settings change closes it.
 * Cancellation is rethrown.
 */
suspend fun openCheckIndexer(setting: InscriptionSetting, coin: Coin, network: Network, proxy: SocksProxy?, airGapped: Boolean,
                             timeUp: () -> Boolean = { false },
                             track: MutableSet<InscriptionIndexer>? = null,
                             open: suspend (String, Coin, Network, SocksProxy?) -> InscriptionIndexer): CheckIndexer {
    val source = checkSource(setting, coin, network, airGapped) ?: return CheckIndexer(null, null)
    val url = setting.url(coin, network)!!
    val deadline = System.nanoTime() + INDEXER_DEADLINE_MS * 1_000_000L
    return try {
        CheckIndexer(openWithin({ timeUp() || System.nanoTime() >= deadline }, track) { open(url, coin, network, proxy) }, source)
    } catch(e: CancellationException) {
        throw e
    } catch(e: Exception) {
        CheckIndexer(null, source)
    }
}

/**
 * Runs an indexer [open] until it gives its reader or [expired]. The reader [Indexers.open] builds is seen before its
 * first request ([com.sparrowwallet.mobile.electrum.indexer.IndexerOpening]) and kept in [track] while the open runs, so
 * a settings change ([IndexerReaders.clear]) can close it mid-open. On giving up, the open is cancelled and the reader
 * it holds is closed at once (a request in flight ends, later ones are refused), and one it delivers late is closed: an
 * abandoned open asks nothing more. Null when it gave up; its failure, cancellation included, is rethrown.
 */
internal suspend fun openWithin(expired: () -> Boolean, track: MutableSet<InscriptionIndexer>?,
                                open: suspend () -> InscriptionIndexer): InscriptionIndexer? {
    val held = java.util.concurrent.ConcurrentHashMap.newKeySet<InscriptionIndexer>()
    val gaveUp = java.util.concurrent.atomic.AtomicBoolean(false)
    val seen = com.sparrowwallet.mobile.electrum.indexer.IndexerOpening { reader ->
        held.add(reader)
        track?.add(reader)
        if(gaveUp.get()) runCatching { reader.close() }
    }
    try {
        val reader = kotlinx.coroutines.withContext(seen) {
            stopWhenTimeUp(expired, late = { runCatching { it.close() } }) { open() }
        }
        if(reader == null) {
            gaveUp.set(true)
            held.forEach { runCatching { it.close() } }
        }
        return reader
    } finally {
        track?.removeAll(held)
    }
}

/**
 * Runs [block] until it ends or [timeUp] says the time is up (asked before it starts and about four times a second), then
 * gives up on it: null, and the block cancelled; a result it still delivers is handed to [late]. The block runs apart
 * from the caller, so giving up does not wait for a request it is blocked in. Its failure, cancellation included, is
 * rethrown.
 */
internal suspend fun <T> stopWhenTimeUp(timeUp: () -> Boolean, late: ((T) -> Unit)? = null, block: suspend () -> T): T? {
    if(timeUp()) return null
    val scope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.currentCoroutineContext().minusKey(kotlinx.coroutines.Job) + kotlinx.coroutines.SupervisorJob())
    val work = scope.async { block() }
    try {
        while(!work.isCompleted) {
            if(timeUp()) {
                if(late != null) {
                    work.invokeOnCompletion { cause -> if(cause == null) scope.launch { runCatching { late(work.await()) } } }
                }
                return null
            }
            kotlinx.coroutines.withTimeoutOrNull(TIME_UP_POLL_MS) { work.join() }
        }
        return work.await()
    } finally {
        if(!work.isCompleted) work.cancel()
    }
}

private const val TIME_UP_POLL_MS = 250L

/** How long a check run waits for its indexer's open, and then for its outputs answer; past it, no answer. */
internal const val INDEXER_DEADLINE_MS = 30_000L

/** What Send may do with a ready coin: spend it freely, hold it back, or use it last with a warning. */
enum class CoinState { CLEAN, HELD, UNCHECKED }

/**
 * A coin's [CoinState]; the first rule that matches decides.
 * 1. The indexer (today's setting, Public or Custom) says it carries, its tokens caveat included: HELD.
 * 2. Its check is Inscribed, or the indexer reported runes on it: HELD. A "may carry runes" check (a runestone or
 *    dunestone in its creating transaction, over a Clean trace) is HELD unless an indexer that indexes runes
 *    ([runesIndexed]) answered clean: then CLEAN when the check is proven against its block, else UNCHECKED.
 * 3. Its check is Clean, complete and proven against a mined block: CLEAN when the coin came straight out of MWEB (its
 *    check's [InscriptionCheck.mwebPegOut]: its creating transaction is a confirmed HogEx, so it has no history to carry
 *    an inscription or runes, whatever its value), (a) the chain has no rune-like protocol ([runeLike] false), (b) an
 *    indexer that indexes runes answered clean, or (c) [localMayCarry] does not flag it; otherwise HELD. The trace
 *    cannot see runes, which reach a coin without a runestone in its creating transaction.
 * 4. Any other check for it (Unchecked, cut short, or a provisional Clean): HELD when [localMayCarry] flags it and either
 *    no indexer answered or, on a rune-like chain, the indexer's clean answer is not runes-aware; else UNCHECKED.
 * 5. No check for it but the wallet has results (a coin newer than the last run): the same as rule 4.
 * 6. The wallet has no results at all (never checked, or a coin the check does not cover): today's rule, the
 *    indexer's clean answer or else [localMayCarry].
 * So a coin the local rule flags stays held until a proven check or the indexer clears it. [localMayCarry] is asked
 * only when nothing else decides. The defaults are the safe side: a rune-like chain and no runes-aware indexer.
 */
inline fun coinState(check: InscriptionCheck?, indexerSaysCarries: Boolean?, localMayCarry: () -> Boolean,
                     hasAnyResults: Boolean, runeLike: Boolean = true, runesIndexed: Boolean = false): CoinState {
    val runesClean = runesIndexed && indexerSaysCarries == false
    return when {
        indexerSaysCarries == true -> CoinState.HELD
        check != null && (check.verdict == Verdict.INSCRIBED || check.runes) -> CoinState.HELD
        //CheckPolicy writes this reason only over a Clean trace, so with the runes question answered it is that trace's verdict
        check != null && check.reason == CheckPolicy.MAY_CARRY_RUNES ->
            if(!runesClean) CoinState.HELD else if(check.proven && check.found.isEmpty()) CoinState.CLEAN else CoinState.UNCHECKED
        check != null && check.verdict == Verdict.CLEAN && CheckPolicy.complete(check) && check.proven ->
            if(check.mwebPegOut == true || !runeLike || runesClean || !localMayCarry()) CoinState.CLEAN else CoinState.HELD
        check != null || hasAnyResults ->
            if((indexerSaysCarries == null || (runeLike && !runesClean)) && localMayCarry()) CoinState.HELD else CoinState.UNCHECKED
        indexerSaysCarries == false -> CoinState.CLEAN
        localMayCarry() -> CoinState.HELD
        else -> CoinState.CLEAN
    }
}

fun coinState(check: InscriptionCheck?, indexerSaysCarries: Boolean?, localMayCarry: Boolean, hasAnyResults: Boolean,
              runeLike: Boolean = true, runesIndexed: Boolean = false): CoinState =
    coinState(check, indexerSaysCarries, { localMayCarry }, hasAnyResults, runeLike, runesIndexed)

/** What Send may do with each ready coin, by outpoint, from [classifyCoins]. */
internal class CoinStates(private val states: Map<String, CoinState>, private val inscribed: Set<String>) {
    /** A coin that was not classified (not ready to spend) reads as held, never as clean. */
    fun state(outpoint: String): CoinState = states[outpoint] ?: CoinState.HELD

    fun state(u: WalletScanner.ChainUtxo): CoinState = state(outpoint(u))

    /** Whether the coin's check found inscriptions on it. */
    fun inscribed(outpoint: String): Boolean = outpoint in inscribed

    fun inscribed(u: WalletScanner.ChainUtxo): Boolean = inscribed(outpoint(u))
}

/**
 * Decides each of the ready [coins] (outpoints) by [coinState]. [results] are the wallet's stored checks, or null when it
 * has no readable results file (never checked): an empty map still counts as checked. A coin the check does not
 * [covered] (Luckycoin, Dingocoin) ignores any results and keeps today's rule. [runeLike] is
 * [com.sparrowwallet.mobile.crypto.track.ChainRules.hasRuneLikeTokens] of the coin, [runesIndexed] whether the indexer
 * (if it answers) indexes runes. [indexer] is the old setting's answer (see [indexerCarries]); [localMayCarry] the local
 * guess, asked only when nothing else decides.
 */
internal suspend fun classifyCoins(coins: List<String>, results: Map<String, InscriptionCheck>?, covered: Boolean,
                                   runeLike: Boolean, runesIndexed: Boolean,
                                   indexer: suspend (String) -> Boolean?, localMayCarry: suspend (String) -> Boolean): CoinStates {
    val checks = if(covered) results?.values?.associateBy { it.outpoint } else null
    val states = HashMap<String, CoinState>()
    for(coin in coins) {
        states[coin] = coinState(checks?.get(coin), indexer(coin), { localMayCarry(coin) }, checks != null, runeLike, runesIndexed)
    }
    return CoinStates(states, checks.orEmpty().values.filter { it.verdict == Verdict.INSCRIBED }.map { it.outpoint }.toSet())
}

/**
 * Whether a stored row is worth a new trace: it has no block (so it cannot stand), or it is Unchecked and not a dead
 * end (budget, server error, time, unknown height). Clean, Inscribed and dead-end rows with their block stand.
 */
fun retryable(check: InscriptionCheck): Boolean =
    check.blockHash == null || (check.verdict == Verdict.UNCHECKED && !TrackerRun.deadEnd(check))

/**
 * Whether the background worker runs a wallet's inscription check: [due] (its scan saw something new, see
 * [SyncBaseline.inscriptionCheckDue]), no readable results file yet ([stored] null), or a [retryable] row. Otherwise
 * it skips the check entirely: no second address walk, no block-hash calls.
 */
fun inscriptionCheckNeeded(due: Boolean, stored: Map<String, InscriptionCheck>?): Boolean =
    due || stored == null || stored.values.any { retryable(it) }

private fun coins(count: Int): String = "$count ${if(count == 1) "coin" else "coins"}"

/**
 * The Send screen's line about held coins; [inscribed] when every held coin has an Inscribed check. For a move into MWEB
 * ([pegIn]) there is no box: held coins are never moved there, whatever [included] says.
 */
fun heldCopy(count: Int, amount: String, inscribed: Boolean, included: Boolean, pegIn: Boolean = false): String =
    "${coins(count)} ($amount) " + when {
        pegIn && inscribed -> "held back: they carry inscriptions. Held coins are not moved into MWEB."
        pegIn -> "held back: they may carry an inscription or tokens. Held coins are not moved into MWEB."
        included && inscribed -> "that carry inscriptions can be spent. Anything they carry could be lost."
        included -> "that may carry an inscription or tokens can be spent. Anything they carry could be lost."
        inscribed -> "held back: they carry inscriptions."
        else -> "held back: they may carry an inscription or tokens."
    }

/** The Send screen's line when a sweep (a Send max, peg-ins included) leaves the Unchecked coins out. */
fun uncheckedLeftOutCopy(count: Int, amount: String): String =
    "${coins(count)} ($amount) not yet checked for inscriptions ${if(count == 1) "is" else "are"} left out."

/** The review's note for a payment that spends held coins the user included. */
fun heldWarning(count: Int): String = "This payment uses $count held ${if(count == 1) "coin" else "coins"}."

/** The review's warning for a payment that spends Unchecked coins. */
fun uncheckedWarning(count: Int): String =
    "This payment uses ${coins(count)} that ${if(count == 1) "has" else "have"} not been checked for inscriptions."
