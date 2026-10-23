// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/audio/AudioCapture.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.capture

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioRouting
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_CAPTURE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_MIC_PERMISSION
import fi.opendefence.atak.voice.audio.route.Port
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val THREAD = "odvoice-capture"

/** In-place restarts in a row: a route change cascade fits; past that the input path is wedged. */
internal const val MAX_INPLACE_RESTARTS = 3

/**
 * Frames read in a row (5 s) that renew the restart budget: a record armed for VOX lives for hours, through route
 * changes spread over them, while a burst's record seldom reads this long.
 */
internal const val HEALTHY_FRAMES = 250

/** Two checks without a frame, about 1.5 s, restart a record whose read stalled without a routing callback. */
private const val STALL_CHECK_MS = 750L
private const val STALL_STRIKES = 2

/** A pause before reopening, so the platform finishes re-provisioning the input route. */
private const val RESTART_SETTLE_MS = 50L

private const val NO_DEVICE = -1

/** The tag of frames read while no burst runs: VOX's detector gets them, and nothing else (J2). Bursts count from 1. */
internal const val IDLE_TAG = -1

/**
 * The read loop, kept apart from AudioRecord so the JVM tests drive it with a fake read (plan §11.8). It runs on
 * the capture thread; [burst] and [running] are written by the audio thread, [running] also by [fault], and
 * [reportSilenced] is called on the main thread. Frames under [IDLE_TAG] go to [onIdleFrame] alone, only while no
 * [hold] is in force, and with the generation of the hold they were released under: each new one is a new input to the
 * detector. Hold generations come from [generations], which the capture's loops share, so neither a route report nor
 * an idle frame of an earlier loop ever carries a later loop's generation.
 */
internal class CaptureLoop(
    private val onFrame: (burst: Int, pcm: ShortArray) -> Unit,
    private val onFault: (Int) -> Unit,
    private val onSilenced: (burst: Int, silenced: Boolean) -> Unit,
    private val onIdleFrame: (pcm: ShortArray, hold: Int) -> Unit = { _, _ -> },
    private val generations: AtomicInteger = AtomicInteger(),
) {
    @Volatile var burst = 0

    val running = AtomicBoolean(false)

    /** The platform's last word on whether it silences this capture. */
    @Volatile var silenced = false
        private set

    /**
     * The platform says whether it silences the record (the microphone privacy toggle, the concurrent-capture
     * policy). AudioFlinger then keeps delivering frames at the normal rate with every sample zero, which nothing
     * in the samples tells apart from an input still warming up. A change is reported for the current burst, only
     * while the loop runs.
     */
    fun reportSilenced(s: Boolean) {
        if (!running.get() || s == silenced) return
        silenced = s
        onSilenced(burst, s)
    }

    /**
     * Later frames carry [b]. A silencing in force is reported again for it, as the platform reports none: a press
     * that takes a record silenced before it began ends as one silenced while it runs.
     */
    fun retag(b: Int) {
        burst = b
        if (running.get() && silenced) onSilenced(b, true)
    }

    /** Idle frames are withheld while held: from every idle entry, route change and reopen until the owner's check. */
    @Volatile var held = false
        private set

    private val holdLock = Any() // never the start's lock: the main thread takes this one

    /**
     * Written under [holdLock], after [held]; [pump] reads it without the lock, before [held]. So an idle frame never
     * carries a hold still in force, and one read after a hold's release carries that hold; only a hold taken and
     * released between the two reads reaches the next frame instead, which delays the detector's reset by one frame.
     */
    @Volatile private var holdGeneration = 0

    /** Any thread: withholds idle frames until [releaseHold] with the generation returned, or a later one. */
    fun hold(): Int =
        synchronized(holdLock) {
            held = true // ahead of the generation (see holdGeneration)
            holdGeneration = generations.incrementAndGet()
            holdGeneration
        }

    /** Any thread: the hold of [generation] ends, unless a later hold began since. */
    fun releaseHold(generation: Int) =
        synchronized(holdLock) {
            if (generation == holdGeneration) held = false
        }

    /** The generation of the last hold, as a route report carries it. */
    val holdGenerationNow: Int
        get() = synchronized(holdLock) { holdGeneration }

    /** Frames delivered since the capture started, for the stall check. */
    @Volatile var frames = 0L
        private set

    @Volatile private var restartRequested = false

    /** Any thread: the next turn of the loop reopens the record instead of reading. */
    fun requestRestart() {
        restartRequested = true
    }

    /**
     * Ends the loop and reports [code] only when this call ends it: after a stop(), or a fault already reported, it
     * does nothing, so a stop() that lands between a failed read and this call is no fault.
     */
    fun fault(code: Int) {
        if (running.compareAndSet(true, false)) onFault(code)
    }

    /** Any thread: ends the loop, after a start that [startWhileRunning] has under way. */
    @Synchronized fun end() {
        running.set(false)
    }

    /** Runs [start] while the loop runs, atomically with [end], so no start follows the end. False when it did not. */
    @Synchronized fun startWhileRunning(start: () -> Unit): Boolean {
        if (!running.get()) return false
        start()
        return true
    }

    /**
     * Reads [FRAME_SAMPLES] frames until stopped, each tagged with the burst it was read for, and an idle one with the
     * hold it was released under. A failed read, or a requested restart, calls [reopen] in place, at most
     * [MAX_INPLACE_RESTARTS] times without [HEALTHY_FRAMES] frames in between; [reopen] reports its own failure, and
     * the loop reports its own through [fault]. Returns true when the loop gave up on its own, with [running] cleared.
     */
    fun pump(
        read: (ShortArray) -> Int,
        reopen: () -> Boolean,
    ): Boolean {
        frames = 0
        restartRequested = false
        var restarts = 0
        var healthy = 0
        while (running.get()) {
            val frame = ShortArray(FRAME_SAMPLES) // a short read leaves the rest silent
            val n =
                try {
                    read(frame)
                } catch (e: RuntimeException) {
                    Log.w(TAG, "capture read failed", e)
                    -1
                }
            if (!running.get()) break
            if (n > 0 && !restartRequested) {
                frames++
                if (++healthy == HEALTHY_FRAMES) restarts = 0
                val b = burst
                if (silenced) continue // a silenced record reads zeros, which nothing gets
                val generation = holdGeneration // before held (see holdGeneration)
                when {
                    b != IDLE_TAG -> onFrame(b, frame)
                    !held -> onIdleFrame(frame, generation)
                }
                continue
            }
            restartRequested = false
            healthy = 0
            if (restarts++ == MAX_INPLACE_RESTARTS) {
                Log.e(TAG, "capture input keeps failing after $MAX_INPLACE_RESTARTS restarts")
                fault(FAULT_CAPTURE)
                return true
            }
            if (!reopen()) {
                running.set(false)
                return true
            }
        }
        return false
    }
}

/**
 * Microphone capture for one press at a time: [FRAME_SAMPLES] frames of 48 kHz mono PCM from AudioRecord on its
 * own thread, each tagged with the press's burst. Faults go to [onFault]; whether the platform silences the record
 * goes to [onSilenced], from the main thread. Called from the audio thread.
 *
 * VOICE_COMMUNICATION brings the platform's voice processing (echo cancelling, noise suppression, gain); nothing is
 * layered on top. The platform can invalidate a running record when the input route changes (SCO up or down, a
 * wired attach), so a routing listener and a stall check reopen the record in place, at most
 * [MAX_INPLACE_RESTARTS] times in a row. The restart runs on the capture thread, so no read ever sees the record swapped, and
 * its start is atomic with [stop]'s end of the run ([CaptureLoop.startWhileRunning]): a reopen that a stop overtook
 * never starts its record.
 */
internal class AudioCapture(
    private val context: Context,
    private val onFrame: (burst: Int, pcm: ShortArray) -> Unit,
    private val onFault: (Int) -> Unit,
    private val onSilenced: (burst: Int, silenced: Boolean) -> Unit,
    private val onIdleFrame: (pcm: ShortArray, hold: Int) -> Unit = { _, _ -> },
    private val onRoute: (input: Port?, hold: Int) -> Unit = { _, _ -> },
) {
    private val main = Handler(Looper.getMainLooper())
    private val generations = AtomicInteger() // every run's holds, in one count

    /**
     * One capture from start to stop, with its own loop, record and watchers. A stopped run's thread can still be
     * finishing a read, and it never touches the next run's record.
     */
    private inner class Run {
        val loop = CaptureLoop(onFrame, onFault, onSilenced, onIdleFrame, generations)

        @Volatile var record: AudioRecord? = null

        // Written on the main thread only.
        private var routedId = NO_DEVICE
        private var routeResolved = false
        private var stallFrames = -1L
        private var stallStrikes = 0

        val routing =
            object : AudioRouting.OnRoutingChangedListener {
                override fun onRoutingChanged(router: AudioRouting) {
                    if (!loop.running.get()) return
                    val id = router.routedDevice?.id ?: NO_DEVICE
                    if (id == routedId) return
                    val firstSettle = !routeResolved && routedId == NO_DEVICE && id != NO_DEVICE
                    routedId = id
                    if (id != NO_DEVICE) routeResolved = true
                    // The route settling after start is no change; an unresolved route waits for the next one.
                    if (firstSettle) {
                        reportRoute()
                        return
                    }
                    loop.hold() // idle frames wait for the owner's check of the next input
                    if (id == NO_DEVICE) return
                    Log.w(TAG, "capture input route changed: reopening the record")
                    restart()
                }
            }

        /** The record's own monitor: the configurations it passes are this record's (its port) only. */
        val recording =
            object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                    configs.lastOrNull()?.let { loop.reportSilenced(it.isClientSilenced) }
                }
            }

        val stallCheck =
            object : Runnable {
                override fun run() {
                    if (!loop.running.get()) return
                    val frames = loop.frames
                    if (frames == stallFrames) {
                        if (++stallStrikes >= STALL_STRIKES) {
                            Log.w(TAG, "capture read stalled at frame $frames: reopening the record")
                            stallStrikes = 0
                            restart()
                        }
                    } else {
                        stallStrikes = 0
                    }
                    stallFrames = frames
                    main.postDelayed(this, STALL_CHECK_MS)
                }
            }

        /** Main thread: a fresh record starts with a fresh route and a fresh stall count. */
        fun resetWatch(r: AudioRecord) {
            routedId = r.routedDevice?.id ?: NO_DEVICE
            routeResolved = routedId != NO_DEVICE
            stallFrames = -1
            stallStrikes = 0
            main.removeCallbacks(stallCheck)
            main.postDelayed(stallCheck, STALL_CHECK_MS)
            if (routeResolved) reportRoute()
        }

        /** Main thread: the record's routed input, with the hold the owner may lift once it checked it. */
        fun reportRoute() {
            val r = record ?: return
            // The generation first: a reopen in between then leaves its newer hold in force, never paired with this input.
            val hold = loop.holdGenerationNow
            onRoute(r.routedDevice?.let { Port(it.type, it.id, it.address) }, hold)
        }

        /** Any thread: stopping the record unblocks the read, and the loop reopens it. */
        fun restart() {
            loop.requestRestart()
            try {
                record?.stop()
            } catch (_: IllegalStateException) {
                // Already stopped: the loop reopens it anyway.
            }
        }

        fun read(frame: ShortArray): Int {
            val r = record ?: return -1
            val n = r.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
            if (Timing.on && loop.burst != IDLE_TAG) {
                // The record's latest (position, time) pair places this frame, which starts at position f x FRAME_SAMPLES.
                val stamp = AudioTimestamp()
                try {
                    r.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC)
                } catch (_: IllegalStateException) {
                    // stop() released the record under this read, whose frame is never delivered: the stamp stays 0.
                }
                Timing.event("tx.cap b=%d f=%d pos=%d ts=%d", loop.burst.toLong(), loop.frames, stamp.framePosition, stamp.nanoTime)
            }
            return n
        }
    }

    @Volatile private var run: Run? = null

    /** The live record's audio session, or 0: playback joins it, so the echo canceller sees the downlink (PcmTrack). */
    val sessionId: Int
        get() = run?.record?.audioSessionId ?: 0

    /**
     * Starts capture tagged with [burst]. A burst's running record is retagged ([CaptureLoop.retag]); an idle one, VOX's,
     * is stopped first, so a burst never runs on a record that listened before its press.
     */
    fun start(burst: Int) {
        run?.loop?.let {
            if (it.running.get()) {
                if (it.burst != IDLE_TAG) {
                    it.retag(burst)
                    return
                }
                stop() // J2's chokepoint, whatever the caller: no pre-press audio, no net audio still playing
            }
        }
        val r = Run()
        r.loop.burst = burst
        r.loop.running.set(true)
        val record = open(r) ?: return
        r.record = record
        run = r
        if (!begin(r, record)) {
            stop()
            return
        }
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            if (r.loop.pump(r::read) { reopen(r) }) teardown(r)
        }, THREAD).start()
    }

    /**
     * VOX (VOICE-ROADMAP §1.3): keeps a record open under [IDLE_TAG], its frames for the detector alone and withheld
     * until the owner checked the input the record reports ([onRoute]) and lifted the hold this returns
     * ([releaseHold]). A running record is retagged and reported again; otherwise one opens on the capture thread, so
     * the audio thread never waits for its build.
     */
    fun arm(): Int {
        run?.let { live ->
            if (live.loop.running.get()) {
                val generation = live.loop.hold()
                live.loop.retag(IDLE_TAG)
                main.post { live.reportRoute() }
                return generation
            }
        }
        val r = Run()
        r.loop.burst = IDLE_TAG
        val generation = r.loop.hold()
        r.loop.running.set(true)
        run = r
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            if (openFresh(r) && r.loop.pump(r::read) { reopen(r) }) teardown(r)
        }, THREAD).start()
        return generation
    }

    /** The hold of [generation] ends, unless a later one began since: the owner checked the reported input. */
    fun releaseHold(generation: Int) {
        run?.loop?.releaseHold(generation)
    }

    /** Releasing the record unblocks the read, and the capture thread ends. */
    fun stop() {
        val r = run ?: return
        run = null
        r.loop.end()
        teardown(r)
    }

    private fun teardown(r: Run) {
        val record = r.record ?: return
        r.record = null
        main.removeCallbacks(r.stallCheck)
        record.removeOnRoutingChangedListener(r.routing)
        unregisterRecording(r, record)
        release(record)
    }

    /**
     * Ends the record's monitor: its thread and its AudioService registration, which release() leaves behind. A
     * reopen's fresh record that a stop() took before begin() registered on it has none yet, and begin() removes it
     * then; when both get there, the second finds it gone.
     */
    private fun unregisterRecording(
        r: Run,
        record: AudioRecord,
    ) {
        try {
            record.unregisterAudioRecordingCallback(r.recording)
        } catch (_: IllegalArgumentException) {
            // Not registered, or already unregistered by the other side of that race.
        }
    }

    /**
     * The permission is checked first: without it build() throws UnsupportedOperationException, the same as for a
     * refused format.
     */
    private fun open(r: Run): AudioRecord? {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "microphone refused: no RECORD_AUDIO")
            r.loop.fault(FAULT_MIC_PERMISSION)
            return null
        }
        val building = System.nanoTime()
        val record =
            try {
                AudioRecord
                    .Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(
                        AudioFormat
                            .Builder()
                            .setSampleRate(SAMPLE_RATE_HZ)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build(),
                    ).setBufferSizeInBytes(bufferBytes())
                    .build()
            } catch (e: UnsupportedOperationException) {
                Log.e(TAG, "AudioRecord refused the format", e)
                r.loop.fault(FAULT_CAPTURE)
                return null
            }
        Timing.event("tx.rec.build b=%d dur=%d", r.loop.burst.toLong(), System.nanoTime() - building)
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord did not initialise (state=${record.state})")
            record.release()
            r.loop.fault(FAULT_CAPTURE)
            return null
        }
        preferScoInput(record)
        return record
    }

    private fun begin(
        r: Run,
        record: AudioRecord,
    ): Boolean {
        // Registered before the start: the start's own configuration change reports a capture silenced at once.
        record.registerAudioRecordingCallback(context.mainExecutor, r.recording)
        val starting = System.nanoTime()
        val started =
            try {
                r.loop.startWhileRunning { record.startRecording() }
            } catch (e: IllegalStateException) {
                Log.e(TAG, "AudioRecord did not start", e)
                r.loop.fault(FAULT_CAPTURE)
                return false
            }
        if (!started) {
            // A stop() ended the run since the reopen's swap: its teardown may have run before the register.
            unregisterRecording(r, record)
            return false
        }
        Timing.event("tx.rec.start b=%d dur=%d", r.loop.burst.toLong(), System.nanoTime() - starting)
        record.addOnRoutingChangedListener(r.routing, main)
        main.post {
            r.resetWatch(record)
            if (r.record === record) {
                record.activeRecordingConfiguration?.let { r.loop.reportSilenced(it.isClientSilenced) }
            }
        }
        Log.i(TAG, "capture started, input type ${record.routedDevice?.type}")
        return true
    }

    /** On the capture thread: releases the dead record and opens a fresh one. A stop() can land at any step. */
    private fun reopen(r: Run): Boolean {
        teardown(r)
        r.loop.hold() // the fresh record's input is checked again before idle frames flow
        SystemClock.sleep(RESTART_SETTLE_MS)
        if (!openFresh(r)) return false
        Log.i(TAG, "capture reopened in place")
        return true
    }

    /** On the capture thread: opens and starts a record for [r], unless a stop() lands at any step. */
    private fun openFresh(r: Run): Boolean {
        if (!r.loop.running.get()) return false
        val fresh = open(r) ?: return false
        r.record = fresh
        if (!begin(r, fresh) || !r.loop.running.get()) {
            // A failed start, or a stop() that cleared the run while the fresh record started: release it here.
            teardown(r)
            return false
        }
        return true
    }

    /** Bluetooth SCO is the only Bluetooth input; otherwise the platform picks the built-in or wired microphone. */
    private fun preferScoInput(record: AudioRecord) {
        val am = context.getSystemService(AudioManager::class.java) ?: return
        am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }?.let {
            record.preferredDevice = it
        }
    }

    private fun release(record: AudioRecord) {
        try {
            record.stop()
        } catch (_: IllegalStateException) {
            // Never started or already stopped.
        }
        record.release()
    }

    private fun bufferBytes(): Int =
        AudioRecord
            .getMinBufferSize(SAMPLE_RATE_HZ, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(FRAME_SAMPLES * Short.SIZE_BYTES * 8)
}
