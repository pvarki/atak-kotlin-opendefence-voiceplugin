// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/BtAudioPolicyClassifyTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.route

import android.media.AudioDeviceInfo
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * BtAudioPolicy's classifier, consulted on every playback and transmit start to decide the audio profile. A wrong
 * verdict ("A2DP available" while SCO is live, or the reverse) routes audio to the wrong stream: no audio, or a
 * tone on the wrong path.
 */
class BtAudioPolicyClassifyTest {
    private fun classify(
        hfp: List<String> = emptyList(),
        aclDown: Set<String> = emptySet(),
        sco: Boolean = false,
        a2dp: Boolean = false,
    ) = BtAudioPolicy.classifyFromInputs(hfp, aclDown, sco, a2dp)

    @Test
    fun `the HEADSET profile reports a device - HFP_ONLY`() {
        assertEquals(BtAudioMode.HFP_ONLY, classify(hfp = listOf("headset-1")))
    }

    @Test
    fun `a reported device that is ACL-disconnected falls through`() {
        // The profile lags seconds behind a headset powering off; the ACL broadcast says it is gone.
        assertEquals(BtAudioMode.NONE, classify(hfp = listOf("headset-1"), aclDown = setOf("headset-1")))
    }

    @Test
    fun `an empty profile with an SCO output - HFP_ONLY`() {
        // Some vendor stacks never report the headset in the profile; the audio HAL's SCO endpoint is authoritative.
        assertEquals(BtAudioMode.HFP_ONLY, classify(sco = true))
    }

    @Test
    fun `an empty profile with only an A2DP output - A2DP_AVAILABLE`() {
        assertEquals(BtAudioMode.A2DP_AVAILABLE, classify(a2dp = true))
    }

    @Test
    fun `nothing connected - NONE`() {
        assertEquals(BtAudioMode.NONE, classify())
    }

    @Test
    fun `several live HFP devices - HFP_ONLY`() {
        assertEquals(BtAudioMode.HFP_ONLY, classify(hfp = listOf("headset-1", "headset-2")))
    }

    @Test
    fun `one stale and one live HFP device - HFP_ONLY`() {
        assertEquals(BtAudioMode.HFP_ONLY, classify(hfp = listOf("stale", "live"), aclDown = setOf("stale")))
    }

    @Test
    fun `HFP precedes A2DP when both are present`() {
        assertEquals(BtAudioMode.HFP_ONLY, classify(hfp = listOf("headset-1"), a2dp = true))
    }

    @Test
    fun `an SCO output precedes an A2DP output when the profile is empty`() {
        assertEquals(BtAudioMode.HFP_ONLY, classify(sco = true, a2dp = true))
    }

    @Test
    fun `classify caches for CLASSIFY_CACHE_MS, and an ACL change invalidates it`() {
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
                outputTypes = { listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) },
                watch = {
                    val stop: () -> Unit = {}
                    stop
                },
            )
        assertEquals(BtAudioMode.HFP_ONLY, policy.classify())
        clock += CLASSIFY_CACHE_MS - 1
        headsets = emptyList()
        assertEquals(BtAudioMode.HFP_ONLY, policy.classify(), "cached")
        assertEquals(1, reads)
        clock += 1
        assertEquals(BtAudioMode.NONE, policy.classify())
        headsets = listOf("headset-1")
        policy.onAcl("headset-1", connected = false) // invalidates
        assertEquals(BtAudioMode.NONE, policy.classify(), "the stale profile entry is ignored")
        policy.onAcl("headset-1", connected = true)
        assertEquals(BtAudioMode.HFP_ONLY, policy.classify())
        val before = reads
        policy.onAcl("headset-1", connected = true) // no change: the cache stays
        policy.classify()
        assertEquals(before, reads)
        policy.start()
        policy.stop()
        assertEquals(BtAudioMode.HFP_ONLY, policy.classify())
        assertEquals(before + 1, reads, "stop clears the cache")
    }

    @Test
    fun `a result an ACL change overtook is never cached`() {
        var reads = 0
        lateinit var policy: BtAudioPolicy
        policy =
            BtAudioPolicy(
                now = { 0L },
                headsetAddresses = {
                    reads++
                    emptyList()
                },
                outputTypes = {
                    if (reads == 0) policy.onAcl("headset-2", connected = false) // while this classification runs
                    emptyList()
                },
                watch = {
                    val stop: () -> Unit = {}
                    stop
                },
            )
        policy.classify()
        policy.classify()
        assertEquals(2, reads, "the overtaken result was not cached")
        policy.classify()
        assertEquals(2, reads, "the next one was")
    }
}
