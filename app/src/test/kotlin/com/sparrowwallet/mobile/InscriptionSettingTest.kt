package com.sparrowwallet.mobile

import com.sparrowwallet.mobile.crypto.Coin
import com.sparrowwallet.mobile.crypto.Network
import com.sparrowwallet.mobile.crypto.NetworkPolicy
import com.sparrowwallet.mobile.electrum.indexer.Indexers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InscriptionSettingTest {
    private fun parse(stored: String?, hasPublic: Boolean = true, defaultChoice: String? = null) =
        InscriptionSetting.parse(stored, hasPublic, defaultChoice)

    @Test
    fun parseTable() {
        assertEquals(InscriptionSetting.Public, parse("public"))
        assertEquals(InscriptionSetting.BuiltIn, parse("public", hasPublic = false), "a saved Public on a coin with no public indexer")
        assertEquals(InscriptionSetting.YourOwn("http://192.168.1.5:8085"), parse("custom:http://192.168.1.5:8085"))
        assertEquals(InscriptionSetting.YourOwn("https://ord.example"), parse("custom:https://ord.example", hasPublic = false))
        assertEquals(InscriptionSetting.BuiltIn, parse("custom:ftp://x"), "a stored URL that is not http(s)")
        assertEquals(InscriptionSetting.BuiltIn, parse("builtin"))
        assertEquals(InscriptionSetting.Public, parse("off"), "a saved Off counts as nothing saved, so the default applies")
        assertEquals(InscriptionSetting.BuiltIn, parse("off", defaultChoice = "builtin"))
        assertEquals(InscriptionSetting.Public, parse("off", defaultChoice = "public"), "a saved Off counts as nothing saved")
        assertEquals(InscriptionSetting.BuiltIn, parse("off", hasPublic = false, defaultChoice = "public"))
        assertEquals(InscriptionSetting.BuiltIn, parse("garbage", defaultChoice = "public"))
        assertEquals(InscriptionSetting.BuiltIn, parse("custom:http://a b"), "a malformed stored URL")
        assertEquals(InscriptionSetting.BuiltIn, parse("custom:http://user:pw@host"), "a stored URL with a user name")
        assertEquals(InscriptionSetting.BuiltIn, parse("custom:http://"), "a stored URL with no host")
        assertEquals(InscriptionSetting.YourOwn("http://Host:8085"), parse("custom:HTTP://Host:8085"))
        //nothing saved: Public where one exists, unless an older app's question was answered Built-in
        assertEquals(InscriptionSetting.Public, parse(null))
        assertEquals(InscriptionSetting.Public, parse(null, defaultChoice = "public"))
        assertEquals(InscriptionSetting.BuiltIn, parse(null, hasPublic = false, defaultChoice = "public"))
        assertEquals(InscriptionSetting.BuiltIn, parse(null, defaultChoice = "builtin"))
        assertEquals(InscriptionSetting.Public, parse(null, defaultChoice = "something else"), "an unknown answer is no answer")
    }

    @Test
    fun storedRoundTrips() {
        assertEquals("public", InscriptionSetting.Public.stored())
        assertEquals("builtin", InscriptionSetting.BuiltIn.stored())
        assertEquals("custom:http://10.0.0.2:8085", InscriptionSetting.YourOwn("http://10.0.0.2:8085").stored())
        for(s in listOf(InscriptionSetting.Public, InscriptionSetting.BuiltIn, InscriptionSetting.YourOwn("https://ord.example:8080/"))) {
            assertEquals(s, parse(s.stored()))
        }
    }

    @Test
    fun urlPerCoin() {
        assertEquals("https://ordliteverse.com", InscriptionSetting.Public.url(Coin.LITECOIN, Network.MAINNET))
        assertEquals("https://pepe-mainnet-api.nintondo.io", InscriptionSetting.Public.url(Coin.PEPECOIN, Network.MAINNET))
        assertNull(InscriptionSetting.Public.url(Coin.JUNKCOIN, Network.MAINNET))
        assertNull(InscriptionSetting.BuiltIn.url(Coin.LITECOIN, Network.MAINNET))
        assertEquals("http://10.0.0.2:8085", InscriptionSetting.YourOwn("http://10.0.0.2:8085/").url(Coin.JUNKCOIN, Network.MAINNET))
    }

    /** With nothing saved a coin uses its public indexer where it has one, as on desktop; no question is asked first. */
    @Test
    fun publicIsTheDefaultWhereAPublicIndexerExists() {
        val prefs = InscriptionPrefs(FakePrefs())
        assertNull(prefs.defaultChoice())
        assertEquals(InscriptionSetting.Public, prefs.setting(Coin.LITECOIN, Network.MAINNET))
        assertEquals("https://ordliteverse.com", prefs.setting(Coin.LITECOIN, Network.MAINNET).url(Coin.LITECOIN, Network.MAINNET))
        assertEquals(InscriptionSetting.Public, prefs.setting(Coin.DOGECOIN, Network.MAINNET))
        assertEquals(InscriptionSetting.Public, prefs.setting(Coin.PEPECOIN, Network.TESTNET))
        assertEquals(InscriptionSetting.BuiltIn, prefs.setting(Coin.JUNKCOIN, Network.MAINNET), "no public indexer")
        assertEquals(InscriptionSetting.BuiltIn, prefs.setting(Coin.LITECOIN, Network.TESTNET), "no public indexer")
    }

    /** An older app asked once which to use. "Built-in" then still means no indexer for coins with nothing saved. */
    @Test
    fun anOlderBuiltInAnswerStillStands() {
        val raw = FakePrefs()
        raw.edit().putString(InscriptionPrefs.DEFAULT_KEY, "builtin").apply()
        val prefs = InscriptionPrefs(raw)
        assertEquals("builtin", prefs.defaultChoice())
        for(coin in Coin.entries) for(network in Network.entries) {
            assertNull(prefs.setting(coin, network).url(coin, network), "$coin $network")
        }
        //a choice saved on the Server screen still wins over it
        prefs.save(Coin.DOGECOIN, Network.MAINNET, InscriptionSetting.Public)
        assertEquals(InscriptionSetting.Public, prefs.setting(Coin.DOGECOIN, Network.MAINNET))
        assertEquals(InscriptionSetting.BuiltIn, prefs.setting(Coin.LITECOIN, Network.MAINNET))
    }

    @Test
    fun aSavedChoiceWinsOverTheDefault() {
        val prefs = InscriptionPrefs(FakePrefs())
        prefs.save(Coin.DOGECOIN, Network.MAINNET, InscriptionSetting.BuiltIn)
        prefs.save(Coin.PEPECOIN, Network.MAINNET, InscriptionSetting.YourOwn("http://10.0.0.2:8085"))
        assertEquals(InscriptionSetting.Public, prefs.setting(Coin.LITECOIN, Network.MAINNET))
        assertEquals(InscriptionSetting.BuiltIn, prefs.setting(Coin.DOGECOIN, Network.MAINNET))
        assertEquals(InscriptionSetting.YourOwn("http://10.0.0.2:8085"), prefs.setting(Coin.PEPECOIN, Network.MAINNET))
    }

    /** The old app's Save wrote "off" whether or not the user chose it, so it counts as nothing saved. */
    @Test
    fun aStoredOffCountsAsNothingSaved() {
        val raw = FakePrefs()
        raw.edit().putString(InscriptionPrefs.key(Coin.LITECOIN, Network.MAINNET), "off").apply()
        assertEquals(InscriptionSetting.Public, InscriptionPrefs(raw).setting(Coin.LITECOIN, Network.MAINNET))
        raw.edit().putString(InscriptionPrefs.DEFAULT_KEY, "builtin").apply()
        assertEquals(InscriptionSetting.BuiltIn, InscriptionPrefs(raw).setting(Coin.LITECOIN, Network.MAINNET))
    }

    /** Saving the Server screen with the inscription choice as shown writes nothing for it. */
    @Test
    fun savingOtherServerFieldsLeavesTheInscriptionChoiceAlone() = runBlocking {
        val raw = FakePrefs()
        val prefs = InscriptionPrefs(raw)
        val shown = prefs.setting(Coin.LITECOIN, Network.MAINNET)
        var opened = 0
        var saved: InscriptionSetting? = InscriptionSetting.BuiltIn
        var saves = 0
        val refused = saveInscriptionChoice(shown, null, shown, null, airGapped = false, open = { opened++; error("not asked") }) {
            saves++; saved = it; it?.let { s -> prefs.save(Coin.LITECOIN, Network.MAINNET, s) }
        }
        assertNull(refused)
        assertEquals(1, saves, "the server fields are still saved")
        assertNull(saved, "no inscription setting to write")
        assertEquals(0, opened)
        assertFalse(raw.contains(InscriptionPrefs.key(Coin.LITECOIN, Network.MAINNET)))
    }

    @Test
    fun serversInUseNamesEachFeaturesServer() {
        assertEquals("ordliteverse.com", publicIndexerHost(Coin.LITECOIN, Network.MAINNET))
        assertNull(publicIndexerHost(Coin.JUNKCOIN, Network.MAINNET))
        val ltc = serversInUse(Coin.LITECOIN, Network.MAINNET, "electrum1.cipig.net", ownServer = false, InscriptionSetting.Public,
            "litecoinspace.org", proxy = false, airGapped = false).toMap()
        assertEquals("electrum1.cipig.net (public server)", ltc["Wallet history and sending"])
        assertEquals("ordliteverse.com (public indexer)", ltc["Inscriptions and runes"])
        assertEquals("Litecoin network peers, read by the app's own MWEB client", ltc["Private (MWEB) coins"])
        assertEquals("api.coingecko.com", ltc["Prices"])
        assertEquals("litecoinspace.org (opens in your browser)", ltc["Block explorer links"])
        assertFalse(ltc.containsKey("Route"))
        assertFalse(ltc.containsKey("LitVM (test mode)"))

        val own = serversInUse(Coin.DOGECOIN, Network.MAINNET, "10.0.0.2", ownServer = true, InscriptionSetting.YourOwn("https://ord.example:8443/"),
            null, proxy = true, airGapped = false).toMap()
        assertEquals("10.0.0.2 (your own server)", own["Wallet history and sending"])
        assertEquals("ord.example (your own indexer)", own["Inscriptions and runes"])
        assertEquals("api.coingecko.com", own["Prices"])
        assertTrue(own.getValue("Route").contains("prices"))
        assertEquals("None", own["Block explorer links"])
        assertTrue(own.containsKey("Route"))
        assertFalse(own.containsKey("Private (MWEB) coins"), "Dogecoin has no MWEB")

        val builtIn = serversInUse(Coin.LITECOIN, Network.TESTNET, null, ownServer = false, InscriptionSetting.BuiltIn, null, proxy = false, airGapped = false).toMap()
        assertEquals("None set", builtIn["Wallet history and sending"])
        assertEquals("No server: checked on-chain through the wallet server", builtIn["Inscriptions and runes"])
        assertEquals("rpc.testnet.liteforge.zeeve.net, explorer.testnet.liteforge.zeeve.net", builtIn["LitVM (test mode)"])

        assertEquals(listOf("Air-gapped" to "No server is contacted"),
            serversInUse(Coin.LITECOIN, Network.MAINNET, "electrum1.cipig.net", false, InscriptionSetting.Public, "litecoinspace.org", false, airGapped = true))
    }
}
