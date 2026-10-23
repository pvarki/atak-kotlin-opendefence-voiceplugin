// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import android.util.Log
import fi.opendefence.atak.voice.OdMainBar.Companion.APP
import fi.opendefence.atak.voice.OdMainBar.Companion.BAR_OFFER
import fi.opendefence.atak.voice.OdMainBar.Companion.BAR_TAP
import fi.opendefence.atak.voice.OdMainBar.Companion.BAR_WITHDRAW
import fi.opendefence.atak.voice.OdMainBar.Companion.DISCOVER
import fi.opendefence.atak.voice.OdMainBar.Companion.LABEL
import fi.opendefence.atak.voice.OdMainBar.Companion.LABEL_FI
import fi.opendefence.atak.voice.OdMainBar.Companion.PING
import fi.opendefence.atak.voice.OdMainBar.Companion.PING_RESULT
import fi.opendefence.atak.voice.OdMainBar.Companion.PROVIDER
import fi.opendefence.atak.voice.OdMainBar.Companion.TOPIC
import java.util.Locale
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private val NONCE = "5a".repeat(16)
private val OTHER = "7c".repeat(16)
private val CALL = "0a".repeat(16)

// The contract's grammars (ODMain's `contract/IN-ATAK.md`, Grammars).
private val TOKEN = Regex("[0-9a-f]{32}")
private val VER = Regex("[0-9.+]{1,16}")

// Text the bus refuses in any extra: control and format characters, the bidi overrides among them.
private fun hidden(c: Char) = c.isISOControl() || Character.getType(c) == Character.FORMAT.toInt()

/**
 * Voice on ODMain's thumb bar, against ODMain's contract (`contract/IN-ATAK.md`). ODMain's messages here take the
 * shapes of its own encoders (`HandoffApi.encodePingResult` and `encodeDiscover`, `BarApi.encode` of a tap), and the
 * offer passes the checks of its decoder (`BarApi.decodeOffer`), copied rather than imported: Voice carries its own
 * copy of the protocol.
 */
class OdMainBarTest {
    private val sent = mutableListOf<Pair<String, Map<String, String>>>()
    private var opened = 0
    private var busDown = false // every send throws, as a send on ATAK's bus may
    private val bar =
        OdMainBar(
            icon = BuildConfig.APPLICATION_ID,
            ver = BuildConfig.VERSION_NAME,
            send = { action, extras ->
                check(!busDown)
                sent += action to extras
            },
            open = { opened++ },
        )

    @BeforeTest
    fun clearLog() = Log.lines.clear()

    private fun reply(
        id: String,
        nonce: String = NONCE,
    ) = mapOf("v" to "1", "vmin" to "1", "id" to id, "ver" to "1.0.0+261018", "nonce" to nonce)

    private fun discover(nonce: String = NONCE) = mapOf("v" to "1", "vmin" to "1", "nonce" to nonce)

    private fun tap(key: String) = mapOf("v" to "1", "provider" to PROVIDER, "topic" to TOPIC, "key" to key, "call" to CALL)

    // As the link reads an Intent: one extra at a time, by name.
    private fun deliver(
        action: String,
        extras: Map<String, String>,
    ) = bar.received(action, extras::get)

    // Delivers [extras] as [action]: the names of the extras the bar read.
    private fun asked(
        action: String,
        extras: Map<String, String>,
    ): Set<String> {
        val names = mutableSetOf<String>()
        bar.received(action) {
            names += it
            extras[it]
        }
        return names
    }

    private fun takeSent(): List<Pair<String, Map<String, String>>> = sent.toList().also { sent.clear() }

    // A start: the id of its PING.
    private fun start(): String {
        bar.start()
        val (action, ping) = takeSent().single()
        assertEquals(PING, action)
        return ping.getValue("id")
    }

    // A start that ODMain answers: the offer that follows.
    private fun offered(): Map<String, String> {
        deliver(PING_RESULT, reply(start()))
        val (action, offer) = takeSent().single()
        assertEquals(BAR_OFFER, action)
        return offer
    }

    // ODMain's reserved-name fold (`NetText.reserved`) for ASCII text: lower case, letters and digits only, an l and a
    // 1 read as i, a 0 as o.
    private fun folded(name: String): String =
        name
            .lowercase(Locale.ROOT)
            .mapNotNull {
                when (it) {
                    'l', '1' -> 'i'
                    '0' -> 'o'
                    in 'a'..'z', in '0'..'9' -> it
                    else -> null
                }
            }.joinToString("")

    @Test
    fun `the actions and the button are ODMain's, and Voice comes after Chat`() {
        assertEquals("fi.opendefence.atak.main.api.PING", PING)
        assertEquals("fi.opendefence.atak.main.api.PING.result", PING_RESULT)
        assertEquals("fi.opendefence.atak.main.api.HANDOFF_DISCOVER", DISCOVER)
        assertEquals("fi.opendefence.atak.main.api.BAR_OFFER", BAR_OFFER)
        assertEquals("fi.opendefence.atak.main.api.BAR_WITHDRAW", BAR_WITHDRAW)
        assertEquals("fi.opendefence.atak.main.api.BAR_TAP", BAR_TAP)
        assertEquals(BuildConfig.APPLICATION_ID, PROVIDER, "the toolbar item's identifier, so the icon offered is Voice's own")
        assertTrue(PROVIDER > "fi.opendefence.atak.matrix", "ODMain orders the bar by provider id: Chat, then Voice")
        assertTrue(VER.matches(BuildConfig.VERSION_NAME), BuildConfig.VERSION_NAME)
    }

    @Test
    fun `a start pings with a fresh token, and without ODMain that is all`() {
        bar.start()
        val (action, ping) = takeSent().single()
        assertEquals(PING, action)
        assertEquals(setOf("v", "id"), ping.keys)
        assertEquals("1", ping["v"])
        assertTrue(TOKEN.matches(ping.getValue("id")))
        bar.stop()
        assertEquals(emptyList(), takeSent(), "no nonce held, so nothing to withdraw")
        assertNotEquals(ping.getValue("id"), start())
        assertEquals(0, opened)
    }

    @Test
    fun `takes the nonce only from the reply to its own latest PING, once`() {
        val first = start()
        deliver(DISCOVER, discover(OTHER)) // no nonce held: a cue to PING again
        val latest = takeSent().single().second.getValue("id")
        listOf(reply("ping"), reply(first), reply(latest) - "id").forEach {
            deliver(PING_RESULT, it)
            assertEquals(emptyList(), takeSent(), "$it")
        }
        deliver(PING_RESULT, reply(latest))
        val (action, offer) = takeSent().single()
        assertEquals(BAR_OFFER, action)
        assertEquals(NONCE, offer["nonce"])
        deliver(PING_RESULT, reply(latest))
        deliver(PING_RESULT, reply(latest, OTHER))
        assertEquals(emptyList(), takeSent(), "the PING took its one reply")
        deliver(DISCOVER, discover())
        assertEquals(listOf(BAR_OFFER to offer), takeSent(), "the nonce held is still the first reply's")
    }

    @Test
    fun `drops a malformed reply whole`() {
        val good = reply(start())
        val malformed =
            listOf(
                good + ("nonce" to NONCE.uppercase()),
                good + ("nonce" to NONCE + "\u200E"), // a left-to-right mark
                good + ("nonce" to NONCE.drop(1)),
                good - "nonce",
                good + ("v" to "0"),
                good + ("v" to "01"),
                good + ("v" to "1000"),
                good - "v",
                good - "vmin",
                good + ("vmin" to "01"),
                good - "ver",
                good + ("ver" to "1.0-beta"),
                good + ("ver" to "1".repeat(17)),
            )
        malformed.forEach {
            deliver(PING_RESULT, it)
            assertEquals(emptyList(), takeSent(), "$it")
        }
        deliver(PING_RESULT, good)
        assertEquals(BAR_OFFER, takeSent().single().first, "a dropped reply left the PING open")
    }

    @Test
    fun `takes only an ODMain that speaks version 1`() {
        val id = start()
        listOf("2" to "2", "1" to "2").forEach { (v, vmin) ->
            deliver(PING_RESULT, reply(id) + mapOf("v" to v, "vmin" to vmin))
            assertEquals(emptyList(), takeSent(), "v=$v vmin=$vmin")
        }
        deliver(PING_RESULT, reply(id) + mapOf("v" to "3", "vmin" to "1"))
        assertEquals(BAR_OFFER, takeSent().single().first, "a newer ODMain that still speaks 1")
    }

    @Test
    fun `the offer passes every check ODMain makes`() {
        val offer = offered()
        assertEquals(setOf("v", "provider", "topic", "label", "label_fi", "app", "icon", "ver", "nonce", "key"), offer.keys)
        assertEquals("1", offer["v"])
        val provider = offer.getValue("provider")
        assertTrue(provider.length <= 48 && Regex("[a-z][a-z0-9_]*(\\.[a-z0-9_]+){2,}").matches(provider), provider)
        assertTrue(Regex("[a-z][a-z0-9-]{0,15}").matches(offer.getValue("topic")))
        listOf("label", "label_fi").forEach { assertTrue(Regex("[A-Za-z]{1,12}").matches(offer.getValue(it)), it) }
        val app = offer.getValue("app")
        assertTrue(app.length in 1..16 && app.none { it == '|' || hidden(it) }, app)
        val icon = offer.getValue("icon")
        val under = icon.startsWith("$provider.") && Regex("[a-z0-9_]+(\\.[a-z0-9_]+)*").matches(icon.removePrefix("$provider."))
        assertTrue(icon.length <= 64 && (icon == provider || under), icon)
        assertTrue(VER.matches(offer.getValue("ver")))
        assertEquals(NONCE, offer["nonce"])
        assertTrue(TOKEN.matches(offer.getValue("key")))
    }

    @Test
    fun `its labels and name read as none of ODMain's`() {
        val reserved =
            listOf(
                "Friendly",
                "Omat",
                "Observations",
                "Havainnot",
                "Inbox",
                "Saapuneet",
                "Markers",
                "Merkit",
                "Enemy",
                "Vihollinen",
                "ODMain",
                "OpenDefence Main",
            ).map(::folded)
        assertEquals(folded("Inbox"), folded("In b0x."), "the fold reads a lookalike as ODMain does")
        assertEquals(listOf("voice", "puhe", "odvoice"), listOf(LABEL, LABEL_FI, APP).map(::folded))
        val offer = offered()
        listOf("label", "label_fi", "app").forEach { assertTrue(folded(offer.getValue(it)) !in reserved, it) }
    }

    @Test
    fun `answers every DISCOVER with its nonce at once, never debounced`() {
        val offer = offered()
        repeat(3) {
            deliver(DISCOVER, discover())
            assertEquals(listOf(BAR_OFFER to offer), takeSent(), "within the DISCOVER's own call, and no PING")
        }
    }

    @Test
    fun `a DISCOVER is only a cue`() {
        val offer = offered()
        deliver(DISCOVER, discover(OTHER))
        assertEquals(listOf(PING), takeSent().map { it.first }, "another nonce: a PING, and nothing taken")
        deliver(DISCOVER, discover())
        assertEquals(listOf(BAR_OFFER to offer), takeSent(), "the nonce held")
        listOf(
            discover(NONCE.uppercase()),
            discover() + ("v" to "01"),
            discover(OTHER) - "vmin",
            discover() - "nonce",
        ).forEach {
            deliver(DISCOVER, it)
            assertEquals(emptyList(), takeSent(), "$it")
        }
    }

    @Test
    fun `follows an ODMain restart to its new nonce, and withdraws with it`() {
        val offer = offered()
        deliver(DISCOVER, discover(OTHER)) // the restarted ODMain's first DISCOVER
        val id = takeSent().single().second.getValue("id")
        deliver(PING_RESULT, reply(id, OTHER))
        assertEquals(listOf(BAR_OFFER to offer + ("nonce" to OTHER)), takeSent(), "the same button and key, the new nonce")
        bar.stop()
        assertEquals(listOf(BAR_WITHDRAW to mapOf("v" to "1", "provider" to PROVIDER, "topic" to TOPIC, "nonce" to OTHER)), takeSent())
    }

    @Test
    fun `opens the pane only for its own tap, and sends nothing for it`() {
        val own = tap(offered().getValue("key"))
        deliver(BAR_TAP, own)
        assertEquals(1, opened)
        assertEquals(emptyList(), takeSent(), "a tap needs no reply")
        val forged =
            listOf(
                own + ("key" to OTHER),
                own + ("provider" to "fi.opendefence.atak.matrix"),
                own + ("topic" to "chat"),
                own + ("v" to "2"),
                own + ("v" to "01"),
                own + ("call" to "c"),
                own + ("call" to CALL.uppercase()),
            ) + own.keys.map { own - it }
        forged.forEach {
            deliver(BAR_TAP, it)
            assertEquals(1, opened, "$it")
        }
        assertEquals(emptyList(), takeSent())
    }

    @Test
    fun `a new start makes a new key, and the old key opens nothing`() {
        val first = offered()
        bar.stop()
        assertEquals(listOf(BAR_WITHDRAW), takeSent().map { it.first })
        val second = offered()
        assertNotEquals(first.getValue("key"), second.getValue("key"))
        assertEquals(first - "key", second - "key", "the labels and icon hold across starts")
        deliver(BAR_TAP, tap(first.getValue("key")))
        assertEquals(0, opened)
        deliver(BAR_TAP, tap(second.getValue("key")))
        assertEquals(1, opened)
    }

    @Test
    fun `reads only the extras each message lists`() {
        val unlisted = mapOf("uid" to "ANDROID-1", "lat" to "60.170000", "image" to "x".repeat(64), "name" to "\u202Eevil")
        val id = start()
        assertEquals(setOf("v", "vmin", "id", "ver", "nonce"), asked(PING_RESULT, reply(id) + unlisted))
        val key = takeSent().single().second.getValue("key")
        assertEquals(setOf("v", "vmin", "nonce"), asked(DISCOVER, discover() + unlisted))
        assertEquals(setOf("v", "provider", "topic", "key", "call"), asked(BAR_TAP, tap(key) + unlisted))
        assertEquals(1, opened, "a tap with map extras opens once, and takes nothing of them")
    }

    @Test
    fun `stopped, it takes nothing`() {
        deliver(DISCOVER, discover())
        assertEquals(emptyList(), takeSent(), "before its first start, too")
        val key = offered().getValue("key")
        val handoff = tap(key) + mapOf("uid" to "ANDROID-1", "type" to "a-h-G", "lat" to "60.170000", "lon" to "24.940000")
        deliver("fi.opendefence.atak.main.api.HANDOFF", handoff)
        assertEquals(emptyList(), takeSent(), "Voice offers no hand-off and takes none")
        deliver(DISCOVER, discover(OTHER))
        val id = takeSent().single().second.getValue("id")
        bar.stop()
        assertEquals(listOf(BAR_WITHDRAW), takeSent().map { it.first })
        deliver(PING_RESULT, reply(id, OTHER))
        deliver(DISCOVER, discover())
        deliver(DISCOVER, discover(OTHER))
        deliver(BAR_TAP, tap(key))
        assertEquals(emptyList(), takeSent())
        assertEquals(0, opened)
    }

    @Test
    fun `a withdrawal that throws still ends the start`() {
        val key = offered().getValue("key")
        busDown = true
        assertFails { bar.stop() }
        busDown = false
        deliver(DISCOVER, discover())
        deliver(BAR_TAP, tap(key))
        assertEquals(emptyList(), takeSent(), "no live key: no offer")
        assertEquals(0, opened)
    }

    @Test
    fun `every message fits the bus, and nothing is logged`() {
        bar.start()
        val id = sent.single().second.getValue("id") // every message stays in sent
        deliver(PING_RESULT, reply("ping"))
        deliver(PING_RESULT, reply(id) + ("nonce" to NONCE + "\u202E"))
        deliver(PING_RESULT, reply(id))
        deliver(DISCOVER, discover(OTHER))
        deliver(DISCOVER, discover() + ("v" to "01"))
        deliver(DISCOVER, discover())
        deliver(BAR_TAP, tap(OTHER))
        deliver(BAR_TAP, tap(sent.last().second.getValue("key")))
        bar.stop()
        assertEquals(listOf(PING, BAR_OFFER, PING, BAR_OFFER, BAR_WITHDRAW), sent.map { it.first })
        sent.forEach { (action, extras) ->
            assertTrue(extras.size <= 16, action)
            assertEquals("1", extras["v"], action)
            assertTrue(extras.values.all { value -> value.length <= 64 && value.none(::hidden) }, action)
        }
        assertEquals(1, opened)
        assertEquals(emptyList(), Log.lines)
    }
}
