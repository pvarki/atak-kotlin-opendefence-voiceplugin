// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/transport/mumble/MumbleInstallIdTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.core.identity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The slot is half of the Murmur username, so a drift in it splits an operator's identity on the server. The
 * pinned values are XVoice's, so a device moving from the fork keeps its Murmur user.
 */
class MumbleInstallIdTest {
    private val uid = "ANDROID-cc22d724c0152f37"

    @Test
    fun `the slot is the XVoice primary slot for the same UID`() {
        // SHA-256("ANDROID-cc22d724c0152f37") starts ef7b7e; XVoice's primarySuffix() gave ef7b7eVS1.
        assertEquals("ef7b7eVS1", MumbleInstallId.slot(uid))
        assertEquals("c2efecVS1", MumbleInstallId.slot("ANDROID-aabbccddeeff0011"))
    }

    @Test
    fun `the slot is six lowercase hex characters then VS1`() {
        assertTrue(MumbleInstallId.slot(uid).matches(Regex("^[0-9a-f]{6}VS1$")))
    }

    @Test
    fun `the same UID always gives the same slot`() = assertEquals(MumbleInstallId.slot(uid), MumbleInstallId.slot(uid))

    @Test
    fun `distinct UIDs give distinct slots`() = assertNotEquals(MumbleInstallId.slot(uid), MumbleInstallId.slot("ANDROID-aabbccddeeff0011"))

    @Test
    fun `a non-ASCII UID hashes as UTF-8`() {
        // SHA-256 of the UTF-8 bytes starts c63329, as XVoice's toByteArray() gave; other charsets differ.
        assertEquals("c63329VS1", MumbleInstallId.slot("device-uid-with-emoji-✓-😀"))
    }

    @Test
    fun `a blank UID throws instead of falling back`() {
        assertFailsWith<IllegalArgumentException> { MumbleInstallId.slot("") }
        assertFailsWith<IllegalArgumentException> { MumbleInstallId.slot("  \t") }
    }

    @Test
    fun `the slot passes the server's slot rules`() {
        // The OpenDefence platform's mumble/src/mumblermapi/identity.py _SLOT_RE and tickets.py is_web_slot, on
        // feat/voice-murmur.
        val slot = MumbleInstallId.slot(uid)
        assertTrue(slot.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        assertTrue(!slot.lowercase().startsWith("web-"))
    }
}
