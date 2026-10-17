// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.focus

import android.media.AudioManager
import fi.opendefence.atak.voice.audio.ManualScheduler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** AudioControllerImpl's orderly paths: one focus for both directions, full duplex, the speaker and the volume. */
class AudioControllerImplTest {
    private val scheduler = ManualScheduler()
    private val audio = FakeAudio()
    private var speakerRoute = false
    private var suspends = 0
    private var givenBack = 0
    private val controller =
        AudioControllerImpl(
            scheduler,
            audio.system,
            useSpeaker = { speakerRoute },
            onSuspend = { suspends++ },
            onFocusLost = {},
            onGiveBack = { givenBack++ },
            coolDownMs = { WARM_WINDOW_MS },
        )

    @Test
    fun `denied focus leaves the controller idle and untouched`() {
        audio.grant = false
        assertFalse(controller.enterRx())
        assertFalse(controller.enterTx())
        assertFalse(controller.rx || controller.tx)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
    }

    @Test
    fun `a press within the cool-down finds focus still held and asks for nothing`() {
        controller.enterRx()
        controller.exitRx()
        audio.grant = false // nothing may be asked for: focus was never given back
        assertTrue(controller.enterTx())
        assertEquals(1, audio.requests)
        assertEquals(0, audio.abandons)
        controller.exitTx()
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertFalse(audio.holdsFocus)
        assertEquals(1, audio.abandons)
    }

    @Test
    fun `RX then TX is full duplex on one focus, and exitTx keeps playback's focus`() {
        assertTrue(controller.enterRx())
        assertTrue(controller.enterRx(), "idempotent")
        assertTrue(controller.enterTx())
        assertTrue(controller.rx && controller.tx)
        assertTrue(controller.enterTx(), "idempotent")
        controller.exitTx()
        assertTrue(controller.rx && !controller.tx)
        assertTrue(audio.holdsFocus, "playback still holds focus")
        assertEquals(0, audio.abandons)
        assertEquals(1, audio.requests, "one focus request for both directions")
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode, "playback still runs")
        controller.exitTx() // nothing to drop in RX
        assertTrue(controller.rx && !controller.tx)
    }

    @Test
    fun `TX then RX is full duplex too, and exitRx keeps transmit's focus, mode and SCO`() {
        controller.enterTx()
        assertTrue(controller.enterRx())
        assertTrue(controller.rx && controller.tx)
        controller.exitRx()
        assertTrue(controller.tx && !controller.rx)
        assertTrue(audio.holdsFocus)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        assertEquals(0, suspends, "SCO is untouched")
        controller.exitRx() // nothing to drop in TX
        controller.exitTx()
        assertFalse(controller.rx || controller.tx)
        assertEquals(0, audio.abandons, "kept through the cool-down")
        scheduler.advance(WARM_WINDOW_MS)
        assertFalse(audio.holdsFocus, "given back once both directions ended and the cool-down passed")
        assertEquals(1, audio.abandons)
    }

    @Test
    fun `exitRx from RX gives focus back with the mode, after the cool-down`() {
        controller.enterRx()
        controller.exitRx()
        assertFalse(controller.rx || controller.tx)
        assertTrue(audio.holdsFocus, "paused media must not resume into the voice-call route")
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        scheduler.advance(WARM_WINDOW_MS - 1)
        assertEquals(0, audio.abandons)
        scheduler.advance(1)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertFalse(audio.holdsFocus)
        controller.exitRx() // already idle
        assertEquals(1, audio.abandons)
    }

    @Test
    fun `warm while either direction holds focus and the mode, through the cool-down, and never after a refusal`() {
        audio.grant = false
        controller.enterTx()
        assertFalse(controller.warm, "refused")
        audio.grant = true
        controller.enterTx()
        assertTrue(controller.warm)
        controller.exitTx()
        assertTrue(controller.warm, "the cool-down keeps them")
        scheduler.advance(WARM_WINDOW_MS)
        assertFalse(controller.warm, "given back")
        controller.enterRx()
        assertTrue(controller.warm, "playback holds them too")
        controller.returnToIdle()
        assertFalse(controller.warm)
    }

    @Test
    fun `each give-back of focus and the mode is told once, after the cool-down or at a teardown, never before`() {
        controller.enterRx()
        controller.exitRx()
        controller.enterTx() // a press in the cool-down keeps everything
        controller.exitTx()
        scheduler.advance(WARM_WINDOW_MS - 1)
        assertEquals(0, givenBack, "the warm track plays through the cool-down")
        scheduler.advance(1)
        assertEquals(1, givenBack)
        controller.enterTx()
        controller.returnToIdle()
        assertEquals(2, givenBack, "a teardown gives back at once")
        controller.returnToIdle() // nothing held
        assertEquals(2, givenBack)
    }

    @Test
    fun `exitTx from TX restores after the cool-down`() {
        controller.enterTx()
        controller.exitTx()
        assertFalse(controller.rx || controller.tx)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertEquals(0, suspends, "an orderly end never suspends SCO")
    }

    @Test
    fun `returnToIdle from transmit suspends SCO and restores at once`() {
        controller.enterRx()
        controller.enterTx()
        controller.returnToIdle()
        assertFalse(controller.rx || controller.tx)
        assertEquals(1, suspends)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertEquals(1, audio.abandons)
        controller.returnToIdle() // already idle
        assertEquals(1, suspends)
    }

    @Test
    fun `the speaker is selected for playback on the speaker route and given back only if still ours`() {
        speakerRoute = true
        controller.enterRx()
        controller.exitRx()
        assertTrue(audio.speaker)
        scheduler.advance(WARM_WINDOW_MS)
        assertFalse(audio.speaker)

        controller.enterRx()
        controller.exitRx()
        audio.speaker = false // SCO took the communication device meanwhile
        controller.returnToIdle()
        assertEquals(listOf(true, false, true), audio.speakerCalls, "SCO's selection is never cleared")
    }

    @Test
    fun `a cold burst on the speaker plays without the mode and engages at its end, speaker first`() {
        speakerRoute = true
        assertTrue(controller.enterRx())
        assertTrue(audio.holdsFocus)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode, "the mode's switch never delays the first words")
        assertEquals(2, audio.volume, "the volume floor holds without the mode too")
        assertFalse(audio.speaker)

        controller.exitRx()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode, "held for a reply press")
        assertEquals(AudioManager.MODE_NORMAL, audio.modeAtSpeaker, "the speaker ahead of the mode")
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertFalse(audio.holdsFocus)
    }

    @Test
    fun `a press during a cold burst engages at once, speaker first`() {
        speakerRoute = true
        controller.enterRx()
        assertTrue(controller.enterTx())
        assertTrue(controller.rx && controller.tx)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        assertEquals(AudioManager.MODE_NORMAL, audio.modeAtSpeaker)
        assertEquals(1, audio.requests, "one focus request for both directions")
    }

    @Test
    fun `a cold burst that played out engages for a reply, speaker first, and only once`() {
        speakerRoute = true
        controller.prepareReply() // idle: nothing to prepare
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        controller.enterRx()
        controller.prepareReply()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        assertEquals(AudioManager.MODE_NORMAL, audio.modeAtSpeaker)
        controller.prepareReply()
        assertEquals(listOf(true), audio.speakerCalls)
        assertTrue(controller.enterTx())
        controller.exitRx()
        controller.exitTx()
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode, "the give-back takes it back with the rest")
    }

    @Test
    fun `off the speaker route a cold burst engages at once`() {
        controller.enterRx()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode, "SCO needs the mode")
    }

    @Test
    fun `no speaker selection off the speaker route or for transmit`() {
        controller.enterTx()
        controller.exitTx()
        speakerRoute = false
        controller.enterRx()
        assertFalse(audio.speaker)
    }

    @Test
    fun `the track a burst's end opens gets the speaker only in transmit's cool-down, and the give-back clears it`() {
        speakerRoute = true
        controller.routeForWarmTrack() // no cool-down
        controller.enterTx()
        controller.routeForWarmTrack() // transmitting
        assertEquals(emptyList(), audio.speakerCalls)
        controller.exitTx()
        controller.routeForWarmTrack()
        controller.routeForWarmTrack() // selected already
        controller.enterRx() // the reply plays on with it
        assertEquals(listOf(true), audio.speakerCalls)
        controller.exitRx()
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(listOf(true, false), audio.speakerCalls)
        controller.enterTx()
        controller.exitTx()
        controller.routeForWarmTrack()
        controller.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) // a call in the cool-down
        assertEquals(listOf(true, false, true, false), audio.speakerCalls)
    }

    @Test
    fun `a voice volume at its minimum is raised to the floor only, and restored`() {
        controller.enterRx()
        assertEquals(2, audio.volume, "20% of the maximum")
        controller.exitRx()
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(1, audio.volume)
    }

    @Test
    fun `on the fast routes nothing sets the call mode or selects the speaker, and focus and the floor still hold`() {
        val fast =
            AudioControllerImpl(
                scheduler,
                audio.system,
                useSpeaker = { true },
                onSuspend = {},
                onFocusLost = {},
                onGiveBack = { givenBack++ },
                coolDownMs = { WARM_WINDOW_MS },
                fastRoute = { true },
            )
        audio.stream = AudioManager.STREAM_MUSIC
        assertTrue(fast.enterRx()) // a cold burst
        fast.prepareReply() // its last audio heard
        fast.exitRx()
        fast.routeForWarmTrack()
        assertTrue(fast.enterTx()) // a reply press in the cool-down
        fast.exitTx()
        scheduler.advance(WARM_WINDOW_MS - 1)
        assertTrue(fast.enterTx()) // another, from the cool-down's end
        assertEquals(AudioManager.MODE_NORMAL, audio.mode, "the call mode never came")
        assertEquals(emptyList(), audio.speakerCalls, "nor the speaker as the communication device")
        assertTrue(audio.holdsFocus)
        assertEquals(1, audio.requests, "one focus throughout")
        assertEquals(2, audio.volume, "the floor, on the media stream")
        fast.exitTx()
        scheduler.advance(WARM_WINDOW_MS)
        assertFalse(audio.holdsFocus)
        assertEquals(1, givenBack)
        assertEquals(1, audio.volume, "restored")
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
    }

    @Test
    fun `a call mode left from a route that was not fast is withdrawn once the route is fast, never entered there`() {
        var fastNow = false
        val c =
            AudioControllerImpl(
                scheduler,
                audio.system,
                useSpeaker = { false },
                onSuspend = {},
                onFocusLost = {},
                onGiveBack = {},
                coolDownMs = { WARM_WINDOW_MS },
                fastRoute = { fastNow },
            )
        assertTrue(c.enterTx()) // on a headset over SCO: the call mode
        c.exitTx()
        fastNow = true // the headset went, in the cool-down: the speaker
        assertTrue(c.enterTx())
        assertEquals(AudioManager.MODE_NORMAL, audio.mode, "withdrawn at the first press there")
        c.exitTx()
        scheduler.advance(WARM_WINDOW_MS - 1)
        assertTrue(c.enterTx())
        c.exitTx()
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(listOf(AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_NORMAL), audio.modes)
    }

    @Test
    fun `a cold press on a fast route transmits without the call mode`() {
        val fast =
            AudioControllerImpl(
                scheduler,
                audio.system,
                useSpeaker = { false },
                onSuspend = {},
                onFocusLost = {},
                onGiveBack = {},
                coolDownMs = { WARM_WINDOW_MS },
                fastRoute = { true },
            )
        assertTrue(fast.enterTx())
        assertTrue(fast.tx)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertTrue(audio.holdsFocus)
    }

    @Test
    fun `on the fast track the volume raised and restored is the media stream's`() {
        audio.stream = AudioManager.STREAM_MUSIC
        controller.enterRx()
        assertEquals(2, audio.volume)
        audio.stream = AudioManager.STREAM_VOICE_CALL // the route changed meanwhile
        controller.exitRx()
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(1, audio.volume)
        assertEquals(listOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_MUSIC), audio.setOn, "raised and restored there")
    }

    @Test
    fun `a volume the user raises after the floor survives the restore`() {
        controller.enterRx()
        assertEquals(2, audio.volume)
        audio.volume = 5 // the user turns the quiet burst up
        controller.exitRx()
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(5, audio.volume)
    }

    @Test
    fun `a volume the user set is left alone, during and after the burst`() {
        audio.volume = 3
        controller.enterRx()
        assertEquals(3, audio.volume, "low, but the user's choice")
        audio.volume = 4 // the user turns it up mid-burst
        controller.enterTx()
        controller.exitTx()
        controller.exitRx()
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(4, audio.volume, "the restore never overwrites it")
    }
}
