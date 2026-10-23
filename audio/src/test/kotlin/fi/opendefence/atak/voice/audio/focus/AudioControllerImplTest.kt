// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.focus

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.util.Log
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
        Log.lines.clear()
        assertFalse(controller.enterTx())
        assertEquals(emptyList(), Log.lines, "transmit's refusal is its caller's to log, so VOX's stays quiet")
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
    fun `a run that played nothing gives all back at once, unless transmit holds it or its cool-down goes on`() {
        controller.enterRx() // a key-up's run
        assertFalse(controller.dropRx(), "no cool-down: no warm track to open")
        assertFalse(audio.holdsFocus, "nobody spoke: no cool-down")
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertEquals(1, givenBack)
        controller.enterTx()
        controller.enterRx()
        assertFalse(controller.dropRx(), "transmit's end opens the warm track")
        assertTrue(controller.tx && !controller.rx && audio.holdsFocus, "transmit keeps its focus")
        controller.exitTx() // the cool-down begins
        controller.enterRx() // a key-up's run inside it
        assertTrue(controller.dropRx(), "the cool-down goes on, its warm track for the caller to open")
        assertTrue(audio.holdsFocus, "the cool-down goes on")
        scheduler.advance(WARM_WINDOW_MS)
        assertFalse(audio.holdsFocus)
        assertEquals(2, givenBack)
    }

    @Test
    fun `a transmit that ends under a run that played nothing keeps its cool-down, in either order`() {
        controller.enterTx()
        controller.enterRx() // a key-up's run under the press
        controller.exitTx()
        assertTrue(controller.dropRx())
        assertTrue(audio.holdsFocus, "the press's cool-down")
        scheduler.advance(WARM_WINDOW_MS)
        assertFalse(audio.holdsFocus)
        controller.enterRx() // the run first, then a press inside it
        controller.enterTx()
        controller.exitTx()
        assertTrue(controller.dropRx())
        assertTrue(audio.holdsFocus)
        scheduler.advance(WARM_WINDOW_MS)
        assertFalse(audio.holdsFocus)
        assertEquals(2, givenBack)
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
    fun `a mode held for VOX is no focus, and outlasts the cool-down's give-back and a focus loss until returnToIdle`() {
        controller.holdMode(true)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        assertFalse(controller.warm)
        assertEquals(0, audio.requests, "no focus asked for")
        assertTrue(controller.enterTx()) // a press on the armed record
        controller.exitTx()
        scheduler.advance(WARM_WINDOW_MS)
        assertFalse(audio.holdsFocus)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode, "kept for the armed record")
        assertTrue(controller.enterRx())
        controller.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(audio.holdsFocus)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode, "a focus loss leaves it to VOX's own pause")
        controller.returnToIdle()
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
    }

    @Test
    fun `a released hold leaves the mode to a burst under way, and a fast route's engage never takes a held one`() {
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
        c.holdMode(true)
        fastNow = true // the headset went before VOX heard of it: a press on a fast route
        assertTrue(c.enterTx())
        c.holdMode(false) // VOX disarms mid-burst
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode, "transmit runs on")
        c.exitTx()
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(listOf(AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_NORMAL), audio.modes, "withdrawn at the give-back")
        c.holdMode(true)
        c.holdMode(false)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode, "at once while nothing runs")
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
    fun `on the fast track the volume raised and restored is the media stream's, and a stream voice moves to gets its own`() {
        audio.stream = AudioManager.STREAM_MUSIC
        controller.enterRx()
        assertEquals(2, audio.volume)
        audio.stream = AudioManager.STREAM_VOICE_CALL // the route changed meanwhile: the call track now
        controller.exitRx()
        assertEquals(2, audio.volume, "the call stream's floor too")
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(1, audio.volume)
        audio.stream = AudioManager.STREAM_MUSIC
        assertEquals(1, audio.volume)
        val music = AudioManager.STREAM_MUSIC
        val call = AudioManager.STREAM_VOICE_CALL
        assertEquals(listOf(music, call, music, call), audio.setOn, "each raised and restored on its own stream")
    }

    @Test
    fun `each output keeps its own floor, and a raise goes back only while its output is current`() {
        audio.stream = AudioManager.STREAM_MUSIC // the fast track, on the speaker
        assertTrue(controller.enterTx())
        assertEquals(2, audio.volume)
        controller.exitTx()
        audio.output = AudioDeviceInfo.TYPE_WIRED_HEADSET // plugged in during the cool-down, at its own minimum
        controller.onOutput(audio.output)
        assertTrue(controller.enterTx()) // the next press
        assertEquals(2, audio.volume, "the headset's own floor")
        controller.exitTx()
        scheduler.advance(WARM_WINDOW_MS) // given back on the headset
        assertEquals(1, audio.volume, "the headset's put back")
        audio.output = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        assertEquals(2, audio.volume, "the speaker's waits: only the current output's volume can be set")
        controller.onOutput(audio.output)
        assertEquals(1, audio.volume, "put back once current, outside a conversation")
    }

    @Test
    fun `a raise is never written onto another output, nor put back during a conversation`() {
        audio.stream = AudioManager.STREAM_MUSIC
        assertTrue(controller.enterRx()) // raised on the speaker
        audio.output = AudioDeviceInfo.TYPE_WIRED_HEADSET
        audio.volume = 2 // the headset's, set by the user, the floor's value by chance
        controller.onOutput(audio.output)
        controller.exitRx()
        audio.output = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER // back during the cool-down
        controller.onOutput(audio.output)
        assertEquals(2, audio.volume, "a conversation still holds it")
        audio.output = AudioDeviceInfo.TYPE_WIRED_HEADSET
        scheduler.advance(WARM_WINDOW_MS) // given back on the headset
        assertEquals(2, audio.volume, "the speaker's saved volume never lands on the headset")
        audio.output = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        controller.onOutput(audio.output)
        assertEquals(1, audio.volume)
    }

    @Test
    fun `every conversation from the minimum gets the floor, after a give-back or a put-back on a route change`() {
        controller.enterRx()
        controller.exitRx()
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(1, audio.volume)
        controller.enterRx()
        assertEquals(2, audio.volume, "raised again after the give-back")
        controller.exitRx()
        audio.output = AudioDeviceInfo.TYPE_WIRED_HEADSET
        audio.volume = 3
        scheduler.advance(WARM_WINDOW_MS) // given back on the headset: the speaker's waits
        audio.output = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        controller.onOutput(audio.output)
        assertEquals(1, audio.volume)
        controller.enterRx()
        assertEquals(2, audio.volume, "raised again after the put-back")
    }

    @Test
    fun `a raise the user changed is forgotten at the give-back, so a later minimum is raised again`() {
        controller.enterRx()
        audio.volume = 5
        controller.exitRx()
        scheduler.advance(WARM_WINDOW_MS)
        audio.volume = 1 // turned down to the minimum later
        controller.enterRx()
        assertEquals(2, audio.volume)
    }

    @Test
    fun `a route change outside a conversation puts back only the raises on the output it makes current`() {
        audio.stream = AudioManager.STREAM_MUSIC
        controller.enterRx() // raised on the speaker
        controller.exitRx()
        audio.output = AudioDeviceInfo.TYPE_WIRED_HEADSET
        audio.volume = 3 // the headset's own
        scheduler.advance(WARM_WINDOW_MS) // given back on the headset: the speaker's waits
        audio.volume = 2 // set by the user to the floor's value
        controller.onOutput(AudioDeviceInfo.TYPE_WIRED_HEADSET) // another device came or went; the headset stays current
        assertEquals(2, audio.volume, "the speaker's saved volume never lands on the headset")
        audio.output = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        controller.onOutput(audio.output)
        assertEquals(1, audio.volume, "kept, and put back once its output is current")
    }

    @Test
    fun `an output voice moves to in a conversation gets the floor at the next engage, and a raise waits it out`() {
        audio.stream = AudioManager.STREAM_MUSIC
        controller.enterRx() // raised on the speaker
        audio.output = AudioDeviceInfo.TYPE_WIRED_HEADSET // plugged in mid-burst, at its own minimum
        controller.onOutput(audio.output)
        assertEquals(1, audio.volume, "the playing track still holds the volume on the speaker")
        controller.exitRx() // the burst's end engages, the track on the headset now
        assertEquals(2, audio.volume, "the headset's own floor")
        audio.output = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER // unplugged again in the cool-down
        controller.onOutput(audio.output)
        assertEquals(2, audio.volume, "the speaker's raise waits out the conversation")
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(1, audio.volume, "given back on the speaker")
        audio.output = AudioDeviceInfo.TYPE_WIRED_HEADSET
        controller.onOutput(audio.output)
        assertEquals(1, audio.volume, "and the headset's once current")
    }

    @Test
    fun `Bluetooth SCO gets no floor, so nothing lands on a device SCO is not on yet`() {
        audio.output = AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        assertTrue(controller.enterTx())
        controller.exitTx()
        scheduler.advance(WARM_WINDOW_MS)
        assertEquals(emptyList(), audio.setOn, "neither raised nor restored")
    }

    @Test
    fun `a teardown outside a conversation puts back a raise on the current output`() {
        audio.stream = AudioManager.STREAM_MUSIC
        controller.enterRx() // raised on the speaker
        controller.exitRx()
        audio.output = AudioDeviceInfo.TYPE_WIRED_HEADSET
        audio.volume = 3
        scheduler.advance(WARM_WINDOW_MS) // given back on the headset: the speaker's waits
        audio.output = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER // the route change the stopping router held back
        controller.returnToIdle()
        assertEquals(1, audio.volume)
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
