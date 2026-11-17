package fi.opendefence.atak.voice.audio.service

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER
import android.media.AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import fi.opendefence.atak.voice.audio.BuildConfig
import fi.opendefence.atak.voice.audio.R
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.capture.AudioCapture
import fi.opendefence.atak.voice.audio.codec.MediaCodecOpusDecoder
import fi.opendefence.atak.voice.audio.codec.MediaCodecOpusEncoder
import fi.opendefence.atak.voice.audio.devices.DEVICES
import fi.opendefence.atak.voice.audio.focus.AudioControllerImpl
import fi.opendefence.atak.voice.audio.focus.WARM_WINDOW_MS
import fi.opendefence.atak.voice.audio.gatt.BitmaskGattPttReader
import fi.opendefence.atak.voice.audio.gatt.BlePttScanner
import fi.opendefence.atak.voice.audio.headset.HeadsetTalk
import fi.opendefence.atak.voice.audio.ipc.ARM_ACTION
import fi.opendefence.atak.voice.audio.ipc.ARM_TOKEN
import fi.opendefence.atak.voice.audio.ipc.GatedStub
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_BLUETOOTH_OFF
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_MIC_PERMISSION
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PRIMING
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TALKING
import fi.opendefence.atak.voice.audio.ipc.plantIntent
import fi.opendefence.atak.voice.audio.playback.AudioPlayback
import fi.opendefence.atak.voice.audio.playback.PcmTrack
import fi.opendefence.atak.voice.audio.playback.Playout
import fi.opendefence.atak.voice.audio.playback.TrackSink
import fi.opendefence.atak.voice.audio.playback.isFast
import fi.opendefence.atak.voice.audio.route.AudioRouter
import fi.opendefence.atak.voice.audio.route.BtAudioPolicy
import fi.opendefence.atak.voice.audio.route.Port
import fi.opendefence.atak.voice.audio.route.RouteSnapshot
import fi.opendefence.atak.voice.audio.route.SCO_COOLDOWN_MS
import fi.opendefence.atak.voice.audio.route.ScoLink
import fi.opendefence.atak.voice.audio.tx.INPUT_VOX
import fi.opendefence.atak.voice.audio.tx.PttDispatcher
import fi.opendefence.atak.voice.audio.tx.TptToneGenerator
import fi.opendefence.atak.voice.audio.tx.TxController
import fi.opendefence.atak.voice.audio.volume.VolumeKeySession
import fi.opendefence.atak.voice.audio.vox.Vox
import fi.opendefence.atak.voice.audio.vox.VoxDetector
import fi.opendefence.atak.voice.audio.vox.VoxNotice
import fi.opendefence.atak.voice.audio.vox.VoxPauseMark
import fi.opendefence.atak.voice.audio.vox.VoxState
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val CHANNEL_ID = "odvoice"
private const val NOTIFICATION_ID = 1
private const val AUDIT_MARK_FILE = "audit-mark"
private const val VOX_PAUSE_FILE = "vox-pause"

/** How long onDestroy waits for odvoice-audio's teardown: well inside the platform's service timeout. */
private const val TEARDOWN_WAIT_MS = 1_000L

/**
 * VOX's lock (D2, plan P17), from KeyguardManager's two reads: a headset is trusted only once listed at an evaluation
 * this calls unlocked, so the lock that counts is the one that guards ATAK. Unlocked needs both reads, and a missing
 * one (null: no KeyguardManager) is locked. [keyguardLocked] is the lock screen, one for the whole device: with ATAK in
 * a work profile that has its own challenge, unlocking the personal side lowers it while ATAK stays locked, and a
 * headset connected then would be trusted. [deviceLocked] is the lock of the user this process runs as, ATAK's, its own
 * challenge included; alone, it reads a lock screen that Smart Lock keeps unlocked, or one with no PIN, as unlocked.
 * VOX opens nothing on a USB headset while this says locked.
 */
internal fun voxLocked(
    keyguardLocked: Boolean?,
    deviceLocked: Boolean?,
): Boolean = keyguardLocked != false || deviceLocked != false

/**
 * Composition root B (plan §2.2, §11.2): the voice service in the plugin APK's own process. Exported, so that
 * ATAK's UID can bind it, and gated by signer in [GatedStub]; bound by ATAK and armed by its start, with the
 * microphone and connected-device foreground-service types and one notification channel. It builds the audio pieces and the BLE PTT scanner and
 * readers for the device families in [DEVICES], which it names none of, wires them on their threads (plan §11.3)
 * and hands the binder's rules to [Plant]. [BtAudioPolicy] hands it the adapter's state for the scanner and reader:
 * Bluetooth off drops the reader's GATT client and the scan without any callback to them. Without BLUETOOTH_CONNECT
 * that broadcast never arrives, and the reader's retries poll the adapter instead.
 *
 * Threads: odvoice-audio (a single-thread scheduler) owns transmit, the dispatcher, the router, the SCO link, audio
 * focus, the PTT scanner and reader; odvoice-play (a HandlerThread) owns playback's decoders and the track's life;
 * odvoice-out, from the first track open to the attach's teardown, writes the mix into the track (Playout); binder
 * threads only check and post. odvoice-audio, odvoice-play, odvoice-out and the capture thread run at
 * THREAD_PRIORITY_URGENT_AUDIO, as WebRTC's and Humla's audio threads do, so each blocks between turns, on its delay
 * queue, its Looper, its read or its write: a turn waits only with a bound, and nothing re-posts itself without a
 * delay. The speakers' queues, the tone and the jitter cushion are the one state two threads write, odvoice-play and
 * odvoice-out, under one short lock (AudioPlayback).
 *
 * Binds: only the plugin's one intent, [plantIntent], gets the binder, and only its unbind ends the attach. The
 * platform calls onBind and onUnbind once per filter-equal bind intent, not once per service, so any app could
 * otherwise end ATAK's attach by binding with another intent and unbinding. onUnbind answers true for the plugin's
 * intent: the platform then calls onRebind on its next bind, which re-arms the onUnbind of the bind after it.
 * Answering false would deliver that intent's onUnbind only once per service instance, so while any other bind
 * (of any intent) kept the service alive, every later unload of the plugin would leave its attach in place.
 *
 * Starts: ATAK arms the service with a start that carries the attach's token, while ATAK is in front (Plant): a
 * microphone foreground service needs the while-in-use grant, which that start carries and a bind from ATAK does not
 * (Android 14 QPR3 and later, at this APK's target SDK). The first startForeground of the platform's record of the
 * service keeps that grant only while the record is at most 10 s old; a refused arm is undone with stopSelf(startId),
 * and the plugin binds anew for a new record (PlantClient). No start asks to be restarted. Any other start is foreign:
 * it logs AUDIT `foreign_start_ignored` (rate-limited across processes) and is undone with stopSelf(startId). A
 * foreign startService leaves a bound client untouched. A foreign startForegroundService does not, whenever the
 * service is not in the foreground already (N19, confirmed from the AOSP source; no workaround in code): with no
 * client bound, stopSelf brings the service down while the platform still waits for startForeground, which crashes
 * the APK process at once; while bound but not in the foreground (before ATAK's arm, or after a refused one), the
 * platform's foreground timeout ANR-kills the process. Once armed, such a start is harmless.
 */
class VoiceService : Service() {
    private lateinit var audio: ScheduledThreadPoolExecutor
    private lateinit var playThread: HandlerThread
    private lateinit var playHandler: Handler
    private lateinit var scoLink: ScoLink
    private lateinit var router: AudioRouter
    private lateinit var policy: BtAudioPolicy
    private lateinit var controller: AudioControllerImpl
    private lateinit var capture: AudioCapture
    private lateinit var track: PcmTrack
    private lateinit var sink: TrackSink
    private lateinit var playback: AudioPlayback
    private lateinit var playout: Playout
    private lateinit var playbackSco: PlaybackSco
    private lateinit var tx: TxController
    private lateinit var vox: Vox
    private val detector = VoxDetector()
    private lateinit var dispatcher: PttDispatcher
    private lateinit var volumeKey: VolumeKeySession
    private lateinit var headsetTalk: HeadsetTalk
    private lateinit var scanner: BlePttScanner
    private lateinit var gate: CallerGate
    private lateinit var plant: Plant
    private lateinit var binder: IBinder

    @Volatile private var capturing = false // from a capture's start to its stop; read on the writer's thread

    private var voxState = VoxState.OFF // odvoice-audio's: VOX's last report, whose notice the notification shows

    override fun onCreate() {
        super.onCreate()
        initAudit(this)
        val notifications = checkNotNull(getSystemService(NotificationManager::class.java))
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.voice_channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        val urgent = { name: String ->
            ThreadFactory { task ->
                Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                    task.run()
                }, name)
            }
        }
        // After shutdown, work is discarded rather than refused: a late platform callback (focus, devices, SCO) that
        // posts here must not throw on the platform's thread.
        audio =
            AudioExecutor(urgent("odvoice-audio")).apply {
                executeExistingDelayedTasksAfterShutdownPolicy = false // no timer outlives onDestroy
                removeOnCancelPolicy = true
            }
        playThread = HandlerThread("odvoice-play", Process.THREAD_PRIORITY_URGENT_AUDIO).apply { start() }
        playHandler = Handler(playThread.looper)
        val playSchedule = { delayMs: Long, task: Runnable ->
            playHandler.postDelayed(task, delayMs)
            val cancel: () -> Unit = { playHandler.removeCallbacks(task) }
            cancel
        }

        scoLink = ScoLink.create(this, audio)
        router =
            AudioRouter.create(
                context = this,
                audio = audio,
                txActive = { tx.state != TxController.State.IDLE },
                onRoute = { device ->
                    controller.onOutput(device?.type)
                    onPlay { sink.onRoute(device?.type) }
                },
                onDevices = { vox.devicesChanged() },
            )
        // The adapter's state, from the policy's receiver, for the PTT scanner and reader: Plant exists before
        // policy.start() runs below.
        policy = BtAudioPolicy.create(this, SystemClock::elapsedRealtime) { on -> plant.bluetooth(on) }
        val needsSco = policy::needsSco
        // Playback is the fast track, and the call mode stays off (D51): the speaker, wired and USB without SCO.
        val fastRoute = { scoLink.holdersCount() == 0 && isFast(router.preferredDevice()?.type) }
        // The fast track plays at the media volume (PcmTrack), the call track at the voice-call one.
        val voiceStream = { if (fastRoute()) AudioManager.STREAM_MUSIC else AudioManager.STREAM_VOICE_CALL }
        controller =
            AudioControllerImpl.create(
                context = this,
                scheduler = audio,
                // A voice-communication stream plays on the earpiece unless the speaker is selected for it.
                useSpeaker = { scoLink.holdersCount() == 0 && router.preferredDevice()?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER },
                onSuspend = {
                    // Focus lost during transmit (a call): the link is the platform's now, and the burst ends.
                    scoLink.handleSystemSuspend()
                    tx.abort(withTone = true)
                },
                onFocusLost = { onPlay { sink.onFocusLost() } },
                onGiveBack = { onPlay { sink.onFocusReturned() } },
                coolDownMs = { if (needsSco()) SCO_COOLDOWN_MS else WARM_WINDOW_MS },
                voiceStream = voiceStream,
                output = { router.preferredDevice()?.type },
                fastRoute = fastRoute,
            )
        capture =
            AudioCapture(
                context = this,
                onFrame = { burst, pcm -> onAudio { tx.onPcm(burst, pcm) } },
                onFault = { code ->
                    onAudio {
                        if (!vox.onFault()) {
                            plant.fault(code)
                            tx.abort(withTone = true)
                        } else if (code == FAULT_MIC_PERMISSION) {
                            plant.fault(code) // VOX's idle record: no burst to end
                        }
                    }
                },
                onSilenced = { burst, silenced -> onAudio { tx.onCaptureSilenced(burst, silenced) } },
                detect = detector::onFrame,
                onVoxOpen = { burst -> onAudio { vox.onOpen(burst) } },
                onVoxClose = { burst -> onAudio { vox.onClose(burst) } },
                onRoute = { input, hold -> onAudio { vox.onRoute(input, hold) } },
            )
        track = PcmTrack(captureSession = { capture.sessionId }, preferred = { router.preferredDevice() })
        playbackSco = PlaybackSco(scoLink) { up -> onPlay { if (up) sink.onScoUp() else sink.onScoDown() } }
        sink =
            TrackSink(
                schedule = playSchedule,
                focus = { on ->
                    onAudio {
                        if (on) {
                            // The controller's share of a burst's start (focus, the mode, the volume floor), timed.
                            val asked = System.nanoTime()
                            val granted = controller.enterRx()
                            Timing.event("rx.enter dur=%d granted=%d", System.nanoTime() - asked, if (granted) 1 else 0)
                            onPlay { sink.onFocus(granted) }
                        } else {
                            controller.exitRx()
                        }
                    }
                },
                drop = { onAudio { if (controller.dropRx()) prewarm() } },
                needsSco = needsSco,
                sco = { on -> onAudio { playbackSco.request(on) } },
                prepare = { track.prepare() },
                open = { overSco, pad ->
                    playout.detach() // the writer lets go of any track before PcmTrack releases it
                    track.open(overSco)?.let { playout.attach(it, pad, overSco) } ?: 0
                },
                close = {
                    playout.detach()
                    track.close()
                },
                queued = { playback.queued() },
                discard = { playback.discard() },
                routedType = { track.routedType() },
                fast = { track.fast },
                retarget = { track.retarget() },
                // A fast track plays nothing while transmitting (half-duplex): no canceller needs it in the capture's session.
                joined = { track.fast || track.joined() },
                reply = { onAudio { controller.prepareReply() } },
            )
        playback =
            AudioPlayback(
                newDecoder = { MediaCodecOpusDecoder() },
                now = SystemClock::elapsedRealtime,
                schedule = playSchedule,
                trackOpen = { sink.playing },
                demand = { sink.demand() },
                halfDuplex = { capturing && track.fast }, // off the call path's echo canceller (D42)
                drained = detector::drained,
            )
        playout =
            Playout(
                threads = urgent("odvoice-out"),
                pull = playback::pull,
                toneWritten = playback::toneWritten,
                idle = { n -> onPlay { sink.onIdle(n) } },
                ended = { n -> onPlay { sink.onEnded(n) } },
                failed = { n -> onPlay { sink.onWriteFailed(n) } },
            )
        tx =
            TxController(
                scoLink = scoLink,
                scheduler = audio,
                audio = controller,
                needsSco = needsSco,
                capture = { burst ->
                    capturing = burst != null // ahead of the record's start; a burst's only, never VOX's armed record
                    vox.capture(burst)
                },
                tone = { tone, id ->
                    // On odvoice-out once the write with the tone's last sample returned, or odvoice-play when the
                    // sink dropped it: whether it went into a playing track, and what that track held then.
                    playback.tone(TptToneGenerator.generate(tone)) { played, queuedMs ->
                        onAudio { tx.onToneDone(id, queuedMs, played) }
                    }
                },
                newEncoder = { MediaCodecOpusEncoder() },
                emit = { opus, last -> plant.onTx(opus, last) },
                onPtt = { state ->
                    if (state == PTT_IDLE) router.flushPendingRouteChange()
                    if (state == PTT_TALKING) onPlay { sink.onCapture() }
                    plant.onPtt(state)
                },
                keyUp = { plant.onPtt(PTT_PRIMING) },
                ensureForeground = { plant.pressedUnarmed() },
                screenOn = { getSystemService(PowerManager::class.java)?.isInteractive == true },
                prewarm = ::prewarm,
            )
        vox =
            Vox(
                audio = audio,
                scoLink = scoLink,
                mark = VoxPauseMark(File(noBackupFilesDir, VOX_PAUSE_FILE)),
                devices = ::voxDevices,
                armed = { tx.foreground },
                canTalk = { tx.canTalk },
                transmitting = { tx.state != TxController.State.IDLE },
                locked = {
                    val keyguard = getSystemService(KeyguardManager::class.java)
                    voxLocked(keyguard?.isKeyguardLocked, keyguard?.isDeviceLocked)
                },
                arm = capture::arm,
                start = capture::start,
                stop = {
                    capture.stop()
                    detector.summary()
                },
                releaseHold = capture::releaseHold,
                holdMode = controller::holdMode,
                report = { state ->
                    plant.vox(state.code)
                    showVox(state)
                },
                lockedConnect = { voxLockedConnects.hit()?.let { auditMark.write("vox_locked_connect", it) } },
                lockedUsbOpen = { voxLockedUsbOpens.hit()?.let { auditMark.write("vox_locked_usb", it) } },
                switched = voxSwitches::switched,
                lifted = voxLifts::lifted,
                press = { burst -> dispatcher.down(INPUT_VOX, burst) },
                release = { dispatcher.up(INPUT_VOX) },
                forget = { dispatcher.forgetVox() },
                untag = capture::untag,
                tagged = capture::tagged,
                routed = capture::routedInput,
                onAir = detector::onAir,
                refusedLockedUsb = detector::refusedLockedUsb,
            )
        dispatcher = PttDispatcher(audio, tx::start, tx::stop, tx::warn) { tx.abort(withTone = true) }
        volumeKey =
            VolumeKeySession.create(
                context = this,
                audio = audio,
                armed = { tx.foreground },
                key = { down -> plant.volume(down) },
                // Lowering the call or media stream never changes Do Not Disturb, the one cause of its SecurityException.
                lower = { getSystemService(AudioManager::class.java)?.adjustStreamVolume(voiceStream(), AudioManager.ADJUST_LOWER, 0) },
                foreign = volumeKeyForeign::rejected,
            )
        headsetTalk = HeadsetTalk.create(this, audio, armed = { tx.foreground }, key = { down -> plant.headset(down) })
        gate = CallerGate.create(this, CallerGate.pins(BuildConfig.ATAK_SIGNERS), BuildConfig.ATAK_PACKAGES, rejections)
        val bluetoothOff = { plant.fault(FAULT_BLUETOOTH_OFF) }
        scanner = BlePttScanner(this, DEVICES, audio, { name, address -> plant.pttFound(name, address) }, bluetoothOff)
        plant =
            Plant(
                audio = audio,
                tx = tx,
                vox = vox,
                volumeKey = volumeKey,
                headsetTalk = headsetTalk,
                voxSensitivity = { position ->
                    if (detector.sensitivity(position)) {
                        voxSensitivities.hit()?.let { auditMark.write("vox_sensitivity position=$position", it) }
                    }
                },
                dispatcher = dispatcher,
                playback = { session, opus, last -> playback.play(session, opus, last) },
                gate = gate,
                hasMicPermission = { checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
                startForeground = ::startForegroundTypes,
                stopForeground = { stopForeground(STOP_FOREGROUND_REMOVE) },
                stopSelf = { startId -> stopSelf(startId) },
                foreignStart = { foreignStarts.hit()?.let { auditMark.write("foreign_start_ignored", it) } },
                linkToDeath = ::linkToDeath,
                alive = { it.asBinder().isBinderAlive },
                releaseAudio = ::releaseAudio,
                scan = { on -> if (on) scanner.start() else scanner.stop() },
                openPtt = { address, id ->
                    BitmaskGattPttReader(
                        context = this,
                        configs = DEVICES,
                        address = address,
                        scheduler = audio,
                        onPtt = { down -> plant.gatt(id, down) },
                        onLink = { connected -> plant.gattLink(id, connected) },
                        onBluetoothOff = bluetoothOff,
                    ).apply { open() }
                },
                now = SystemClock::elapsedRealtime,
                keyUp = { onPlay { sink.keyUp() } },
            )
        binder = PlantBinder(gate, plant)
        voxPauseHook = { onAudio { vox.pauseByUser() } }
        onAudio {
            policy.start()
            router.start()
        }
        if (Timing.on) {
            // Once per service instance: the native sample rate and buffer size (frames) of the low-latency output.
            val am = getSystemService(AudioManager::class.java)
            val prop = { key: String -> am?.getProperty(key)?.toLongOrNull() ?: -1L }
            Timing.event("svc.audio rate=%d fpb=%d", prop(PROPERTY_OUTPUT_SAMPLE_RATE), prop(PROPERTY_OUTPUT_FRAMES_PER_BUFFER))
        }
    }

    /** The plugin's one bind intent, so that every holder of the binder shares one bind record. */
    private fun isPlant(intent: Intent) = intent.filterEquals(plantIntent(packageName))

    /** Only the plugin's intent gets the binder; the gate then decides who may use it. */
    override fun onBind(intent: Intent): IBinder? = if (isPlant(intent)) binder else null

    /**
     * Every client of the plugin's intent is gone (plan §11.5 f): the attach in force now ends, so transmit stops and
     * the service leaves the foreground; an attach admitted after this read survives. An unbind of any other intent
     * ends nothing. True for the plugin's intent, so that the next bind of it re-arms this call (see the class).
     */
    override fun onUnbind(intent: Intent): Boolean {
        if (!isPlant(intent)) return false
        val generation = gate.generation
        onAudio { plant.unbound(generation) }
        return true
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        plant.start(armToken(intent), startId)
        return START_NOT_STICKY
    }

    /** The token an arm start carries; null for any other start, and for extras that do not even unparcel. */
    private fun armToken(intent: Intent?): ByteArray? =
        try {
            intent?.takeIf { it.action == ARM_ACTION }?.getByteArrayExtra(ARM_TOKEN)
        } catch (e: RuntimeException) {
            null
        }

    override fun onDestroy() {
        voxPauseHook = null
        val teardown =
            audio.submit {
                // Each step on its own: one that throws must not leave the receivers registered or the track open.
                teardownStep("unbind") { plant.unbound(gate.generation) }
                teardownStep("vox") { vox.shutdown() } // ahead of the link's teardown, which is then no pause
                teardownStep("scan") { scanner.stop() }
                teardownStep("capture") { capture.stop() }
                teardownStep("router") { router.stop() }
                teardownStep("policy") { policy.stop() }
                teardownStep("sco") { scoLink.forceStop() }
                teardownStep("audio") { releaseAudio() }
                onPlay {
                    track.close()
                    playThread.quitSafely()
                }
            }
        // The teardown unregisters the router's and the policy's receivers, which odvoice-audio registered, and the
        // platform reports any receiver still registered when onDestroy returns as leaked. So onDestroy waits for the
        // teardown itself, with a bound, and only then shuts the executor down: on Android a shutdown can drop a task
        // still queued, and the teardown is often queued behind the attach's end that onUnbind posted just before.
        awaitTeardown(teardown)
        audio.shutdown() // takes nothing more; a teardown past the bound and still queued is dropped
        super.onDestroy()
    }

    private fun awaitTeardown(teardown: Future<*>) {
        val started = SystemClock.elapsedRealtime()
        try {
            teardown.get(TEARDOWN_WAIT_MS, TimeUnit.MILLISECONDS)
            Log.i(TAG, "service teardown done in ${SystemClock.elapsedRealtime() - started} ms")
        } catch (_: TimeoutException) {
            Log.w(TAG, "service teardown not done in $TEARDOWN_WAIT_MS ms")
        } catch (_: ExecutionException) {
            // The executor has logged it.
        } catch (_: InterruptedException) {
            Log.w(TAG, "service teardown wait interrupted")
            Thread.currentThread().interrupt()
        }
    }

    /** On odvoice-audio, at an attach's end and in onDestroy: focus, playback's SCO hold, its audio and track go. */
    private fun releaseAudio() {
        controller.returnToIdle()
        playbackSco.request(false) // with transmit's abort, every SCO holder lets go at once
        playback.clear()
        onPlay {
            sink.teardown() // behind the clear, so no queued audio reopens the track
            playout.end()
        }
    }

    /**
     * On odvoice-audio: the microphone type, plus connected-device when BLUETOOTH_CONNECT is granted (plan §11.4),
     * which keeps the BLE PTT link while ATAK is in the background; without the grant API 34 refuses that type.
     * True once in the foreground. Both refusals mean the APK may not start a microphone foreground service now:
     * ForegroundServiceStartNotAllowed from the background-start rules, SecurityException from the while-in-use
     * rules (API 34+), which grant the microphone only to ATAK's arm start, and to the record's first
     * startForeground only within 10 s of the record's creation. Plant checks the grant again to tell the two faults
     * apart.
     */
    private fun startForegroundTypes(): Boolean =
        try {
            val bluetooth = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            val types =
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    (if (bluetooth) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0)
            startForeground(NOTIFICATION_ID, notification(voxState.notice), types)
            true
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.w(TAG, "the microphone foreground service may not start now: ${e.javaClass.simpleName}")
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "the microphone foreground service may not start now: ${e.javaClass.simpleName}")
            false
        }

    /** The notification for VOX's [notice]: Pause, its one action, only while VOX is on (see [VoxNotice]). */
    private fun notification(notice: VoxNotice): Notification {
        val title =
            when (notice) {
                VoxNotice.ON -> R.string.vox_notification_on
                VoxNotice.PAUSED -> R.string.vox_notification_paused
                VoxNotice.NONE -> R.string.voice_notification_title
            }
        val builder =
            Notification
                .Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(getString(title))
                .setOngoing(true)
        if (notice == VoxNotice.ON) {
            val pause = Intent(ACTION_VOX_PAUSE).setClass(this, VoxPauseReceiver::class.java)
            val pending = PendingIntent.getBroadcast(this, 0, pause, PendingIntent.FLAG_IMMUTABLE)
            val icon = Icon.createWithResource(this, android.R.drawable.ic_media_pause)
            builder.addAction(Notification.Action.Builder(icon, getString(R.string.vox_pause), pending).build())
        }
        return builder.build()
    }

    /**
     * On odvoice-audio: the foreground notification follows VOX's reports as [VoxState.reposts] says, so VOX's bursts
     * cost no NotificationManager call, and only in the foreground, so none outlives it; each start into the foreground
     * posts the last report's.
     */
    private fun showVox(state: VoxState) {
        val post = state.reposts(voxState)
        voxState = state
        if (!post || !tx.foreground) return
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(state.notice))
    }

    /** The listener's death reaches [onDeath] on a binder thread; null when it is dead already. */
    private fun linkToDeath(
        l: IVoiceListener,
        onDeath: () -> Unit,
    ): (() -> Unit)? {
        val remote = l.asBinder()
        val recipient =
            object : IBinder.DeathRecipient {
                override fun binderDied() = onDeath()
            }
        return try {
            remote.linkToDeath(recipient, 0)
            val unlink: () -> Unit = { remote.unlinkToDeath(recipient, 0) }
            unlink
        } catch (_: RemoteException) {
            null
        }
    }

    private fun onAudio(task: () -> Unit) = audio.execute { task() } // discarded once shut down

    /**
     * On odvoice-audio, VOX's headset check reads the inputs, the router's output and the class of the SCO device
     * ScoLink would pin. No communication device: another app's pending selection can hold that call up for seconds.
     */
    private fun voxDevices(): RouteSnapshot {
        val am = checkNotNull(getSystemService(AudioManager::class.java))
        val port = { d: AudioDeviceInfo -> Port(d.type, d.id, d.address) }
        val sco = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        return RouteSnapshot(
            inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS).map(port),
            output = router.preferredDevice()?.let(port),
            scoClass = sco?.let { policy.classOf(it.address) },
            routed = null,
        )
    }

    /** On the audio thread, in a cool-down: its warm track opens, ahead of a reply. */
    private fun prewarm() {
        controller.routeForWarmTrack() // ahead of the open, as for a cold burst's track
        onPlay { sink.prewarm() }
    }

    private fun onPlay(task: () -> Unit) {
        playHandler.post { task() } // false once the thread quit
    }

    private companion object {
        // The AUDIT rate limits outlive each service instance: any app can recreate the service by binding
        // and unbinding, and limiters built with the instance would start clean each time. They outlive the process
        // through the mark in noBackupFilesDir: on API 31 to 33 any app with KILL_BACKGROUND_PROCESSES may kill the
        // cached process, and limiters in memory only would start clean at each cold start (plan §11.6, AuditMark).
        lateinit var auditMark: AuditMark
        lateinit var rejections: RejectionLog
        lateinit var foreignStarts: AuditLimiter
        lateinit var voxLockedConnects: AuditLimiter
        lateinit var voxLockedUsbOpens: AuditLimiter
        lateinit var voxSwitches: VoxSwitchLog
        lateinit var voxSensitivities: AuditLimiter
        lateinit var voxLifts: VoxLiftLog
        lateinit var volumeKeyForeign: RejectionLog

        /** Main thread, from onCreate: the process's first service instance builds the limits, later ones keep them. */
        fun initAudit(context: Context) {
            if (::auditMark.isInitialized) return
            val now = SystemClock::elapsedRealtime
            auditMark = AuditMark(File(context.noBackupFilesDir, AUDIT_MARK_FILE), now)
            rejections = RejectionLog(now, auditMark.primedAt, auditMark::write)
            foreignStarts = AuditLimiter(now, auditMark.primedAt)
            voxLockedConnects = AuditLimiter(now, auditMark.primedAt)
            voxLockedUsbOpens = AuditLimiter(now, auditMark.primedAt)
            voxSwitches = VoxSwitchLog(now, auditMark.primedAt, auditMark::write)
            voxSensitivities = AuditLimiter(now, auditMark.primedAt)
            voxLifts = VoxLiftLog(now, auditMark.primedAt, auditMark::write)
            volumeKeyForeign = RejectionLog(now, auditMark.primedAt, auditMark::write, "volume_key_foreign")
        }
    }

    /**
     * The binder: the gate in front, every call handed to the plant. Internal, with its plant, for the in-process
     * instrumented tests, which act as a BLE reader of the selected device ([Plant.gatt]); no caller gets this
     * object through the binder (GatedStub).
     */
    internal class PlantBinder(
        gate: CallerGate,
        internal val plant: Plant,
    ) : GatedStub(gate) {
        override fun attached(
            l: IVoiceListener?,
            generation: Int,
        ): ByteArray? = plant.attach(l, generation)

        override fun setCanTalk(canTalk: Boolean) = plant.setCanTalk(canTalk)

        override fun setTones(on: Boolean) = plant.setTones(on)

        override fun pttDown(inputId: String?) = plant.pttDown(inputId)

        override fun pttUp(inputId: String?) = plant.pttUp(inputId)

        override fun play(
            session: Int,
            opus: ByteArray?,
            last: Boolean,
        ) = plant.play(session, opus, last)

        override fun prepare() = plant.prepare()

        override fun scanPtt(on: Boolean) = plant.scanPtt(on)

        override fun selectPtt(address: String?) = plant.selectPtt(address)

        override fun setVox(on: Boolean) = plant.setVox(on)

        override fun setVoxSensitivity(position: Int) = plant.setVoxSensitivity(position)

        override fun setVolumeKey(on: Boolean) = plant.setVolumeKey(on)

        override fun setHeadsetTalk(on: Boolean) = plant.setHeadsetTalk(on)
    }
}

/** On odvoice-audio, in onDestroy: one teardown step, whose failure is logged and does not skip the steps after it. */
private inline fun teardownStep(
    name: String,
    step: () -> Unit,
) {
    try {
        step()
    } catch (e: RuntimeException) {
        Log.e(TAG, "teardown step $name failed: ${failureTrace(e)}")
    }
}

/**
 * odvoice-audio's executor. A task given to execute() runs inside a future, which keeps whatever it throws to itself;
 * nothing here reads those futures, so this logs the failure instead of losing it. A periodic task is done only when
 * it failed or was cancelled.
 */
private class AudioExecutor(
    factory: ThreadFactory,
) : ScheduledThreadPoolExecutor(1, factory, ThreadPoolExecutor.DiscardPolicy()) {
    override fun afterExecute(
        r: Runnable?,
        t: Throwable?,
    ) {
        super.afterExecute(r, t)
        val failure = t ?: (r as? Future<*>)?.takeIf { it.isDone }?.let(::failureOf)
        if (failure != null) Log.e(TAG, "audio task failed: ${failureTrace(failure)}")
    }

    private fun failureOf(done: Future<*>): Throwable? =
        try {
            done.get()
            null
        } catch (e: ExecutionException) {
            e.cause
        } catch (_: CancellationException) {
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
}

/** The failure's types and frames only: a message can carry a device address, which the log never shows. */
private fun failureTrace(failure: Throwable): String =
    generateSequence(failure) { it.cause }.take(3).joinToString(" caused by ") { e ->
        e.javaClass.name + e.stackTrace.take(6).joinToString("") { "\n  at $it" }
    }
