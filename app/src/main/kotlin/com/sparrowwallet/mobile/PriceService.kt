package com.sparrowwallet.mobile

import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.Json
import com.sparrowwallet.mobile.crypto.Coin
import android.content.Context
import com.sparrowwallet.mobile.crypto.NetworkPolicy
import com.sparrowwallet.mobile.electrum.HttpEndpoint
import com.sparrowwallet.mobile.electrum.SocksProxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * USD prices per coin from CoinGecko (no API key), by the coin's CoinGecko id: the current
 * spot price (cached a few minutes) and historical daily closes (cached permanently per
 * date — they never change). Fetches are best-effort: on rate limits or network failure
 * callers get null and show a placeholder. A coin with a proxy set has its prices asked through that proxy.
 */
object PriceService {
    private const val CURRENT_URL = "https://api.coingecko.com/api/v3/simple/price?ids=%s&vs_currencies=usd"
    private const val HISTORY_URL = "https://api.coingecko.com/api/v3/coins/%s/history?date=%s&localization=false"

    private val current = HashMap<Coin, Pair<Double, Long>>() // price, fetchedAtMs
    private val mutex = Mutex()

    /** The proxy a coin's price requests go through, or null for none; the repository sets it from the server settings. */
    @Volatile var proxyFor: (Coin) -> SocksProxy? = { null }

    suspend fun currentUsd(coin: Coin): Double? = mutex.withLock {
        current[coin]?.takeIf { System.currentTimeMillis() - it.second < 5 * 60_000 }?.first
            ?: fetch(CURRENT_URL.format(coin.coingeckoId), proxyFor(coin))?.let { parseSpot(it, coin) }
                ?.also { current[coin] = it to System.currentTimeMillis() }
    }

    internal fun parseSpot(json: String, coin: Coin): Double? = runCatching {
        Json.parseToJsonElement(json).jsonObject[coin.coingeckoId]?.jsonObject?.get("usd")?.jsonPrimitive?.double
    }.getOrNull()

    /** USD price of [coin] on the day of [unixSeconds], cached permanently. */
    suspend fun usdOn(context: Context, coin: Coin, unixSeconds: Long): Double? {
        val format = SimpleDateFormat("dd-MM-yyyy", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val day = format.format(Date(unixSeconds * 1000))
        val prefs = context.getSharedPreferences("prices", Context.MODE_PRIVATE)
        // Litecoin keeps the keys cached before other coins existed
        val key = if(coin == Coin.LITECOIN) "usd.$day" else "usd.${coin.id}.$day"
        if(prefs.contains(key)) {
            return prefs.getFloat(key, 0f).toDouble().takeIf { it > 0 }
        }
        val price = mutex.withLock {
            fetch(HISTORY_URL.format(coin.coingeckoId, day), proxyFor(coin))?.let {
                runCatching {
                    JSONObject(it).getJSONObject("market_data").getJSONObject("current_price").getDouble("usd")
                }.getOrNull()
            }
        }
        if(price != null) {
            prefs.edit().putFloat(key, price.toFloat()).apply()
        }
        return price
    }

    internal suspend fun fetch(url: String, proxy: SocksProxy? = null): String? = withContext(Dispatchers.IO) {
        if(NetworkPolicy.blocked) return@withContext null // cached prices still show
        if(proxy != null) return@withContext fetchThrough(proxy, url)
        runCatching {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.setRequestProperty("Accept", "application/json")
            // no pooled keep-alive socket: one left idle when air-gapped mode turns on
            // would still put its close on the wire afterwards
            connection.setRequestProperty("Connection", "close")
            try {
                if(connection.responseCode == 200) connection.inputStream.bufferedReader().readText() else null
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
    }

    /**
     * The same request through a SOCKS proxy, on the socket client the wallet server and the indexers use: the proxy is
     * given the host name, so nothing is looked up or connected to outside it. The connection is not kept.
     */
    private suspend fun fetchThrough(proxy: SocksProxy, url: String): String? = runCatching {
        val uri = URI(url)
        val endpoint = HttpEndpoint("${uri.scheme}://${uri.rawAuthority}", proxy, timeoutMs = 10_000, label = "Prices")
        try {
            endpoint.get((uri.rawPath ?: "") + (uri.rawQuery?.let { "?$it" } ?: ""), "application/json").takeIf { it.status == 200 }?.body
        } finally {
            endpoint.close()
        }
    }.getOrNull()
}
