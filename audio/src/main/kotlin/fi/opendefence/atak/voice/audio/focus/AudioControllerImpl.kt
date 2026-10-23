// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/audio/AudioControllerImpl.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.focus

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.after
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture

/** A volume voice plays at, at its minimum, is raised to this share of its maximum, and no further. */
private const val VOICE_VOLUME_FLOOR_SHARE = 0.2

/**
 * How long focus, the mode and the warm track stay after the last burst, sent or received, on a route without SCO.
 * It restarts with every burst, so it need only cover one reply gap: nearly every one on busy professional channels
 * (fire and ambulance radio: median 0.7 s, p90 2.1 s) and an estimated 95% on slow ones (en-route ATC: p95 9-11 s).
 * 10 s is also the top of OMA PoC's conversation timer and Zebra PTT Express's default reply window
 * (VOICE-LATENCY-PLAN). The warm track's silence keeps Android, which drops an idle communication mode 6 s after the
 * app's last audio, from taking the mode back meanwhile.
 */
internal const val WARM_WINDOW_MS = 10_000L

/**
 * The platform audio calls the controller makes, as functions: production binds them to AudioManager in
 * [AudioControllerImpl.create], and the JVM tests record them. Focus is one request, asked for and given back as a
 * whole.
 */
internal class SystemAudio(
    val requestFocus: () -> Boolean,
    val abandonFocus: () -> Unit,
    val setMode: (Int) -> Unit,
    val speakerOn: () -> Boolean,
    val setSpeaker: (Boolean) -> Unit,
    val voiceStream: () -> Int,
    /** The type of the output voice plays on now, null for none; a volume is the current output's. */
    val output: () -> Int?,
    val voiceVolume: (stream: Int) -> Int,
    val minVoiceVolume: (stream: Int) -> Int,
    val maxVoiceVolume: (stream: Int) -> Int,
    val setVoiceVolume: (stream: Int, volume: Int) -> Unit,
)

/**
 * Audio focus, the audio mode and the voice-call volume, with no Telecom, for two directions that may run at once
 * (full duplex). The one audio-focus path: transmit (enterTx, exitTx) and playback (enterRx, exitRx) start and stop
 * audio only through it, never through AudioManager's focus or mode directly; SCO is ScoLink's. Runs on the audio
 * thread, which [scheduler] is.
 *
 * One focus request is held while either direction runs: the first to start asks for it, and it is given back only
 * when both directions have ended, so ending one never takes focus from the other. Either direction raises the volume
 * voice plays at, the voice-call stream's or on the fast track the media stream's (PcmTrack), from its minimum to
 * [VOICE_VOLUME_FLOOR_SHARE] of its maximum, leaving any other volume alone. Engaging sets
 * MODE_IN_COMMUNICATION; around playback it first selects the speaker when [useSpeaker] says the route is the speaker
 * (otherwise a voice-communication stream plays on the earpiece). Selected ahead of the mode, the speaker comes with
 * it; selected after, the call path starts on the earpiece and moves, which on an SM-A356B cost a cold burst about
 * 220 ms and sometimes opened its track on the earpiece.
 *
 * A cold burst on the speaker route (playback from idle, outside the cool-down) asks for focus only and plays at once
 * on its track's own route, so the mode's switch (about 200 ms on an SM-A356B) never delays its first words. It
 * engages once its last audio has been heard ([prepareReply]), or at its end (exitRx) when no terminator said so, so
 * a reply press finds the mode held, and at once when a press comes during it: transmit runs in the mode there.
 * Every other route engages on entering: SCO needs the mode, and only the speaker was measured without it.
 *
 * On the fast routes ([fastRoute]: the speaker, wired and USB without SCO, where playback is the fast track) the
 * controller never sets the call mode, for playback or for transmit, and selects no speaker (D51, VOICE-250MS-PLAN):
 * each entry into the mode mutes the media strategy, the fast track's, for 2 s (AudioPolicyManager::setPhoneState),
 * and the fast track needs nothing of the call path. Focus, the cool-down and the volume floor apply there as
 * everywhere.
 *
 * After an orderly end focus, the mode and the volume are kept for [coolDownMs] and then given back together,
 * so a quick reply finds everything warm and paused media never resumes into the voice-call route in between; after a
 * key-up's run that played nothing ([dropRx]) they go back at once, as nobody spoke. The
 * restore puts the volume back only while it is still the raised one: a volume the user changed is left alone.
 * Android keeps a volume per output and sets only the current one's, so the floor is raised per stream and output,
 * and each raise is put back while its output is current: at the give-back, or later, once its output is current again
 * outside a conversation ([onOutput]); never onto another output (D53, VOICE-250MS-PLAN). An output voice moves to in a
 * conversation gets its floor at the next engage, once the track plays there: until then the playing track holds the
 * stream's volume on the output it was on. A raise still waiting when this service ends stays: no app can reach an output that
 * is not current. Bluetooth SCO gets no floor: the call stream's volume is the headset's only once SCO audio runs,
 * after the raise would come, and the call stream never mutes. The
 * mode is restored with MODE_NORMAL, never a saved value: from Android 12 the mode is a request per process, and
 * getMode() returns the mode owner's, which may be another app's, so setting a saved value back could leave this
 * process in communication mode.
 *
 * A focus loss (a phone call, an alarm) restores at once, gives the request back and returns to idle: a restore that
 * fired later would overwrite the call's own mode and volume. During transmit it also suspends SCO through
 * [onSuspend]; during playback it stops the track through [onFocusLost]. The next enterRx or enterTx asks for focus
 * again, which the platform refuses while the call lasts; no AUDIOFOCUS_GAIN is awaited, since a request given back
 * never receives one. A loss that only asks to duck is ignored: the platform never ducks speech itself, and voice
 * stays at full level to stay intelligible.
 *
 * [onGiveBack] runs each time focus and the mode are given back, after the cool-down or at once: playback's warm
 * track, which plays silence through the cool-down, goes with them. [coolDownMs] is [WARM_WINDOW_MS], or SCO's
 * shorter hold where the route needs SCO, as no track plays during that one to keep the mode.
 *
 * VOX's armed record on SCO keeps the mode between bursts ([holdMode]; never on the fast routes, D51): apart from focus
 * and not [warm], so no give-back withdraws it, nor does a fast route's engage. Only its release, once no direction
 * runs or cools down, and [returnToIdle] do.
 */
internal class AudioControllerImpl(
    private val scheduler: ScheduledExecutorService,
    private val system: SystemAudio,
    private val useSpeaker: () -> Boolean,
    private val onSuspend: () -> Unit,
    private val onFocusLost: () -> Unit,
    private val onGiveBack: () -> Unit,
    private val coolDownMs: () -> Long,
    private val fastRoute: () -> Boolean = { false },
) : AudioController {
    /** Playback runs: from a granted enterRx until its exitRx, a focus loss or returnToIdle. */
    internal var rx = false
        private set

    /** Transmit runs: from a granted enterTx until its exitTx, a focus loss or returnToIdle. */
    internal var tx = false
        private set

    private var modeSet = false
    private var modeHeld = false // VOX's armed record on SCO keeps the mode (holdMode)
    private val raises = ArrayList<Raise>(2) // floors raised and not yet put back, at most one per stream and output
    private var ownsSpeaker = false
    private var restore: ScheduledFuture<*>? = null
    private var cooling = false // both directions ended in order; focus is held until the restore
    private var coolDownOwed = false // playback's end owes a cool-down: it began in one, or transmit ended under it

    override val warm: Boolean
        get() = rx || tx || cooling

    /** Incoming voice is about to play. True when focus is held afterwards; never engages SCO. */
    fun enterRx(): Boolean {
        if (rx) return true
        coolDownOwed = cooling
        if (!tx) {
            if (!cooling && !system.requestFocus()) {
                Log.w(TAG, "audio focus denied for playback")
                return false
            }
            // A cold burst on the speaker plays without the mode: see the class comment.
            if (cooling || !useSpeaker()) engageForPlayback() else raiseVolume()
        }
        rx = true
        return true
    }

    override fun enterTx(): Boolean {
        if (tx) return true
        // Not logged here: a refused press logs its own denial, and a refused VOX open stays quiet (VOICE-ROADMAP M6c).
        if (!rx && !cooling && !system.requestFocus()) return false
        // Playback holds focus already, but a cold burst may be playing without the mode.
        if (rx) engageForPlayback() else engage()
        tx = true
        return true
    }

    override fun exitTx() {
        if (!tx) return
        tx = false
        if (!rx) release() else coolDownOwed = true
    }

    /** Playback ended. Transmit, if it runs, keeps focus, the mode and SCO. */
    fun exitRx() {
        if (!rx) return
        rx = false
        if (tx) return
        engageForPlayback() // in the burst's silence, for a reply press
        release()
    }

    /**
     * Playback that played nothing ended: a key-up's run that no audio reached (D41). Nobody spoke, so nothing waits
     * for a reply: focus, the mode and the volume go back at once, unless transmit runs, or a cool-down is owed (the run
     * began in one, or a transmit ended under it), which then comes as after exitRx. True when that cool-down came with
     * no transmit running: its warm track is the caller's to open, as a transmit's end opens one.
     */
    fun dropRx(): Boolean {
        if (!rx) return false
        val owed = tx || coolDownOwed
        if (owed) exitRx() else giveBack()
        return owed && !tx
    }

    /** Drops everything at once, the cool-down and a held mode included: unbind, death, teardown. Safe in any state. */
    fun returnToIdle() {
        modeHeld = false
        if (warm) giveBack() else restoreNow() // a held mode, and a raise a route change the stopped router held back
    }

    /** VOX's armed record on SCO takes ([on]) or leaves the call mode: see the class comment. */
    fun holdMode(on: Boolean) {
        modeHeld = on
        if (on && !modeSet) {
            modeSet = true
            system.setMode(AudioManager.MODE_IN_COMMUNICATION)
        } else if (!on && modeSet && !warm) {
            modeSet = false
            system.setMode(AudioManager.MODE_NORMAL)
        }
    }

    /**
     * Ahead of the track a transmit burst's end opens, and only while the cool-down holds focus: selects the speaker on
     * the speaker route, as engaging for playback does, so a reply on it starts on the speaker. The give-back takes it
     * back with the rest.
     */
    fun routeForWarmTrack() {
        if (cooling && !fastRoute()) selectSpeaker()
    }

    /** A cold burst played out: the mode comes now, in silence, for a reply press (see the class comment). */
    fun prepareReply() {
        if (rx && !modeSet) engageForPlayback()
    }

    /** Focus changes, delivered on the audio thread. A duck request (CAN_DUCK) is no loss: voice plays on in full. */
    internal fun onFocusChange(change: Int) {
        val lost = change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        if (!lost || !warm) return
        Log.i(TAG, "audio focus lost ($change): back to idle")
        if (rx) onFocusLost()
        giveBack()
    }

    /** An orderly end of the last direction: focus, the mode and the volume go together after the cool-down. */
    private fun release() {
        cooling = true
        cancelRestore()
        restore = scheduler.after(coolDownMs()) { giveBack() }
    }

    /** The cool-down's end, a focus loss or a teardown: SCO suspends if transmit ran, and all is given back at once. */
    private fun giveBack() {
        if (tx) onSuspend()
        restoreNow()
        system.abandonFocus()
        cooling = false
        rx = false
        tx = false
        onGiveBack()
    }

    /**
     * Selects the speaker when [useSpeaker] says the route is the speaker and it is not selected yet; the restore
     * clears only a selection made here.
     */
    private fun selectSpeaker() {
        if (!useSpeaker() || system.speakerOn()) return
        system.setSpeaker(true)
        ownsSpeaker = true
    }

    /** Engages with the speaker selected first on the speaker route: see the class comment. */
    private fun engageForPlayback() {
        if (!fastRoute()) selectSpeaker()
        engage()
    }

    /** Focus is held from here on, so a pending give-back is cancelled; the call mode comes off the fast routes only. */
    private fun engage() {
        cancelRestore()
        cooling = false
        if (!fastRoute()) {
            modeSet = true
            system.setMode(AudioManager.MODE_IN_COMMUNICATION)
        } else if (modeSet && !modeHeld) {
            modeSet = false // a route that was not fast set it: leaving the mode mutes nothing
            system.setMode(AudioManager.MODE_NORMAL)
        }
        raiseVolume()
    }

    /** Raises the current stream and output's volume only from its minimum (a muted stream reads below it), once. */
    private fun raiseVolume() {
        val stream = system.voiceStream()
        val output = system.output()
        if (output == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return // see the class comment
        if (raises.any { it.stream == stream && it.output == output }) return
        val current = system.voiceVolume(stream)
        val min = system.minVoiceVolume(stream)
        val max = system.maxVoiceVolume(stream)
        val floor = maxOf(min + 1, (max * VOICE_VOLUME_FLOOR_SHARE).toInt()).coerceAtMost(max)
        if (current <= min && floor > current) {
            raises += Raise(stream, output, current, floor)
            system.setVoiceVolume(stream, floor)
        }
    }

    /** Puts back each raise on [output], the current output, that still reads its floor; one the user changed stays. */
    private fun restoreVolumes(output: Int?) {
        val due = raises.filter { it.output == output }
        raises -= due
        due.forEach { if (system.voiceVolume(it.stream) == it.floor) system.setVoiceVolume(it.stream, it.saved) }
    }

    private fun cancelRestore() {
        restore?.cancel(false)
        restore = null
    }

    private fun restoreNow() {
        cancelRestore()
        // Withdraws this process's request only: another app's communication mode stays its own. A held mode stays.
        if (modeSet && !modeHeld) {
            modeSet = false
            system.setMode(AudioManager.MODE_NORMAL)
        }
        // Only our own speaker selection: SCO may have taken the communication device since.
        if (ownsSpeaker && system.speakerOn()) system.setSpeaker(false)
        ownsSpeaker = false
        restoreVolumes(system.output()) // a raise on another output waits for it: see onOutput
    }

    /** The output voice plays on is now of [type]: outside a conversation, a raise left there goes back. */
    fun onOutput(type: Int?) {
        if (!warm) restoreVolumes(type)
    }

    private class Raise(
        val stream: Int,
        val output: Int?,
        val saved: Int,
        val floor: Int,
    )

    companion object {
        /**
         * The controller on the platform's AudioManager. Focus changes reach it on [scheduler]. The one request is
         * GAIN_TRANSIENT_EXCLUSIVE for voice communication: media apps pause rather than duck, so no music leaks
         * into a Bluetooth headset's SCO link during a burst. AudioManager keys focus by the request's listener, so
         * one request is also what the platform sees.
         */
        fun create(
            context: Context,
            scheduler: ScheduledExecutorService,
            useSpeaker: () -> Boolean,
            onSuspend: () -> Unit,
            onFocusLost: () -> Unit,
            onGiveBack: () -> Unit,
            coolDownMs: () -> Long,
            voiceStream: () -> Int,
            output: () -> Int?,
            fastRoute: () -> Boolean,
        ): AudioControllerImpl {
            val am = checkNotNull(context.getSystemService(AudioManager::class.java))
            lateinit var controller: AudioControllerImpl
            val listener =
                object : AudioManager.OnAudioFocusChangeListener {
                    override fun onAudioFocusChange(focusChange: Int) {
                        scheduler.execute { controller.onFocusChange(focusChange) }
                    }
                }

            val request =
                AudioFocusRequest
                    .Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(
                        AudioAttributes
                            .Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    ).setOnAudioFocusChangeListener(listener)
                    .build()
            controller =
                AudioControllerImpl(
                    scheduler = scheduler,
                    system =
                        SystemAudio(
                            requestFocus = { am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED },
                            abandonFocus = { am.abandonAudioFocusRequest(request) },
                            setMode = { am.mode = it },
                            speakerOn = { am.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER },
                            setSpeaker = { on ->
                                if (on) {
                                    am.availableCommunicationDevices
                                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                                        ?.let { am.setCommunicationDevice(it) }
                                } else {
                                    am.clearCommunicationDevice()
                                }
                            },
                            voiceStream = voiceStream,
                            output = output,
                            voiceVolume = { am.getStreamVolume(it) },
                            minVoiceVolume = { am.getStreamMinVolume(it) },
                            maxVoiceVolume = { am.getStreamMaxVolume(it) },
                            setVoiceVolume = { stream, volume ->
                                try {
                                    am.setStreamVolume(stream, volume, 0)
                                } catch (e: SecurityException) {
                                    Log.w(TAG, "voice volume not changed (Do Not Disturb)", e)
                                }
                            },
                        ),
                    useSpeaker = useSpeaker,
                    onSuspend = onSuspend,
                    onFocusLost = onFocusLost,
                    onGiveBack = onGiveBack,
                    coolDownMs = coolDownMs,
                    fastRoute = fastRoute,
                )
            return controller
        }
    }
}
