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
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ

/** Silence after the last frame before the track goes; a following burst then needs a new one. */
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
 * The least audio a new track holds before its first voice frame plays, padded with silence where less is queued:
 * the track starts at one frame, and AudioFlinger mixes a streaming track only while it holds a full mixer period,
 * so the frame-clock mixer's one frame per 20 ms alone would leave no margin for a late write or a resampling SCO
 * output. A track without SCO gets it whole, as silence ahead of the audio buffered while focus came; a track over
 * SCO gets silence up to it ahead of what was buffered, nearly all of it on a warm link (SCO_HOT, or SCO that
 * transmit holds). So no burst starts with dropouts mid-syllable.
 */
internal const val PREROLL_SAMPLES = SAMPLE_RATE_HZ / 10

/**
 * Where mixed playback goes: one voice-communication track, with audio focus and, for a Bluetooth headset that
 * carries audio only over HFP, SCO. Every call runs on the playback thread. [write] is AudioPlayback's write.
 *
 * - IDLE: no track, no focus, no SCO.
 * - AWAITING_FOCUS: focus asked for; audio is buffered until [onFocus] answers.
 * - PENDING_SCO: focus held and SCO asked for; audio is buffered (up to [SCO_PENDING_MAX_SAMPLES]) until [onScoUp],
 *   for at most [SCO_PENDING_MAX_MS].
 * - ACTIVE: the track plays.
 * - SCO_HOT: [TRACK_IDLE_MS] of silence, and the track played out, released the track, but focus and SCO stay for
 *   [SCO_HOLD_MS].
 * - FAILED: focus was refused or lost, SCO did not come or went down, or no track opened: the rest of the burst is
 *   dropped, holding nothing, until [TRACK_IDLE_MS] of silence. One refusal or failure per burst, never one per frame.
 *
 * The parameters are the hardware: [schedule] runs a task on the playback thread after a delay and returns its
 * cancel; [focus] and [sco] hand requests to the audio thread, which owns the controller and the SCO link (focus
 * true is AudioController.enterRx, false is exitRx, which leaves a running transmit alone); [needsSco]
 * says the route is HFP-only Bluetooth; [open], [put] and [close] drive the track; [routedType] is the device the
 * track plays on and [retarget] re-applies the router's choice to it.
 *
 * Every focus(true) is answered by one [onFocus] call, posted back to the playback thread with enterRx's result;
 * nothing plays before a grant. A focus loss reaches [onFocusLost] the same way. Every sco(true) is answered by
 * [onScoUp] or [onScoDown], posted back the same way, also when the link is already CONNECTED for another holder:
 * root B acquires the link, posts [onScoUp] at once if it is CONNECTED, and otherwise forwards its next CONNECTED
 * (onScoUp), DISCONNECTED or SUSPENDED (onScoDown). A missing answer ends the wait after [SCO_PENDING_MAX_MS].
 *
 * [open] takes the samples that will be written at once beyond the usual frame, so the buffered audio is replayed
 * into a track with room for it and the replay never blocks the playback thread, and whether the track plays over
 * SCO, where the pinned communication device routes it rather than the router. [pendingMs] is the audio the track
 * holds and has not played yet: the idle close waits for it, since closing drops it.
 *
 * Timing (M2, [Timing]): each new track's silent pad, logged once it is written, so the audio after it starts at
 * track position n.
 */
internal class TrackSink(
    private val schedule: (delayMs: Long, task: Runnable) -> () -> Unit,
    private val focus: (on: Boolean) -> Unit,
    private val needsSco: () -> Boolean,
    private val sco: (on: Boolean) -> Unit,
    private val open: (backlogSamples: Int, overSco: Boolean) -> Boolean,
    private val put: (ShortArray) -> Unit,
    private val close: () -> Unit,
    private val pendingMs: () -> Long,
    private val routedType: () -> Int?,
    private val retarget: () -> Unit,
) {
    internal enum class State { IDLE, AWAITING_FOCUS, PENDING_SCO, ACTIVE, SCO_HOT, FAILED }

    internal var state = State.IDLE
        private set

    private var trackOverSco = false
    private var holdingSco = false
    private var focusAnswersDue = 0
    private val buffered = ArrayDeque<ShortArray>()
    private var bufferedSamples = 0
    private var cancelIdle: (() -> Unit)? = null
    private var cancelSco: (() -> Unit)? = null // the PENDING_SCO deadline, or the SCO_HOT hold
    private var drainLeftMs = Long.MAX_VALUE // what the track still held at the last idle check

    fun write(pcm: ShortArray) {
        when (state) {
            State.IDLE -> begin(pcm)
            State.AWAITING_FOCUS, State.PENDING_SCO -> buffer(pcm)
            State.ACTIVE -> put(pcm)
            State.SCO_HOT -> resume(pcm)
            State.FAILED -> Unit // dropped until the burst ends
        }
        // Focus and SCO set-up can outlast the idle timeout of a short burst: no idle timer until the track plays.
        if (state == State.ACTIVE || state == State.FAILED) armIdle()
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
        if (!open(PREROLL_SAMPLES + bufferedSamples, false)) {
            Log.w(TAG, "no playback track")
            fail()
            return
        }
        state = State.ACTIVE
        put(ShortArray(PREROLL_SAMPLES))
        Timing.event("rx.pad n=%d", PREROLL_SAMPLES.toLong())
        replay()
        armIdle()
    }

    /** The controller lost focus to a call or another app: playback stops and the rest of the burst is dropped. */
    fun onFocusLost() {
        if (state != State.IDLE && state != State.FAILED) fail()
    }

    /**
     * SCO reached CONNECTED: build the track and play what was buffered, behind silence up to [PREROLL_SAMPLES] when
     * less was buffered (a link already up for transmit answers within a frame or two).
     */
    fun onScoUp() {
        if (state != State.PENDING_SCO) return
        cancelScoTimer()
        val cushion = (PREROLL_SAMPLES - bufferedSamples).coerceAtLeast(0)
        if (!open(cushion + bufferedSamples, true)) {
            Log.w(TAG, "no playback track over SCO")
            fail()
            return
        }
        trackOverSco = true
        state = State.ACTIVE
        if (cushion > 0) put(ShortArray(cushion))
        Timing.event("rx.pad n=%d", cushion.toLong())
        replay()
        armIdle()
    }

    /**
     * SCO did not come up, dropped or was suspended. While a burst waits for it or plays over it, the rest of the
     * burst is dropped (FAILED), so a link that keeps failing costs one attempt and one warning per burst, not one
     * per frame. In SCO_HOT no burst plays: the hold simply ends, as the platform ends it on its own (see
     * [SCO_HOLD_MS]), and the next frame starts afresh.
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
     * The router's preferred output changed to a device of [type] (null: none). A track built for SCO goes when the
     * output leaves Bluetooth, and so does one left on the other internal device when the output flips between
     * speaker and earpiece: the next frame builds a track for the new route. A track over SCO is otherwise left to
     * the communication device, never retargeted (an A2DP output is suspended while SCO runs); any other track is.
     */
    fun onRoute(type: Int?) {
        val offBluetooth = type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO && type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        val internal = type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        when {
            offBluetooth && (state == State.SCO_HOT || (state == State.ACTIVE && trackOverSco)) -> teardown()
            internal && state == State.ACTIVE && !trackOverSco && routedType() != type -> teardown()
            state == State.ACTIVE && !trackOverSco -> retarget()
        }
    }

    /** Releases everything at once: unbind, death, shutdown. */
    fun teardown() {
        cancelIdle?.invoke()
        cancelIdle = null
        cancelScoTimer()
        if (state == State.ACTIVE) close()
        if (holdingSco) {
            holdingSco = false
            sco(false)
        }
        trackOverSco = false
        buffered.clear()
        bufferedSamples = 0
        // A focus answer still due finds the sink no longer waiting; the controller gets exitRx after enterRx.
        if (state != State.IDLE && state != State.FAILED) focus(false)
        state = State.IDLE
    }

    private fun begin(pcm: ShortArray) {
        state = State.AWAITING_FOCUS
        buffer(pcm)
        focusAnswersDue++
        focus(true)
    }

    private fun resume(pcm: ShortArray) {
        cancelScoTimer()
        if (!open(PREROLL_SAMPLES, true)) {
            Log.w(TAG, "no playback track over warm SCO")
            fail()
            return
        }
        trackOverSco = true
        state = State.ACTIVE
        put(ShortArray(PREROLL_SAMPLES))
        Timing.event("rx.pad n=%d", PREROLL_SAMPLES.toLong())
        put(pcm)
    }

    /** Releases everything and drops frames until [TRACK_IDLE_MS] of silence ends the burst. */
    private fun fail() {
        teardown()
        state = State.FAILED
        armIdle()
    }

    private fun buffer(pcm: ShortArray) {
        buffered.addLast(pcm)
        bufferedSamples += pcm.size
        while (bufferedSamples > SCO_PENDING_MAX_SAMPLES) bufferedSamples -= buffered.removeFirst().size
    }

    private fun replay() {
        while (buffered.isNotEmpty()) put(buffered.removeFirst())
        bufferedSamples = 0
    }

    private fun armIdle() {
        drainLeftMs = Long.MAX_VALUE
        cancelIdle?.invoke()
        cancelIdle = schedule(TRACK_IDLE_MS, Runnable { onIdle() })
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

    private fun onIdle() {
        cancelIdle = null
        if (state == State.FAILED) {
            state = State.IDLE // the burst ended
            return
        }
        if (state != State.ACTIVE) return
        // Closing drops what the track has not played: the backlog replayed after SCO set-up can outlast the idle
        // time. Wait while it plays out; a track that stopped playing (no progress since the last check) goes.
        val left = pendingMs()
        if (left in 1 until drainLeftMs) {
            drainLeftMs = left
            cancelIdle = schedule(left, Runnable { onIdle() })
            return
        }
        if (!trackOverSco) {
            teardown()
            return
        }
        // Keep focus and SCO: media apps stay paused, and a reply within SCO_HOLD_MS starts at once.
        close()
        trackOverSco = false
        state = State.SCO_HOT
        armSco(SCO_HOLD_MS) { if (state == State.SCO_HOT) teardown() }
    }
}

/**
 * The playback AudioTrack: voice communication and speech, 48 kHz mono 16-bit, at least 200 ms of buffer plus the
 * backlog [open] is given, so replaying audio buffered during focus and SCO set-up never blocks. It starts playing
 * from its first frame: the default start threshold is the whole buffer, which a short tone or a replayed backlog
 * never fills. TrackSink starts every track with at least [PREROLL_SAMPLES] queued, the margin the default threshold
 * gave. No app may capture it (ALLOW_CAPTURE_BY_NONE). It joins the capture's audio session when there is one, so the
 * platform's echo canceller has the downlink to subtract from the microphone. Used from the playback thread only.
 *
 * Timing (M2, [Timing]): each open with the performance mode the track got, its buffer's capacity and size in frames
 * and the type of the device it is routed to (-1 for none); each write with its start position in the track (the next
 * write's shows how much it took), the track's latest presentation timestamp and its underrun count so far, and that
 * count again at each close. A playing track that runs dry underruns, so the count at a close includes the drain
 * after every burst it played; a burst's own underruns are the count's rise between its first and its last write.
 */
internal class PcmTrack(
    private val captureSession: () -> Int,
    private val preferred: () -> AudioDeviceInfo?,
) {
    /** The open track; read by the device tests. */
    internal var track: AudioTrack? = null
        private set
    private var framesWritten = 0L

    /** Over SCO the track has no explicit device: the communication device ScoLink pinned routes it. */
    fun open(
        backlogSamples: Int,
        overSco: Boolean,
    ): Boolean {
        close()
        val bytes =
            AudioTrack
                .getMinBufferSize(SAMPLE_RATE_HZ, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(SAMPLE_RATE_HZ * Short.SIZE_BYTES / 5) + backlogSamples * Short.SIZE_BYTES
        val builder =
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
        val session = captureSession()
        if (session != 0) builder.setSessionId(session)
        val t =
            try {
                builder.build()
            } catch (e: UnsupportedOperationException) {
                Log.e(TAG, "AudioTrack refused the format", e)
                return false
            }
        try {
            t.setStartThresholdInFrames(FRAME_SAMPLES)
            t.preferredDevice = if (overSco) null else preferred()
            t.play()
        } catch (e: IllegalStateException) {
            Log.e(TAG, "AudioTrack did not start", e)
            t.release()
            return false
        }
        track = t
        framesWritten = 0
        if (Timing.on) {
            Timing.event(
                "rx.track perf=%d cap=%d size=%d dev=%d",
                t.performanceMode.toLong(),
                t.bufferCapacityInFrames.toLong(),
                t.bufferSizeInFrames.toLong(),
                t.routedDevice?.type?.toLong() ?: -1L,
            )
        }
        return true
    }

    /** Blocks until there is room; the mixer's frame clock and the backlog room in [open] keep it from waiting. */
    fun put(pcm: ShortArray) {
        val t = track ?: return
        val n = t.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
        if (Timing.on) {
            // Where this write starts in the track, and the track's latest presented (position, time): zeros until one.
            val stamp = AudioTimestamp().also { t.getTimestamp(it) }
            Timing.event("rx.put pos=%d ppos=%d pts=%d u=%d", framesWritten, stamp.framePosition, stamp.nanoTime, t.underrunCount.toLong())
        }
        if (n < 0) Log.w(TAG, "AudioTrack write failed") else framesWritten += n
    }

    /** The audio written and not yet played, in milliseconds, rounded up. */
    fun pendingMs(): Long {
        val t = track ?: return 0
        val played = t.playbackHeadPosition.toLong() and 0xFFFF_FFFFL // an unsigned 32-bit frame count
        return ((framesWritten - played) * 1000 + SAMPLE_RATE_HZ - 1).coerceAtLeast(0) / SAMPLE_RATE_HZ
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
}
