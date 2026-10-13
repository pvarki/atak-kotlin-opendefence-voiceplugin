// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.identity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Plan §7 S4 "Username and slot", against PV identity.py and tickets.py at 841f2da. */
class UsernameTest {
    private val slot = "a3f8b2VS1"

    private fun refused(
        cn: String,
        slot: String = this.slot,
    ) = assertFailsWith<IllegalArgumentException> { Username.of(cn, slot) }.message

    @Test
    fun `callsign and slot are joined by three dashes`() = assertEquals("Whiskey-1---a3f8b2VS1", Username.of("Whiskey-1", slot))

    @Test
    fun `the callsign of a name is what comes before the slot, or the whole name`() {
        assertEquals("Bravo_Six", Username.callsign("Bravo_Six---b1VS1"))
        assertEquals("A-B--C", Username.callsign("A-B--C---x"))
        assertEquals("Plain", Username.callsign("Plain"))
        assertEquals("---x", Username.callsign("---x"))
    }

    @Test
    fun `every space in the CN becomes an underscore`() = assertEquals("Bravo_Six_Niner---$slot", Username.of("Bravo Six Niner", slot))

    @Test
    fun `a padded CN is trimmed first, as normalize_callsign strips`() =
        assertEquals("Alpha_One---$slot", Username.of("  Alpha One \t", slot))

    @Test
    fun `an empty or blank CN is refused`() {
        assertEquals("blank CN", refused(""))
        assertEquals("blank CN", refused("   "))
    }

    @Test
    fun `a CN containing three dashes is refused, since the server splits at the first`() {
        assertEquals("CN contains ---", refused("Alpha---One"))
        assertEquals("CN contains ---", refused("----"))
    }

    @Test
    fun `a CN ending in a dash is refused, since its dashes would join the separator`() {
        assertEquals("CN ends in -", refused("Alpha-"))
        assertEquals("CN ends in -", refused("Alpha--"))
        assertEquals("CN ends in -", refused("Alpha - "))
    }

    @Test
    fun `dashes inside the CN are kept`() = assertEquals("A-B--C---$slot", Username.of("A-B--C", slot))

    @Test
    fun `the slot pattern is enforced`() {
        assertEquals("Alpha---${"a".repeat(64)}", Username.of("Alpha", "a".repeat(64)))
        assertEquals("Alpha---x_-Y9", Username.of("Alpha", "x_-Y9"))
        listOf("", "a".repeat(65), "a3f8b2.VS1", "a b", "slot\n", "ä").forEach {
            assertEquals("slot outside [A-Za-z0-9_-]{1,64}", refused("Alpha", it), it)
        }
    }

    @Test
    fun `a web slot is refused in any case`() {
        listOf("web-1", "WEB-1", "Web-x", "wEb-").forEach { assertEquals("web slot", refused("Alpha", it), it) }
    }

    @Test
    fun `a slot that only looks like a web slot is fine`() {
        assertEquals("Alpha---web1", Username.of("Alpha", "web1"))
        assertEquals("Alpha---xweb-1", Username.of("Alpha", "xweb-1"))
    }

    @Test
    fun `the install id slot is a valid slot`() =
        assertEquals("Alpha---ef7b7eVS1", Username.of("Alpha", MumbleInstallId.slot("ANDROID-cc22d724c0152f37")))
}
