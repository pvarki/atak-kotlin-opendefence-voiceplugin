// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.identity

/**
 * The Mumble username, `<callsign>---<slot>` (plan §5.1), built the way the voice server parses it: PV
 * `mumble/src/mumblermapi/identity.py` (`parse_username`, `normalize_callsign`, `bind`) and `tickets.py`
 * (`is_web_slot`) at 841f2da. The server re-checks the callsign against the certificate CN, so a mismatch here
 * can only cause a refusal, never a bypass.
 */
object Username {
    private const val SEPARATOR = "---"
    private const val WEB_SLOT_PREFIX = "web-"
    private val SLOT = Regex("[A-Za-z0-9_-]{1,64}")

    /**
     * `<callsign>---<slot>`, where the callsign is [cn] trimmed with each space turned into "_" (the server's
     * `normalize_callsign`). Throws [IllegalArgumentException] for:
     * - a blank CN;
     * - a callsign containing "---" or ending in "-": the server splits at the first "---", so it would read
     *   a different callsign;
     * - a slot outside `[A-Za-z0-9_-]{1,64}`;
     * - a slot starting "web-" in any case, which the server keeps for browsers.
     *
     * The messages name the rule, never the CN or the slot.
     */
    fun of(
        cn: String,
        slot: String,
    ): String {
        val callsign = cn.trim().replace(' ', '_')
        require(callsign.isNotEmpty()) { "blank CN" }
        require(SEPARATOR !in callsign) { "CN contains $SEPARATOR" }
        require(!callsign.endsWith('-')) { "CN ends in -" }
        require(SLOT.matches(slot)) { "slot outside [A-Za-z0-9_-]{1,64}" }
        require(!slot.startsWith(WEB_SLOT_PREFIX, ignoreCase = true)) { "web slot" }
        return callsign + SEPARATOR + slot
    }

    /** The callsign in a Murmur [name], for display: what comes before the first "---", or the whole name. */
    fun callsign(name: String): String = name.substringBefore(SEPARATOR).ifEmpty { name }
}
