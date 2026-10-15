// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/AudioControllerImplSuspendTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.focus

import android.media.AudioManager
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.route.SCO_COOLDOWN_MS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * AudioControllerImpl's focus-loss path, rewritten without Robolectric: a recording fake stands in for
 * AudioManager and a manual scheduler for the main looper.
 *
 * The regression it pins: the loss path once shared the orderly teardown's deferred restore. When that restore
 * fired in the middle of the phone call that took focus, it forced the mode back to MODE_NORMAL and overwrote the
 * call's voice volume ("the volume buttons regressed"). The loss path restores at once, with nothing left to fire
 * later. It also never waits for AUDIOFOCUS_GAIN, which a request given back never receives.
 */
class AudioControllerImplSuspendTest {
    private val scheduler = ManualScheduler()
    private val audio = FakeAudio()
    private var suspends = 0
    private var losses = 0
    private var givenBack = 0
    private val controller =
        AudioControllerImpl(
            scheduler,
            audio.system,
            useSpeaker = { false },
            onSuspend = { suspends++ },
            onFocusLost = { losses++ },
            onGiveBack = { givenBack++ },
        )

    @Test
    fun `focus loss during RX restores mode and volume at once, with nothing deferred`() {
        assertTrue(controller.enterRx())
        assertEquals(AudioControllerImpl.State.RX, controller.state)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        assertEquals(2, audio.volume, "a voice volume at its minimum is raised to the floor")

        controller.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)

        assertEquals(AudioControllerImpl.State.IDLE, controller.state)
        assertEquals(1, losses, "playback hears of the loss and stops its track")
        assertFalse(audio.holdsFocus)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode, "the restore runs in the loss itself")
        assertEquals(1, audio.volume, "the pre-engage volume comes back in the same step")
        assertEquals(0, scheduler.queued, "no deferred restore can overwrite the phone call later")
        val modeAfter = audio.mode
        scheduler.advance(SCO_COOLDOWN_MS * 2)
        assertEquals(modeAfter, audio.mode)
        assertEquals(1, audio.volume)
    }

    @Test
    fun `returnToIdle from RX restores and gives focus back at once`() {
        assertTrue(controller.enterRx())
        controller.returnToIdle()
        assertEquals(AudioControllerImpl.State.IDLE, controller.state)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode, "a teardown keeps nothing warm")
        assertEquals(1, audio.volume)
        assertFalse(audio.holdsFocus, "paused media resumes now, not after the cool-down")
        assertEquals(0, scheduler.queued)
        assertEquals(0, suspends, "no transmit, no SCO to suspend")
    }

    @Test
    fun `returnToIdle during the cool-down gives focus back at once`() {
        controller.enterRx()
        controller.exitRx()
        assertTrue(audio.holdsFocus, "kept through the cool-down")
        controller.returnToIdle()
        assertFalse(audio.holdsFocus)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertEquals(0, scheduler.queued)
        controller.returnToIdle() // nothing left
        assertEquals(1, audio.abandons)
    }

    @Test
    fun `the restore withdraws this process's mode request, whoever owned the mode before`() {
        audio.otherAppMode = AudioManager.MODE_IN_COMMUNICATION // a VoIP app outside Telecom
        controller.enterRx()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        controller.exitRx()
        scheduler.advance(SCO_COOLDOWN_MS)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode, "never the other app's mode, set back as ours")
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.otherAppMode, "the other app's request stays its own")
    }

    @Test
    fun `a reply within the cool-down cancels the restore and keeps the saved state`() {
        controller.enterRx()
        controller.exitRx()
        scheduler.advance(SCO_COOLDOWN_MS - 1)
        assertTrue(controller.enterTx())
        scheduler.advance(SCO_COOLDOWN_MS)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode, "the old restore never fires")
        controller.exitTx()
        scheduler.advance(SCO_COOLDOWN_MS)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode, "restored to the mode before the first engagement")
        assertEquals(1, audio.volume)
        assertEquals(1, audio.requests, "the reply within the cool-down needed no new request")
    }

    @Test
    fun `after a focus loss in transmit the next press asks for focus again, with no GAIN`() {
        controller.enterTx()
        controller.onFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(1, suspends, "transmit focus lost: SCO suspends too")
        assertEquals(0, losses, "no playback to stop")
        assertEquals(AudioControllerImpl.State.IDLE, controller.state)
        controller.exitTx() // the press ends; nothing is held any more
        assertEquals(1, audio.abandons)
        audio.grant = false // the phone call still holds focus
        assertFalse(controller.enterTx())
        assertFalse(controller.enterRx())
        audio.grant = true // the call ended; the platform sends no GAIN to a request given back
        assertTrue(controller.enterTx())
        assertEquals(AudioControllerImpl.State.TX, controller.state)
        assertTrue(audio.holdsFocus)
    }

    @Test
    fun `focus loss in full duplex drops both directions at once`() {
        controller.enterRx()
        controller.enterTx()
        assertEquals(AudioControllerImpl.State.RX_TX, controller.state)
        controller.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(AudioControllerImpl.State.IDLE, controller.state)
        assertEquals(1, audio.abandons)
        assertEquals(1, suspends)
        assertEquals(1, losses)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        controller.exitTx()
        controller.exitRx()
        assertEquals(1, audio.abandons, "the callers' ends find nothing to give back")
        assertEquals(1, givenBack)
    }

    @Test
    fun `a request to duck changes nothing, and voice plays on in full`() {
        controller.enterRx()
        controller.enterTx()
        controller.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(AudioControllerImpl.State.RX_TX, controller.state)
        assertTrue(audio.holdsFocus)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        assertEquals(0, suspends + losses + audio.abandons)
    }

    @Test
    fun `focus loss during the cool-down restores and gives focus back at once`() {
        controller.enterRx()
        controller.exitRx()
        assertTrue(audio.holdsFocus, "kept through the cool-down")
        controller.onFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertFalse(audio.holdsFocus)
        assertFalse(controller.warm)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertEquals(0, losses, "playback had already ended")
        assertEquals(1, givenBack, "playback's warm track goes at once")
        assertEquals(0, scheduler.queued, "nothing left to fire during the call")
    }

    @Test
    fun `focus loss or gain while idle changes nothing`() {
        controller.onFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        controller.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(AudioControllerImpl.State.IDLE, controller.state)
        assertEquals(0, audio.abandons)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertEquals(0, givenBack, "nothing was held")
    }
}

/**
 * A recording stand-in for the AudioManager calls, shared by the controller tests. Like AudioManager, it keys focus
 * by its owner, the request's listener: asking again from the same owner is still one focus entry, and giving it
 * back drops that entry whichever direction asked. It keys the mode by process, as Android 12 does: [mode] is this
 * process's request and [otherAppMode] another app's.
 */
class FakeAudio {
    var mode = AudioManager.MODE_NORMAL
    var otherAppMode = AudioManager.MODE_NORMAL
    var volume = MIN_VOLUME // AOSP's minimum index for STREAM_VOICE_CALL
    var speaker = false
    var grant = true
    val speakerCalls = mutableListOf<Boolean>()
    var modeAtSpeaker: Int? = null // the mode when the speaker was last selected
    var requests = 0
    var abandons = 0
    private val focus = mutableSetOf<String>()

    val holdsFocus: Boolean
        get() = OWNER in focus

    internal val system =
        SystemAudio(
            requestFocus = {
                requests++
                if (grant) focus += OWNER
                grant
            },
            abandonFocus = {
                abandons++
                focus -= OWNER
            },
            setMode = { mode = it },
            speakerOn = { speaker },
            setSpeaker = {
                speakerCalls += it
                if (it) modeAtSpeaker = mode
                speaker = it
            },
            voiceVolume = { volume },
            minVoiceVolume = { MIN_VOLUME },
            maxVoiceVolume = { 10 },
            setVoiceVolume = { volume = it },
        )

    private companion object {
        const val OWNER = "controller"
        const val MIN_VOLUME = 1
    }
}
