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

/**
 * The tag of frames read while no burst runs: VOX's detector gets them, and nothing else but VOX's onset ring (J2).
 * Presses' bursts count up from 1; VOX's, numbered by the capture thread at its open decision, down from -2.
 */
internal const val IDLE_TAG = -1

/** Whether [tag] is a press's burst: the only tag [AudioCapture.start] keeps a running record under. */
internal fun pressTag(tag: Int) = tag > 0

/**
 * The read loop, kept apart from AudioRecord so the JVM tests drive it with a fake read (plan §11.8). It runs on the
 * capture thread; [running] is written by the audio thread and by [fault], and [reportSilenced] is called on the main
 * thread. [pump] forks each frame by the tag it was read under (J2): a press's burst's go to [onFrame] alone, and idle
 * ones ([IDLE_TAG]) to [detect] alone, only while no [hold] is in force, and with the generation of the hold they were
 * released under: each new one is a new input to the detector. Hold generations come from [generations], which the
 * capture's loops share, so neither a route report nor an idle frame of an earlier loop ever carries a later loop's
 * generation.
 *
 * VOX's onset (VOICE-ROADMAP M6c): once [onVoxOpen] is wired, an idle frame after which [detect] answers that the gate
 * is open, right after a read the detector heard with the gate closed ([prev]), begins a VOX burst. The loop draws its
 * number from [voxIds], which the capture's loops share so none is used twice, and tags the record with it; then it
 * posts the open, the onset ring (that previous read and this one, by reference, never copied), and from the next read
 * on each frame the gate stays open for, all to [onFrame] under the number. The detector hears those frames too, so the
 * hold counts. The burst ends on this thread at the frame the gate closes on, which stays idle, at the first held
 * frame, or at a restart, each with [onVoxClose] posted first; or on the audio thread by [untag], which posts nothing.
 * Only the audio thread sets the tag ([burst]: start, retag, arm), by plain writes; the loop changes it only by
 * compare-and-set, from [IDLE_TAG] to a number it drew and back, so it never overwrites another tag written since the
 * read. Nothing orders the two: an arm's retag to [IDLE_TAG] right after the loop's compare-and-set drops the number
 * with no close, and a loop stopped after its last running check can still draw a number and post its open: the
 * open's receiver takes it only while the live record still carries its number. Between reads the loop keeps no frame
 * but [prev].
 */
internal class CaptureLoop(
    private val onFrame: (burst: Int, pcm: ShortArray) -> Unit,
    private val onFault: (Int) -> Unit,
    private val onSilenced: (burst: Int, silenced: Boolean) -> Unit,
    private val detect: (pcm: ShortArray, hold: Int) -> Boolean = { _, _ -> false }, // the gate's state after the frame
    private val generations: AtomicInteger = AtomicInteger(),
    private val voxIds: AtomicInteger = AtomicInteger(IDLE_TAG),
    private val onVoxOpen: ((burst: Int) -> Unit)? = null, // null: the gate's answers change nothing
    private val onVoxClose: (burst: Int) -> Unit,
) {
    private val tag = AtomicInteger()

    /** The tag the next read carries; 0 until the first start or arm. */
    var burst: Int
        get() = tag.get()
        set(value) {
            tag.set(value)
        }

    /**
     * The capture thread's: the last read, by reference, while the detector heard it and the gate stayed closed, as
     * the onset ring's first frame; null after any other read. The tests read it.
     */
    internal var prev: ShortArray? = null
        private set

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

    /** The audio thread: a press's [b] takes the record over only from a press's burst ([pressTag]). True when it did. */
    fun pressRetag(b: Int): Boolean = pressTag(burst).also { if (it) retag(b) }

    /** The audio thread ended VOX's burst [b]: later frames reach the detector alone, with no close posted. */
    fun untag(b: Int) {
        if (b < IDLE_TAG) tag.compareAndSet(b, IDLE_TAG)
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
     * the loop reports its own through [fault]. A restart ends a VOX burst and forgets [prev], so no ring spans two
     * records. Returns true when the loop gave up on its own, with [running] cleared.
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
                fork(frame)
                continue
            }
            restartRequested = false
            healthy = 0
            endVox(burst)
            prev = null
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

    /** J2's fork: where [frame] goes, by the tag it was read under. */
    private fun fork(frame: ShortArray) {
        val b = burst
        val generation = holdGeneration // before held (see holdGeneration)
        when {
            silenced -> {
                prev = null // a silenced record reads zeros, which nothing gets
                endVox(b) // as a held frame does: a silencing that lands on VOX's onset leaves no burst on air
            }

            pressTag(b) -> {
                prev = null
                onFrame(b, frame) // a press's burst, held or not
            }

            held -> {
                prev = null
                endVox(b) // nothing until the owner's check: VOX's burst ends at its record's first held frame
            }

            else -> {
                heard(b, frame, detect(frame, generation))
            }
        }
    }

    /** The detector heard [frame], read under [b], and the gate is [open] after it. */
    private fun heard(
        b: Int,
        frame: ShortArray,
        open: Boolean,
    ) {
        if (b < IDLE_TAG) { // VOX's burst
            if (open) onFrame(b, frame) else endVox(b) // the frame the gate closes on stays idle
        } else if (open) {
            prev?.let { begin(it, frame) } // the gate opened on this frame: the read before was heard closed
        }
        prev = if (open) null else frame
    }

    /** The gate opened on [frame], read right after [ring]: VOX's onset, posted under a number of its own. */
    private fun begin(
        ring: ShortArray,
        frame: ShortArray,
    ) {
        val opened = onVoxOpen ?: return
        val decided = System.nanoTime()
        val b = voxIds.decrementAndGet()
        if (!tag.compareAndSet(IDLE_TAG, b)) return // the audio thread retagged the record since the read
        opened(b)
        onFrame(b, ring)
        onFrame(b, frame)
        Timing.event("vox.open b=%d f=%d dec=%d", b.toLong(), frames - 1, decided)
    }

    /** VOX's burst [b] ends here, unless the audio thread ended it first: the close goes out ahead of later frames. */
    private fun endVox(b: Int) {
        if (b < IDLE_TAG && tag.compareAndSet(b, IDLE_TAG)) onVoxClose(b)
    }
}

/**
 * Microphone capture for one press at a time, or VOX's armed record: [FRAME_SAMPLES] frames of 48 kHz mono PCM from
 * AudioRecord on its own thread, each tagged with the burst it was read for, a press's or a VOX burst's ([CaptureLoop]).
 * Faults go to [onFault]; whether the platform silences the record goes to [onSilenced], from the main thread. Called
 * from the audio thread.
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
    // VOX's. Each default fails closed: VOX never opens without detect or onVoxOpen, nor lifts its hold without
    // onRoute. onVoxClose has none: a VOX burst whose close went nowhere would stay on air until the dispatcher's cap.
    private val detect: (pcm: ShortArray, hold: Int) -> Boolean = { _, _ -> false },
    private val onVoxOpen: ((burst: Int) -> Unit)? = null,
    private val onVoxClose: (burst: Int) -> Unit,
    private val onRoute: (input: Port?, hold: Int) -> Unit = { _, _ -> },
) {
    private val main = Handler(Looper.getMainLooper())
    private val generations = AtomicInteger() // every run's holds, in one count
    private val voxIds = AtomicInteger(IDLE_TAG) // every run's VOX bursts: a number is never used twice

    /**
     * One capture from start to stop, with its own loop, record and watchers. A stopped run's thread can still be
     * finishing a read, and it never touches the next run's record.
     */
    private inner class Run {
        val loop = CaptureLoop(onFrame, onFault, onSilenced, detect, generations, voxIds, onVoxOpen, onVoxClose)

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
            onRoute(r.routedPort(), hold)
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

    /** The audio thread: the live record's routed input, as [onRoute] reports it; null when none is known. */
    fun routedInput(): Port? = run?.record?.routedPort()

    /**
     * The audio thread: whether the live record's frames carry [burst]. Only that record's own capture thread tags it
     * with a VOX number, so an open a stopped run posted, or one whose number an arm's retag dropped, answers false.
     */
    fun tagged(burst: Int): Boolean = run?.loop?.burst == burst

    /** The audio thread ended VOX's burst [burst]: the live record's later frames reach the detector alone. */
    fun untag(burst: Int) {
        run?.loop?.untag(burst)
    }

    /**
     * Starts capture tagged with [burst], a press's. Only a press's running record is retagged
     * ([CaptureLoop.pressRetag]); any other, VOX's armed one or one in a VOX burst, is stopped first, so a press never
     * runs on a record that listened before it.
     */
    fun start(burst: Int) {
        run?.loop?.let {
            if (it.running.get()) {
                if (it.pressRetag(burst)) return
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
     * VOX (VOICE-ROADMAP §1.3): keeps a record open under [IDLE_TAG], its frames withheld until the owner checked the
     * input the record reports ([onRoute]) and lifted the hold this returns ([releaseHold]), then heard by the
     * detector. Once [onVoxOpen] is wired, VOX's onset hands frames over: the two that open the gate and each later one
     * it stays open for go to [onFrame] as well, under the number of the VOX burst the onset begins ([CaptureLoop]). A
     * running record is retagged and reported again; otherwise one opens on the capture thread, so the audio thread
     * never waits for its build.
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

    private fun AudioRecord.routedPort(): Port? = routedDevice?.let { Port(it.type, it.id, it.address) }

    private fun bufferBytes(): Int =
        AudioRecord
            .getMinBufferSize(SAMPLE_RATE_HZ, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(FRAME_SAMPLES * Short.SIZE_BYTES * 8)
}
