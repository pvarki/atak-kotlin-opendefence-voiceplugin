// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.service

import android.os.DeadObjectException
import android.os.RemoteException
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.gatt.PttReader
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_ARM_REFUSED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_MIC_PERMISSION
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_NOT_FOREGROUND
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_KEY
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_SCREEN
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.MAX_OPUS_BYTES
import fi.opendefence.atak.voice.audio.tx.PttDispatcher
import fi.opendefence.atak.voice.audio.tx.TxController
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

/** At most one WARNING this often for refused input ids, addresses and play packets, and failed listener calls (§11.6). */
internal const val REFUSED_WARN_EVERY_MS = 10_000L

/** The BLE PTT's input id (plan §11.2): the APK's own, so the binder, which takes only screen and key, never sends it. */
internal const val INPUT_GATT = "gatt"

/** An arm token's length: 128 random bits, new for every attach. */
private const val ARM_TOKEN_BYTES = 16

/** A Bluetooth address as the platform writes it, the only form selectPtt accepts. */
private val BT_ADDRESS = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")

/**
 * The binder's side of root B (plan §2.4, §11.3, §11.5 a and f), apart from the platform: VoiceService gives it
 * the platform calls as functions, so the JVM tests reach every rule here.
 *
 * Binder threads: [attach], [setCanTalk], [setTones], [pttDown], [pttUp], [play], [scanPtt] and [selectPtt] check
 * their arguments, post to the audio thread ([audio], odvoice-audio) and return; they never block. `pttDown`/`pttUp`
 * take only INPUT_SCREEN and INPUT_KEY, so the plugin can never release an input of the APK's own, and `play`
 * drops a packet over MAX_OPUS_BYTES before it reaches [playback]'s queue bound. `selectPtt` takes only an address
 * in the platform's form. Refusals log a rate-limited WARNING that never echoes the caller's string. Every call but
 * `attach` and `play` runs only while the attach the gate admitted it under is still in force when its turn comes:
 * a call that passed the gate just before a death or unbind does nothing after the teardown.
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
 */
internal class Plant(
    private val audio: Executor,
    private val tx: TxController,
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
) {
    private val lastInputWarning = AtomicLong(-REFUSED_WARN_EVERY_MS)
    private val lastAddressWarning = AtomicLong(-REFUSED_WARN_EVERY_MS)
    private val lastPlayWarning = AtomicLong(-REFUSED_WARN_EVERY_MS)
    private val lastListenerWarning = AtomicLong(-REFUSED_WARN_EVERY_MS)
    private val random = SecureRandom()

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
        } else if (!tx.foreground) {
            arm(startId)
        }
    }

    fun setCanTalk(on: Boolean) = postAttached { tx.canTalk = on }

    fun setTones(on: Boolean) = postAttached { tx.tones = on }

    fun pttDown(inputId: String?) {
        val id = binderInput(inputId) ?: return
        postAttached { dispatcher.down(id) }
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
            warn(lastPlayWarning, "voice packet over $MAX_OPUS_BYTES bytes: dropped")
            return
        }
        playback(session, opus, last)
    }

    fun scanPtt(on: Boolean) = postAttached { scan(on) }

    /** The device whose reader alone is opened; null for none. */
    fun selectPtt(address: String?) {
        if (address != null && !BT_ADDRESS.matches(address)) {
            warn(lastAddressWarning, "PTT device address refused")
            return
        }
        postAttached { select(address) }
    }

    /** Any thread: a PTT edge from the reader [reader], acted on only while it is the open one. */
    fun gatt(
        reader: Int,
        down: Boolean,
    ) = post {
        if (reader == 0 || reader != readerId) return@post
        gattDown = down
        if (down) dispatcher.down(INPUT_GATT) else dispatcher.up(INPUT_GATT)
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

    /** Audio thread: a PTT state for the plugin (TxController's onPtt). */
    fun onPtt(state: Int) = call { it.onPtt(state) }

    /** Audio thread: a fault for the plugin. */
    fun fault(code: Int) = call { it.onFault(code) }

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
        dropListener()
        // A re-attach with no teardown before it (ATAK reloaded while another bind kept the service): no input of the
        // old attach may stay held or locked out into this one.
        tx.abort(withTone = false)
        dispatcher.releaseAll()
        dropPtt()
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
        dropListener()
        tx.abort(withTone = false)
        dispatcher.releaseAll()
        dropPtt()
        tx.canTalk = false
        tx.foreground = false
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

    // No scan and no device: the teardown, and the start of every attach.
    private fun dropPtt() {
        scan(false)
        closePtt()
    }

    private fun releaseGatt() {
        if (!gattDown) return
        gattDown = false
        dispatcher.up(INPUT_GATT)
    }

    private fun dropListener() {
        unlink?.invoke()
        unlink = null
        listener = null
        armToken = null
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
            if (alive(l)) warn(lastListenerWarning, "listener call dropped: ${e.javaClass.simpleName}") else post { died(generation) }
        } catch (e: RemoteException) {
            warn(lastListenerWarning, "listener call failed: ${e.javaClass.simpleName}")
        }
    }

    /** The id when the binder may send it; null, with a rate-limited WARNING, otherwise. */
    private fun binderInput(inputId: String?): String? {
        if (inputId == INPUT_SCREEN || inputId == INPUT_KEY) return inputId
        warn(lastInputWarning, "PTT input id refused: only the screen and key ids cross the binder")
        return null
    }

    private fun warn(
        last: AtomicLong,
        line: String,
    ) {
        val t = now()
        val previous = last.get()
        if (t - previous >= REFUSED_WARN_EVERY_MS && last.compareAndSet(previous, t)) Log.w(TAG, line)
    }

    /** The audio executor drops work after shutdown (VoiceService's DiscardPolicy), so a late call does nothing. */
    private fun post(task: () -> Unit) = audio.execute { task() }

    /** A binder call's work, run only if the attach in force now still is when its turn comes. */
    private fun postAttached(task: () -> Unit) {
        val generation = gate.generation
        post { if (gate.isCurrent(generation)) task() }
    }
}
