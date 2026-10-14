// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/audio/AudioPlayback.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.playback

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ

/** Silence after the last audible frame before the track goes; a following burst then needs a new one. */
internal const val TRACK_IDLE_MS = 600L

/**
 * How long SCO stays up after the track closed, so a reply within it starts without SCO set-up. From API 35 the
 * platform stops honouring the communication device of an app with no voice playback or recording about 6 s after
 * the last one ended (AudioDeviceBroker's client check), so the hold stays below that.
 */
internal const val SCO_HOLD_MS = 5_000L

/**
 * The longest wait for SCO after focus came: longer than ScoLink's own 3 s readiness timeout, so a link that never
 * answers still ends the wait, and as long as the audio buffered meanwhile.
 */
internal const val SCO_PENDING_MAX_MS = 4_000L

/** Audio buffered while focus and SCO come up (SCO takes 1-2 s typically), so a cold burst keeps its first words. */
internal const val SCO_PENDING_MAX_SAMPLES = (SAMPLE_RATE_HZ * SCO_PENDING_MAX_MS / 1000).toInt()

/**
 * Over SCO, the least audio a new track holds before its first voice frame plays, padded with silence where the mix
 * holds less: a resampling SCO output mixes a period a little over a frame, and on a link already warm (SCO_HOT, or
 * SCO that transmit holds) nearly all of it is silence. Kept until SCO gets its own step (VOICE-LATENCY-PLAN R4). A
 * track without SCO gets none: the writer keeps its effective buffer full, of silence while nobody talks.
 */
internal const val PREROLL_SAMPLES = SAMPLE_RATE_HZ / 10

/**
 * Where the mix goes: one voice-communication track, with audio focus and, for a Bluetooth headset that carries
 * audio only over HFP, SCO. Every call runs on the playback thread. The mix (AudioPlayback) holds the audio until a
 * track plays it, and the writer (Playout) fills the track.
 *
 * - IDLE: no track, no focus, no SCO.
 * - AWAITING_FOCUS: focus asked for; the mix buffers until [onFocus] answers.
 * - PENDING_SCO: focus held and SCO asked for; the mix buffers (up to [SCO_PENDING_MAX_SAMPLES] a speaker) until
 *   [onScoUp], for at most [SCO_PENDING_MAX_MS].
 * - ACTIVE: the track plays, silence while nobody talks.
 * - SCO_HOT: [TRACK_IDLE_MS] of silence released the track, but focus and SCO stay for [SCO_HOLD_MS].
 * - FAILED: focus was refused or lost, SCO did not come or went down, or the track did not open or stopped taking
 *   audio: the burst's audio is discarded, holding nothing, until [TRACK_IDLE_MS] pass without new audio. One refusal
 *   or failure per burst, never one per packet.
 *
 * [demand] says the mix holds new audio. [onIdle] and [onWriteFailed] come from the writer, posted with the number
 * [open] returned for the track, so a report about a track already gone does nothing. [onIdle] comes each time the
 * writer wrote another [TRACK_IDLE_MS] of silence, so everything audible has played; audio that came meanwhile keeps
 * the track until the next.
 *
 * The parameters are the hardware: [schedule] runs a task on the playback thread after a delay and returns its
 * cancel; [focus] and [sco] hand requests to the audio thread, which owns the controller and the SCO link (focus
 * true is AudioController.enterRx, false is exitRx, which leaves a running transmit alone); [needsSco] says the route
 * is HFP-only Bluetooth; [open] builds and starts a track, over SCO behind the silence it is given, hands it to the
 * writer and returns its number (0 for none), and [close] takes it back and releases it; [queued] is the most audio
 * the mix holds for any speaker or the tone, and [discard] drops all of it; [routedType] is the device the track plays
 * on and [retarget] re-applies the router's choice to it.
 *
 * Every focus(true) is answered by one [onFocus] call, posted back to the playback thread with enterRx's result;
 * nothing plays before a grant. A focus loss reaches [onFocusLost] the same way. Every sco(true) is answered by
 * [onScoUp] or [onScoDown], posted back the same way, also when the link is already CONNECTED for another holder:
 * root B acquires the link, posts [onScoUp] at once if it is CONNECTED, and otherwise forwards its next CONNECTED
 * (onScoUp), DISCONNECTED or SUSPENDED (onScoDown). A missing answer ends the wait after [SCO_PENDING_MAX_MS].
 *
 * Timing (M2, [Timing]): a track over SCO's silent pad, as it opens, so its voice starts at track position n.
 */
internal class TrackSink(
    private val schedule: (delayMs: Long, task: Runnable) -> () -> Unit,
    private val focus: (on: Boolean) -> Unit,
    private val needsSco: () -> Boolean,
    private val sco: (on: Boolean) -> Unit,
    private val open: (overSco: Boolean, padSamples: Int) -> Int,
    private val close: () -> Unit,
    private val queued: () -> Int,
    private val discard: () -> Unit,
    private val routedType: () -> Int?,
    private val retarget: () -> Unit,
) {
    internal enum class State { IDLE, AWAITING_FOCUS, PENDING_SCO, ACTIVE, SCO_HOT, FAILED }

    internal var state = State.IDLE
        private set

    private var track = 0 // the open track's number
    private var trackOverSco = false
    private var holdingSco = false
    private var focusAnswersDue = 0
    private var cancelIdle: (() -> Unit)? = null // FAILED's end
    private var cancelSco: (() -> Unit)? = null // the PENDING_SCO deadline, or the SCO_HOT hold

    /** The mix holds new audio. */
    fun demand() {
        when (state) {
            State.IDLE -> begin()
            State.SCO_HOT -> resume()
            State.FAILED -> discardBurst()
            State.AWAITING_FOCUS, State.PENDING_SCO, State.ACTIVE -> Unit // the mix holds it until the track plays
        }
    }

    /**
     * The answer to a focus(true). Answers come in the order asked, so while a newer request is still due an older
     * answer is stale. A refusal drops the buffered audio and the rest of the burst.
     */
    fun onFocus(granted: Boolean) {
        if (focusAnswersDue > 0) focusAnswersDue--
        if (focusAnswersDue > 0 || state != State.AWAITING_FOCUS) return
        if (!granted) {
            fail()
            return
        }
        if (needsSco()) {
            state = State.PENDING_SCO
            holdingSco = true
            armSco(SCO_PENDING_MAX_MS) {
                if (state == State.PENDING_SCO) {
                    Log.w(TAG, "SCO not up for playback after $SCO_PENDING_MAX_MS ms")
                    fail()
                }
            }
            sco(true)
            return
        }
        play(overSco = false, refusal = "no playback track")
    }

    /** The controller lost focus to a call or another app: playback stops and the rest of the burst is dropped. */
    fun onFocusLost() {
        if (state != State.IDLE && state != State.FAILED) fail()
    }

    /** SCO reached CONNECTED: the track opens and plays what was buffered (a link up for transmit answers at once). */
    fun onScoUp() {
        if (state != State.PENDING_SCO) return
        cancelScoTimer()
        play(overSco = true, refusal = "no playback track over SCO")
    }

    /**
     * SCO did not come up, dropped or was suspended. While a burst waits for it or plays over it, the rest of the
     * burst is dropped (FAILED), so a link that keeps failing costs one attempt and one warning per burst, not one
     * per frame. In SCO_HOT no burst plays: the hold simply ends, as the platform ends it on its own (see
     * [SCO_HOLD_MS]), and the next audio starts afresh.
     */
    fun onScoDown() {
        when {
            state == State.PENDING_SCO || (state == State.ACTIVE && trackOverSco) -> {
                Log.w(TAG, "SCO went down under playback: dropping the rest of the burst")
                fail()
            }

            state == State.SCO_HOT -> {
                Log.i(TAG, "SCO ended during the hold")
                teardown()
            }
        }
    }

    /**
     * The writer wrote [TRACK_IDLE_MS] of silence into track [n]. Without SCO the track and focus go; over SCO only
     * the track does, and focus and SCO stay for [SCO_HOLD_MS]: media apps stay paused, and a reply within it starts
     * at once.
     */
    fun onIdle(n: Int) {
        if (state != State.ACTIVE || n != track || queued() > 0) return
        if (!trackOverSco) {
            teardown()
            return
        }
        close()
        track = 0
        trackOverSco = false
        state = State.SCO_HOT
        armSco(SCO_HOLD_MS) { if (state == State.SCO_HOT) teardown() }
    }

    /** A write into track [n] did not block: the track stopped or failed, and the rest of the burst is dropped. */
    fun onWriteFailed(n: Int) {
        if (state != State.ACTIVE || n != track) return
        Log.w(TAG, "the playback track stopped taking audio: dropping the rest of the burst")
        fail()
    }

    /**
     * The router's preferred output changed to a device of [type] (null: none). A track built for SCO goes when the
     * output leaves Bluetooth, and so does one left on the other internal device when the output flips between
     * speaker and earpiece: audio the mix still holds then starts a track on the new route. A track over SCO is
     * otherwise left to the communication device, never retargeted (an A2DP output is suspended while SCO runs); any
     * other track is.
     */
    fun onRoute(type: Int?) {
        val offBluetooth = type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO && type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        val internal = type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        when {
            offBluetooth && (state == State.SCO_HOT || (state == State.ACTIVE && trackOverSco)) -> rebuild()
            internal && state == State.ACTIVE && !trackOverSco && routedType() != type -> rebuild()
            state == State.ACTIVE && !trackOverSco -> retarget()
        }
    }

    /** Releases everything at once: unbind, death, shutdown. */
    fun teardown() {
        cancelIdle?.invoke()
        cancelIdle = null
        cancelScoTimer()
        if (state == State.ACTIVE) close()
        track = 0
        if (holdingSco) {
            holdingSco = false
            sco(false)
        }
        trackOverSco = false
        // A focus answer still due finds the sink no longer waiting; the controller gets exitRx after enterRx.
        if (state != State.IDLE && state != State.FAILED) focus(false)
        state = State.IDLE
    }

    private fun begin() {
        state = State.AWAITING_FOCUS
        focusAnswersDue++
        focus(true)
    }

    private fun resume() {
        cancelScoTimer()
        play(overSco = true, refusal = "no playback track over warm SCO")
    }

    /** Opens the track; over SCO behind silence up to [PREROLL_SAMPLES], less what the mix holds already. */
    private fun play(
        overSco: Boolean,
        refusal: String,
    ) {
        val pad = if (overSco) (PREROLL_SAMPLES - queued()).coerceAtLeast(0) else 0
        val n = open(overSco, pad)
        if (n == 0) {
            Log.w(TAG, refusal)
            fail()
            return
        }
        track = n
        trackOverSco = overSco
        state = State.ACTIVE
        if (overSco) Timing.event("rx.pad n=%d", pad.toLong())
    }

    /** The track goes, and audio the mix still holds starts one on the new route. */
    private fun rebuild() {
        teardown()
        if (queued() > 0) begin()
    }

    private fun fail() {
        teardown()
        state = State.FAILED
        discardBurst()
    }

    /** FAILED: the audio goes until [TRACK_IDLE_MS] pass without more, which ends the burst. */
    private fun discardBurst() {
        discard()
        cancelIdle?.invoke()
        cancelIdle = schedule(TRACK_IDLE_MS, Runnable { if (state == State.FAILED) state = State.IDLE })
    }

    private fun armSco(
        delayMs: Long,
        task: () -> Unit,
    ) {
        cancelScoTimer()
        cancelSco = schedule(delayMs, Runnable { task() })
    }

    private fun cancelScoTimer() {
        cancelSco?.invoke()
        cancelSco = null
    }
}

/**
 * The playback AudioTrack: voice communication and speech, 48 kHz mono 16-bit, with [TRACK_CAPACITY_FRAMES] of
 * capacity, of which the writer keeps only the effective size filled (Playout). It starts once that is full, which
 * the writer's first writes do at once. No app may capture it (ALLOW_CAPTURE_BY_NONE), and it has an audio session of
 * its own. [open] and [close] run on the playback thread, after the writer let go of the previous track and before it
 * takes the new one; the writer makes every call in between, through the [OutTrack] [open] returns.
 *
 * Timing (M2, [Timing]): each open with the performance mode the track got, its buffer's capacity and size in frames
 * and the type of the device it is routed to (-1 for none); each write once it returns, with its start position in
 * the track, the track's latest presentation timestamp (zeros until one), its underrun count so far and its effective
 * size in frames; and that count again at each close.
 */
internal class PcmTrack(
    private val preferred: () -> AudioDeviceInfo?,
) {
    /** The open track; read by the device tests. */
    internal var track: AudioTrack? = null
        private set

    /** A new track, playing; null when none opens. Over SCO it has no explicit device: ScoLink's pin routes it. */
    fun open(overSco: Boolean): OutTrack? {
        close()
        val bytes =
            AudioTrack
                .getMinBufferSize(SAMPLE_RATE_HZ, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(TRACK_CAPACITY_FRAMES * Short.SIZE_BYTES)
        val t =
            try {
                AudioTrack
                    .Builder()
                    .setAudioAttributes(
                        AudioAttributes
                            .Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                            .build(),
                    ).setAudioFormat(
                        AudioFormat
                            .Builder()
                            .setSampleRate(SAMPLE_RATE_HZ)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    ).setBufferSizeInBytes(bytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } catch (e: UnsupportedOperationException) {
                Log.e(TAG, "AudioTrack refused the format", e)
                return null
            }
        try {
            t.preferredDevice = if (overSco) null else preferred()
            t.play()
        } catch (e: IllegalStateException) {
            Log.e(TAG, "AudioTrack did not start", e)
            t.release()
            return null
        }
        track = t
        if (Timing.on) {
            Timing.event(
                "rx.track perf=%d cap=%d size=%d dev=%d",
                t.performanceMode.toLong(),
                t.bufferCapacityInFrames.toLong(),
                t.bufferSizeInFrames.toLong(),
                t.routedDevice?.type?.toLong() ?: -1L,
            )
        }
        return Out(t)
    }

    fun close() {
        val t = track ?: return
        track = null
        if (Timing.on) Timing.event("rx.close underruns=%d", t.underrunCount.toLong())
        try {
            t.stop()
        } catch (_: IllegalStateException) {
            // Never played.
        }
        t.release()
    }

    fun routedType(): Int? = track?.routedDevice?.type

    /** Re-applies the router's choice; TrackSink never retargets a track over SCO. */
    fun retarget() {
        track?.preferredDevice = preferred()
    }

    /** The writer's side of [t]. */
    private class Out(
        private val t: AudioTrack,
    ) : OutTrack {
        private var written = 0L
        private val stamp = AudioTimestamp()

        override val underruns: Int
            get() =
                try {
                    t.underrunCount
                } catch (_: IllegalStateException) {
                    0 // released under the writer, once a detach gave up waiting for it
                }

        override fun write(pcm: ShortArray): Int =
            try {
                val n = t.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                if (Timing.on) {
                    // Where this write starts in the track, and the track's latest presented (position, time).
                    if (!t.getTimestamp(stamp)) {
                        stamp.framePosition = 0
                        stamp.nanoTime = 0
                    }
                    Timing.event(
                        "rx.put pos=%d ppos=%d pts=%d u=%d size=%d",
                        written,
                        stamp.framePosition,
                        stamp.nanoTime,
                        t.underrunCount.toLong(),
                        t.bufferSizeInFrames.toLong(),
                    )
                }
                if (n > 0) written += n
                n
            } catch (_: IllegalStateException) {
                -1 // released under the write, once a detach gave up waiting for it
            }

        override fun resize(frames: Int): Int =
            try {
                t.setBufferSizeInFrames(frames)
            } catch (_: IllegalStateException) {
                -1 // released under the writer, once a detach gave up waiting for it
            }

        override fun pendingMs(): Long =
            try {
                unplayedMs(written, t.playbackHeadPosition)
            } catch (_: IllegalStateException) {
                0 // released under the writer, once a detach gave up waiting for it
            }
    }
}

/**
 * Of [written] frames, the milliseconds not yet played, rounded up, given the track's playback [head]: a 32-bit frame
 * count that wraps every 2^32 frames (about 24.9 h at 48 kHz), so the two are compared in 32 bits.
 */
internal fun unplayedMs(
    written: Long,
    head: Int,
): Long = ((written.toInt() - head).coerceAtLeast(0) * 1000L + SAMPLE_RATE_HZ - 1) / SAMPLE_RATE_HZ
