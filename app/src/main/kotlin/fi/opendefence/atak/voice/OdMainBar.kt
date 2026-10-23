// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import java.util.UUID

/**
 * Voice's button on ODMain's thumb bar: Voice as a provider of ODMain's in-ATAK API, version 1, for the bar alone.
 * ODMain's `contract/IN-ATAK.md` is the authority; this is Voice's own copy of the protocol, with two outputs, [send]
 * for a message to ODMain and [open] for Voice's pane, and an adapter in ATAK's process carries it over ATAK's bus.
 *
 * Trust: any app on the device can put a message on ATAK's bus, through `ATAKActivity`, but only code in ATAK's
 * process can read one. So ODMain's [nonce] comes only from the reply to Voice's latest PING, whose id is a fresh
 * token that no app outside the process can read or guess, and that id takes one reply. A DISCOVER is only a cue: it
 * never gives a nonce, and one without the nonce held costs a PING, which replaces any PING in flight, and never
 * touches the nonce held. A tap counts only with Voice's provider and this start's [key]. Each extra read must equal
 * Voice's own value or match an anchored, bounded pattern, which also bounds its length and keeps out control and
 * format characters. A message with one missing or malformed is dropped whole: no state change, and the core logs
 * nothing, since a line per refusal would let any app write to Voice's log; only a read that throws costs the
 * adapter's fixed, type-only line. No other extra is read, so a tap gives Voice nothing of the map.
 *
 * No absence timer: the contract's 500 ms tells a provider when to change its own UI by ODMain's presence, and Voice
 * changes none, so a late reply is still the reply to the latest PING. The labels and [icon] are constants: ODMain
 * refuses a change to them before BAR_WITHDRAW and picks the language itself, and the core needs no resources. No
 * badge, as Voice counts nothing and the contract asks for one only when its count is not 0; no hand-off either. So
 * Voice takes three actions and sends three.
 *
 * Main thread only, not thread-safe. Stopped, it takes nothing: a message posted before the stop that runs after it
 * does nothing.
 */
internal class OdMainBar(
    private val icon: String, // the identifier of Voice's ATAK toolbar item, whose picture ODMain draws
    private val ver: String, // Voice's own version
    private val send: (action: String, extras: Map<String, String>) -> Unit,
    private val open: () -> Unit, // Voice's pane, as its toolbar item opens it
) {
    private var key: String? = null // Voice's token, new at each start; null while stopped
    private var ping: String? = null // the id of the latest PING, until its good reply
    private var nonce: String? = null // ODMain's token, only from the reply to that PING

    /** A new key, and a PING; without ODMain, nothing follows. */
    fun start() {
        key = newToken()
        ask()
    }

    /** Ends this start, then takes the button off the bar when a nonce is held: a send that throws leaves no live key. */
    fun stop() {
        val held = nonce
        key = null
        ping = null
        nonce = null
        if (held != null) send(BAR_WITHDRAW, mapOf("v" to V, "provider" to PROVIDER, "topic" to TOPIC, "nonce" to held))
    }

    /** A message from ATAK's bus: its [action], and [extra], which reads one extra by name. */
    fun received(
        action: String,
        extra: (String) -> String?,
    ) {
        val own = key ?: return
        when (action) {
            PING_RESULT -> if (tookNonce(extra)) offer(own)
            DISCOVER -> discovered(own, extra)
            BAR_TAP -> if (isOwnTap(own, extra)) open()
        }
    }

    // A good reply to the latest PING gives its nonce and closes the PING, so a replay or a second reply moves nothing.
    // A reply from an ODMain that no longer speaks Voice's version gives nothing, and Voice offers nothing.
    private fun tookNonce(extra: (String) -> String?): Boolean {
        val asked = ping ?: return false
        if (extra("id") != asked) return false
        val speaks = versions(extra) ?: return false
        if (VERSION !in speaks || extra("ver")?.let(VER::matches) != true) return false
        val taken = extra("nonce")?.takeIf(TOKEN::matches) ?: return false
        nonce = taken
        ping = null
        return true
    }

    // ODMain's nonce held: offer again. Any other: PING, and offer on the reply. The nonce held stays until then.
    private fun discovered(
        own: String,
        extra: (String) -> String?,
    ) {
        versions(extra) ?: return
        val cue = extra("nonce")?.takeIf(TOKEN::matches) ?: return
        if (cue == nonce) offer(own) else ask()
    }

    // Voice's own button of this start. A tap needs no reply: the DISCOVER that ODMain sends with it gets the offer.
    private fun isOwnTap(
        own: String,
        extra: (String) -> String?,
    ): Boolean =
        extra("v") == V &&
            extra("provider") == PROVIDER &&
            extra("topic") == TOPIC &&
            extra("key") == own &&
            extra("call")?.let(TOKEN::matches) == true

    // ODMain's versions, vmin..v, each 1 to 999 in plain digits; null when one is malformed.
    private fun versions(extra: (String) -> String?): IntRange? {
        val v = extra("v")?.takeIf(API::matches)?.toInt() ?: return null
        val vmin = extra("vmin")?.takeIf(API::matches)?.toInt() ?: return null
        return vmin..v
    }

    // At once and every time, never debounced: ODMain counts a tap with no offer within 3 s as a miss, drops the button
    // after 3 in a row, and takes a repeat of the button it holds for free.
    private fun offer(own: String) {
        val held = nonce ?: return
        send(
            BAR_OFFER,
            mapOf(
                "v" to V,
                "provider" to PROVIDER,
                "topic" to TOPIC,
                "label" to LABEL,
                "label_fi" to LABEL_FI,
                "app" to APP,
                "icon" to icon,
                "ver" to ver,
                "nonce" to held,
                "key" to own,
            ),
        )
    }

    // A new id for every PING, so that only the reply to the latest counts.
    private fun ask() {
        val id = newToken()
        ping = id
        send(PING, mapOf("v" to V, "id" to id))
    }

    companion object {
        private const val PREFIX = "fi.opendefence.atak.main.api."
        const val PING = PREFIX + "PING"
        const val PING_RESULT = "$PING.result"
        const val DISCOVER = PREFIX + "HANDOFF_DISCOVER"
        const val BAR_OFFER = PREFIX + "BAR_OFFER"
        const val BAR_WITHDRAW = PREFIX + "BAR_WITHDRAW"
        const val BAR_TAP = PREFIX + "BAR_TAP"

        /** The APK's package name, as the contract suggests. It sorts after ODMatrix's, so the bar reads Chat, then Voice. */
        const val PROVIDER = "fi.opendefence.atak.voice"
        const val TOPIC = "voice"
        const val LABEL = "Voice"

        /** Voice as in a voice call, or the talk group of a PTT radio net (puheryhmä); "Ääni" also reads as sound. */
        const val LABEL_FI = "Puhe"

        /** The name ODMain shows for Voice, as ODMain's docs call it: at most 16 characters, and never ODMain's own. */
        const val APP = "ODVoice"

        private const val VERSION = 1 // the only API version Voice speaks
        private const val V = "$VERSION"
        private val TOKEN = Regex("[0-9a-f]{32}")
        private val API = Regex("[1-9][0-9]{0,2}")
        private val VER = Regex("[0-9.+]{1,16}")

        // A bus token: 32 lower-case hex characters, the 122 random bits of a UUIDv4, which come from SecureRandom.
        private fun newToken(): String = UUID.randomUUID().toString().replace("-", "")
    }
}
