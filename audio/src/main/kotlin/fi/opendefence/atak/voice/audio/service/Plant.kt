package fi.opendefence.atak.voice.audio.service

import android.os.DeadObjectException
import android.os.RemoteException
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.WarnLimiter
import fi.opendefence.atak.voice.audio.gatt.PttReader
import fi.opendefence.atak.voice.audio.headset.HeadsetTalk
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_ARM_REFUSED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_MIC_PERMISSION
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_NOT_FOREGROUND
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_KEY
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_SCREEN
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.MAX_OPUS_BYTES
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.PREPARE_GAP_MS
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_MAX
import fi.opendefence.atak.voice.audio.tx.INPUT_GATT
import fi.opendefence.atak.voice.audio.tx.INPUT_HEADSET
import fi.opendefence.atak.voice.audio.tx.INPUT_VOLUME
import fi.opendefence.atak.voice.audio.tx.PttDispatcher
import fi.opendefence.atak.voice.audio.tx.TxController
import fi.opendefence.atak.voice.audio.volume.VolumeKeySession
import fi.opendefence.atak.voice.audio.vox.Vox
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executor

/** An arm token's length: 128 random bits, new for every attach. */
private const val ARM_TOKEN_BYTES = 16

/** A Bluetooth address as the platform writes it, the only form selectPtt accepts. */
private val BT_ADDRESS = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")

/**
 * The binder's side of root B (plan §2.4, §11.3, §11.5 a and f), apart from the platform: VoiceService gives it
 * the platform calls as functions, so the JVM tests reach every rule here.
 *
 * Binder threads: [attach], [setCanTalk], [setTones], [pttDown], [pttUp], [play], [prepare], [scanPtt], [selectPtt],
 * [setVox], [setVoxSensitivity], [setVolumeKey] and [setHeadsetTalk] check their arguments, post to the audio thread
 * ([audio], odvoice-audio) and return; they never block. `pttDown`/`pttUp` take only INPUT_SCREEN and INPUT_KEY, so the
 * plugin can never release an input of the APK's own, and `play` drops a packet over MAX_OPUS_BYTES before it reaches
 * [playback]'s queue bound. `prepare` passes on ([keyUp]) at most one key-up per PREPARE_GAP_MS from all callers
 * together: CallerGate admits ATAK's UID, which every ATAK plugin shares. `selectPtt` takes only an address in the
 * platform's form, and `setVoxSensitivity` only a position from 0 to VOX_SENSITIVITY_MAX. Refusals log a rate-limited
 * WARNING that never echoes the caller's string. Every call but `attach`, `play` and `prepare` runs only while the
 * attach the gate admitted it under is still in force when its turn comes: a call that passed the gate just before a
 * death or unbind does nothing after the teardown.
 *
 * PTT devices (plan §11.2, P12): [scan] turns the scanner on or off, and found devices go to the plugin
 * ([pttFound]). [openPtt] opens a reader for exactly the selected address, under a new reader id; a new selection
 * closes the old reader first, and null selects none. The reader's edges and link changes ([gatt], [gattLink]) act
 * only while their reader id is still the open reader's, so an edge already queued by a closed reader does nothing,
 * even when the same address is selected again. They press and release the APK's own input, [INPUT_GATT], which the
 * binder can never release. A lost link and a new selection release a BLE hold, and only it; a re-attach and the
 * teardown release every input (PttDispatcher.releaseAll), and also stop the scan and close the reader, and the
 * plugin selects its device again after each attach. The adapter's state ([bluetooth]) goes to the open reader, and
 * Bluetooth off also ends the scan, so the next scan starts a new one: the platform drops an app's scan only when
 * Bluetooth goes fully off and keeps it in LE-only mode (BLE_ON), so BlePttScanner stops it itself.
 *
 * Audio thread: everything else. Each attach comes with the gate's generation; its death link and its unbind carry
 * it, so a death or unbind of an older attach does nothing (plan §11.3), and an attach whose generation is no longer
 * in force when its turn comes starts nothing. A death of the current attach, its unbind, or an attach without a
 * listener stops transmit at once (abort without the tone, every input released, a lock-out too), sets can-talk
 * false, gives the audio back ([releaseAudio]) and leaves the foreground. Every attach also starts from no transmit
 * and no held or locked-out input, even when no teardown came before it. A listener call that throws
 * DeadObjectException counts as a death only when [alive] says the listener's binder is dead: a full binder buffer
 * in a live ATAK throws it too, and drops only that call. Listener calls run inside TxController's methods, so such
 * a death is posted and torn down after the method returns, never in the middle of it.
 *
 * Foreground (plan §11.4): only an arm start puts the service there. [attach] returns a new random token for each
 * attach, over the gated binder, and the plugin starts the service with it while ATAK is in front ([start]), which
 * gives that start the while-in-use grant the microphone type needs. A start whose token is the attach in force's
 * arms: without RECORD_AUDIO it reports FAULT_MIC_PERMISSION, otherwise [startForeground] starts the microphone type
 * (VoiceService adds connected-device). A refusal undoes that start ([stopSelf]), then reports FAULT_ARM_REFUSED.
 * Android refuses a record's first startForeground once the record is over 10 s old (it then checks the APK's own
 * state), and the plugin binds anew for a new record (PlantClient): with the start undone first, that unbind ends
 * this instance unless something else holds it. Any other start is foreign: [foreignStart] logs it and [stopSelf]
 * undoes it. The foreground holds for the whole attach; the teardown leaves it and undoes the starts handled so far,
 * so a newer start still keeps the service started for its own turn. A press while not in the foreground
 * ([pressedUnarmed], from TxController) reports FAULT_NOT_FOREGROUND, or FAULT_MIC_PERMISSION without the grant; the
 * plugin arms again when ATAK is next in front.
 *
 * VOX ([vox]) hears every change of can-talk and of the arm, each token-matched start (ATAK in front: an unlocked
 * moment for its lock rule) and each attach, whose listener hears its state. A manual press, screen, key or BLE, lifts
 * a VOX pause once the dispatcher has the press, whatever comes of it; nothing else here lifts one. VOX's sensitivity
 * goes to its detector ([voxSensitivity]).
 *
 * The volume key session ([volumeKey], VOICE-ROADMAP M11) takes the plugin's setting from [setVolumeKey], hears each arm,
 * and is turned off at every attach's end, which releases its press. Its press and release ([volume]) are the APK's
 * own input, [INPUT_VOLUME], which the binder can never send, and its press lifts a VOX pause as any manual press.
 * The headset's talk button ([headsetTalk]) works the same way from [setHeadsetTalk], with its own input [INPUT_HEADSET].
 */
internal class Plant(
    private val audio: Executor,
    private val tx: TxController,
    private val vox: Vox,
    private val voxSensitivity: (position: Int) -> Unit,
    private val volumeKey: VolumeKeySession,
    private val headsetTalk: HeadsetTalk,
    private val dispatcher: PttDispatcher,
    private val playback: (session: Int, opus: ByteArray, last: Boolean) -> Unit,
    private val gate: CallerGate,
    private val hasMicPermission: () -> Boolean,
    private val startForeground: () -> Boolean,
    private val stopForeground: () -> Unit,
    private val stopSelf: (startId: Int) -> Unit,
    private val foreignStart: () -> Unit,
    private val linkToDeath: (IVoiceListener, onDeath: () -> Unit) -> (() -> Unit)?,
    private val alive: (IVoiceListener) -> Boolean,
    private val releaseAudio: () -> Unit,
    private val scan: (on: Boolean) -> Unit,
    private val openPtt: (address: String, reader: Int) -> PttReader,
    private val now: () -> Long,
    private val keyUp: () -> Unit,
) {
    private val inputWarning = WarnLimiter(now)
    private val addressWarning = WarnLimiter(now)
    private val playWarning = WarnLimiter(now)
    private val listenerWarning = WarnLimiter(now)
    private val sensitivityWarning = WarnLimiter(now)
    private val random = SecureRandom()

    @Volatile private var lastPrepare = -PREPARE_GAP_MS.toLong() // binder threads; a race lets one more through

    // The audio thread's own.
    private var listener: IVoiceListener? = null
    private var listenerGeneration = 0
    private var armToken: ByteArray? = null
    private var lastStart = 0
    private var unlink: (() -> Unit)? = null
    private var selected: String? = null
    private var reader: PttReader? = null
    private var lastReader = 0
    private var linked = false
    private var gattDown = false

    /** The open reader's id, 0 for none. Written on the audio thread; the instrumented tests act as this reader. */
    @Volatile
    internal var readerId = 0
        private set

    /**
     * Binder thread, right after the gate committed the attach as [generation]: the listener takes over from any
     * earlier one, and the new arm token is returned. An attach without a listener ends what was attached, and gets
     * no token: the old listener's death link carries the old generation and could no longer tear it down.
     */
    fun attach(
        l: IVoiceListener?,
        generation: Int,
    ): ByteArray? {
        if (l == null) {
            Log.w(TAG, "attach without a listener: refused")
            post { died(generation) }
            return null
        }
        val token = ByteArray(ARM_TOKEN_BYTES).also(random::nextBytes)
        post { attached(l, generation, token) }
        return token.copyOf()
    }

    /** Main thread: start [startId] of the service, with the arm token it carried (null for none); see the class. */
    fun start(
        token: ByteArray?,
        startId: Int,
    ) = post {
        lastStart = startId
        val expected = armToken
        if (expected == null || token == null || !MessageDigest.isEqual(expected, token)) {
            foreignStart()
            stopSelf(startId)
            return@post
        }
        if (!tx.foreground) arm(startId)
        vox.evaluate()
        volumeKey.evaluate()
        headsetTalk.evaluate()
    }

    fun setCanTalk(on: Boolean) =
        postAttached {
            tx.canTalk = on
            vox.evaluate()
        }

    fun setTones(on: Boolean) = postAttached { tx.tones = on }

    fun setVox(on: Boolean) = postAttached { vox.setSwitch(on) }

    fun setVoxSensitivity(position: Int) {
        if (position !in 0..VOX_SENSITIVITY_MAX) {
            sensitivityWarning.warn("VOX sensitivity refused: only 0 to $VOX_SENSITIVITY_MAX crosses the binder")
            return
        }
        postAttached { voxSensitivity(position) }
    }

    fun setVolumeKey(on: Boolean) = postAttached { volumeKey.setting(on) }

    fun setHeadsetTalk(on: Boolean) = postAttached { headsetTalk.setting(on) }

    fun pttDown(inputId: String?) {
        val id = binderInput(inputId) ?: return
        postAttached {
            dispatcher.down(id) // first: the press builds its own record, never riding an open VOX starts
            vox.pressed()
        }
    }

    fun pttUp(inputId: String?) {
        val id = binderInput(inputId) ?: return
        postAttached { dispatcher.up(id) }
    }

    /** One-way from the plugin. [playback] counts the packet against AudioPlayback's queue bound, on this thread. */
    fun play(
        session: Int,
        opus: ByteArray?,
        last: Boolean,
    ) {
        if (opus == null || opus.size > MAX_OPUS_BYTES) {
            playWarning.warn("voice packet over $MAX_OPUS_BYTES bytes: dropped")
            return
        }
        playback(session, opus, last)
    }

    /** One-way from the plugin: a speaker keyed up. The sink is one, so one key-up per [PREPARE_GAP_MS], whoever calls. */
    fun prepare() {
        val t = now()
        if (t - lastPrepare < PREPARE_GAP_MS) return
        lastPrepare = t
        keyUp()
    }

    fun scanPtt(on: Boolean) = postAttached { scan(on) }

    /** The device whose reader alone is opened; null for none. */
    fun selectPtt(address: String?) {
        if (address != null && !BT_ADDRESS.matches(address)) {
            addressWarning.warn("PTT device address refused")
            return
        }
        postAttached { select(address) }
    }

    /** Audio thread: volume up went down or up outside ATAK's window (VolumeKeySession). */
    fun volume(down: Boolean) {
        if (down) {
            dispatcher.down(INPUT_VOLUME)
            vox.pressed()
        } else {
            dispatcher.up(INPUT_VOLUME)
        }
    }

    /** Audio thread: a headset's talk button went down or up (HeadsetTalk). */
    fun headset(down: Boolean) {
        if (down) {
            dispatcher.down(INPUT_HEADSET)
            vox.pressed()
        } else {
            dispatcher.up(INPUT_HEADSET)
        }
    }

    /** Any thread: a PTT edge from the reader [reader], acted on only while it is the open one. */
    fun gatt(
        reader: Int,
        down: Boolean,
    ) = post {
        if (reader == 0 || reader != readerId) return@post
        gattDown = down
        if (down) {
            dispatcher.down(INPUT_GATT)
            vox.pressed()
        } else {
            dispatcher.up(INPUT_GATT)
        }
    }

    /** Any thread: the link of the reader [reader] went up or down, while it is the open one; a loss releases a BLE hold. */
    fun gattLink(
        reader: Int,
        connected: Boolean,
    ) = post {
        if (reader == 0 || reader != readerId) return@post
        linked = connected
        if (!connected) releaseGatt()
        call { it.onPttDevice(null, selected, connected) }
    }

    /** Any thread: Bluetooth turned on, or is turning or turned off; for the open reader, and off ends the scan. */
    fun bluetooth(on: Boolean) =
        post {
            if (!on) scan(false)
            reader?.bluetooth(on)
        }

    /** Audio thread: the scanner found a device; connected only while it is the selected one and its link is up. */
    fun pttFound(
        name: String?,
        address: String,
    ) = call { it.onPttDevice(name, address, address == selected && linked) }

    /** Audio thread: a press found the service out of the foreground (TxController); only an arm puts it there. */
    fun pressedUnarmed() {
        if (listener == null) return
        fault(if (hasMicPermission()) FAULT_NOT_FOREGROUND else FAULT_MIC_PERMISSION)
    }

    /** Audio thread: an encoded frame for the plugin (TxController's emit). */
    fun onTx(
        opus: ByteArray,
        last: Boolean,
    ) = call { it.onTx(opus, last) }

    /** Audio thread: a PTT state for the plugin (TxController's onPtt). At IDLE, VOX acts on what waited for transmit. */
    fun onPtt(state: Int) {
        if (state == PTT_IDLE) post { vox.evaluate() }
        call { it.onPtt(state) }
    }

    /** Audio thread: a fault for the plugin. */
    fun fault(code: Int) = call { it.onFault(code) }

    /** Audio thread: VOX's state for the plugin. */
    fun vox(state: Int) = call { it.onVox(state) }

    /**
     * Audio thread: the last client of the plugin's intent unbound while [generation] was the gate's (read on the main
     * thread in onUnbind). That attach is over; a newer one, admitted before this ran, stays.
     */
    fun unbound(generation: Int) {
        if (gate.detach(generation)) stop()
    }

    private fun attached(
        l: IVoiceListener,
        generation: Int,
        token: ByteArray,
    ) {
        if (!gate.isCurrent(generation)) return // detached, or a newer attach came meanwhile and its task follows
        // A re-attach with no teardown before it (ATAK reloaded while another bind kept the service): no input of the
        // old attach may stay held or locked out into this one.
        endAttach()
        listener = l
        listenerGeneration = generation
        armToken = token
        val link = linkToDeath(l) { post { died(generation) } }
        if (link == null) {
            died(generation) // dead already
            return
        }
        unlink = link
        tx.canTalk = false // until the plugin's core says otherwise, after every (re)attach
        vox.attached()
    }

    // The plugin arms only with the grant: without it the platform ends this start (N19), as for a foreign one. A
    // refused startForeground still ended the platform's wait for it, so undoing the start is safe (no N19); it goes
    // before the fault, so the plugin never acts on the refusal while this start is still in force.
    private fun arm(startId: Int) {
        if (!hasMicPermission()) {
            Log.w(TAG, "no RECORD_AUDIO: the microphone foreground service is not started")
            fault(FAULT_MIC_PERMISSION)
            return
        }
        if (startForeground()) {
            tx.foreground = true
        } else {
            stopSelf(startId)
            fault(if (hasMicPermission()) FAULT_ARM_REFUSED else FAULT_MIC_PERMISSION)
        }
    }

    private fun died(generation: Int) {
        if (!gate.detach(generation)) return // an older attach, or already torn down
        Log.i(TAG, "the attached caller is gone")
        stop()
    }

    private fun stop() {
        endAttach()
        tx.canTalk = false
        tx.foreground = false
        vox.evaluate()
        releaseAudio()
        stopForeground()
        if (lastStart != 0) stopSelf(lastStart) // a start newer than the last one handled keeps the service started
    }

    private fun select(address: String?) {
        if (address == selected) return
        closePtt()
        selected = address
        if (address != null) {
            Log.i(TAG, "PTT device selected")
            readerId = ++lastReader
            reader = openPtt(address, readerId)
        }
    }

    // The selected device's reader goes, and a BLE hold with it.
    private fun closePtt() {
        reader?.close()
        reader = null
        readerId = 0
        selected = null
        linked = false
        releaseGatt()
    }

    private fun releaseGatt() {
        if (!gattDown) return
        gattDown = false
        dispatcher.up(INPUT_GATT)
    }

    // The teardown's first steps, and every attach's: no listener or arm token, no transmit, no held or locked-out
    // input, no scan, no device, no volume key and no headset talk.
    private fun endAttach() {
        unlink?.invoke()
        unlink = null
        listener = null
        armToken = null
        volumeKey.setting(false)
        headsetTalk.setting(false)
        tx.abort(withTone = false)
        dispatcher.releaseAll()
        scan(false)
        closePtt()
    }

    private fun call(block: (IVoiceListener) -> Unit) {
        val l = listener ?: return
        try {
            block(l)
        } catch (e: DeadObjectException) {
            // Also thrown for a full binder buffer of a live process: only a dead binder is a death, which the
            // death link reports as well.
            // Posted: this runs inside a TxController method, which must finish before the teardown changes its state.
            val generation = listenerGeneration
            if (alive(l)) listenerWarning.warn("listener call dropped: ${e.javaClass.simpleName}") else post { died(generation) }
        } catch (e: RemoteException) {
            listenerWarning.warn("listener call failed: ${e.javaClass.simpleName}")
        }
    }

    /** The id when the binder may send it; null, with a rate-limited WARNING, otherwise. */
    private fun binderInput(inputId: String?): String? {
        if (inputId == INPUT_SCREEN || inputId == INPUT_KEY) return inputId
        inputWarning.warn("PTT input id refused: only the screen and key ids cross the binder")
        return null
    }

    /** The audio executor drops work after shutdown (VoiceService's DiscardPolicy), so a late call does nothing. */
    private fun post(task: () -> Unit) = audio.execute { task() }

    /** A binder call's work, run only if the attach in force now still is when its turn comes. */
    private fun postAttached(task: () -> Unit) {
        val generation = gate.generation
        post { if (gate.isCurrent(generation)) task() }
    }
}
