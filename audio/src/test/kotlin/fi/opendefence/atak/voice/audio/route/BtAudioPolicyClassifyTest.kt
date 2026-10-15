// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/BtAudioPolicyClassifyTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.route

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * BtAudioPolicy's verdict, consulted on every playback and transmit start to decide whether the route needs SCO. A
 * wrong verdict (no SCO while a headset needs it, or the reverse) routes audio to the wrong stream: no audio, or a
 * tone on the wrong path.
 */
class BtAudioPolicyClassifyTest {
    private fun needsSco(
        hfp: List<String> = emptyList(),
        aclDown: Set<String> = emptySet(),
        sco: Boolean = false,
    ) = BtAudioPolicy.needsScoFrom(hfp, aclDown, sco)

    @Test
    fun `the HEADSET profile reports a device - SCO`() {
        assertTrue(needsSco(hfp = listOf("headset-1")))
    }

    @Test
    fun `a reported device that is ACL-disconnected falls through`() {
        // The profile lags seconds behind a headset powering off; the ACL broadcast says it is gone.
        assertFalse(needsSco(hfp = listOf("headset-1"), aclDown = setOf("headset-1")))
    }

    @Test
    fun `an empty profile with an SCO output - SCO`() {
        // Some vendor stacks never report the headset in the profile; the audio HAL's SCO endpoint is authoritative.
        assertTrue(needsSco(sco = true))
    }

    @Test
    fun `nothing connected - no SCO`() {
        assertFalse(needsSco())
    }

    @Test
    fun `several live HFP devices - SCO`() {
        assertTrue(needsSco(hfp = listOf("headset-1", "headset-2")))
    }

    @Test
    fun `one stale and one live HFP device - SCO`() {
        assertTrue(needsSco(hfp = listOf("stale", "live"), aclDown = setOf("stale")))
    }

    @Test
    fun `needsSco caches for CLASSIFY_CACHE_MS, and an ACL change invalidates it`() {
        var clock = 0L
        var reads = 0
        var headsets = listOf("headset-1")
        val policy =
            BtAudioPolicy(
                now = { clock },
                headsetAddresses = {
                    reads++
                    headsets
                },
                hasScoOutput = { false },
                watch = { {} },
            )
        assertTrue(policy.needsSco())
        clock += CLASSIFY_CACHE_MS - 1
        headsets = emptyList()
        assertTrue(policy.needsSco(), "cached")
        assertEquals(1, reads)
        clock += 1
        assertFalse(policy.needsSco())
        headsets = listOf("headset-1")
        policy.onAcl("headset-1", connected = false) // invalidates
        assertFalse(policy.needsSco(), "the stale profile entry is ignored")
        policy.onAcl("headset-1", connected = true)
        assertTrue(policy.needsSco())
        val before = reads
        policy.onAcl("headset-1", connected = true) // no change: the cache stays
        policy.needsSco()
        assertEquals(before, reads)
        policy.start()
        policy.stop()
        assertTrue(policy.needsSco())
        assertEquals(before + 1, reads, "stop clears the cache")
    }

    @Test
    fun `a verdict an ACL change overtook is never cached`() {
        var reads = 0
        lateinit var policy: BtAudioPolicy
        policy =
            BtAudioPolicy(
                now = { 0L },
                headsetAddresses = {
                    reads++
                    emptyList()
                },
                hasScoOutput = {
                    if (reads == 0) policy.onAcl("headset-2", connected = false) // while this verdict is formed
                    false
                },
                watch = { {} },
            )
        policy.needsSco()
        policy.needsSco()
        assertEquals(2, reads, "the overtaken verdict was not cached")
        policy.needsSco()
        assertEquals(2, reads, "the next one was")
    }
}
