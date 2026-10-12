// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.service

import android.os.DeadObjectException
import android.os.RemoteException
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_MIC_PERMISSION
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_NOT_FOREGROUND
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_KEY
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_SCREEN
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.MAX_OPUS_BYTES
import fi.opendefence.atak.voice.audio.tx.PttDispatcher
import fi.opendefence.atak.voice.audio.tx.TxController
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

/** At most one WARNING this often for refused input ids, refused play packets and failed listener calls (§11.6). */
internal const val REFUSED_WARN_EVERY_MS = 10_000L

/**
 * The binder's side of root B (plan §2.4, §11.3, §11.5 a and f), apart from the platform: VoiceService gives it
 * the platform calls as functions, so the JVM tests reach every rule here.
 *
 * Binder threads: [attach], [setCanTalk], [pttDown], [pttUp], [play], [scanPtt] and [selectPtt] check their
 * arguments, post to the audio thread ([audio], odvoice-audio) and return; they never block. `pttDown`/`pttUp`
 * take only INPUT_SCREEN and INPUT_KEY, so the plugin can never release an input of the APK's own, and `play`
 * drops a packet over MAX_OPUS_BYTES before it reaches [playback]'s queue bound. Refusals log a rate-limited WARNING
 * that never echoes the caller's string. `setCanTalk`, `pttDown` and `pttUp` run only while the attach the gate
 * admitted them under is still in force when their turn comes: a call that passed the gate just before a death or
 * unbind does nothing after the teardown.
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
 * [ensureForeground] runs at attach and on a press while not in the foreground (TxController calls it): with no
 * listener attached it starts nothing; without RECORD_AUDIO it reports FAULT_MIC_PERMISSION and starts nothing;
 * otherwise [startForeground] starts the microphone type and says whether it did. A refusal reports
 * FAULT_NOT_FOREGROUND (the APK may not start a microphone foreground service now), or FAULT_MIC_PERMISSION if the
 * grant is gone by then.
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
    private val linkToDeath: (IVoiceListener, onDeath: () -> Unit) -> (() -> Unit)?,
    private val alive: (IVoiceListener) -> Boolean,
    private val releaseAudio: () -> Unit,
    private val now: () -> Long,
) {
    private val lastInputWarning = AtomicLong(-REFUSED_WARN_EVERY_MS)
    private val lastPlayWarning = AtomicLong(-REFUSED_WARN_EVERY_MS)
    private val lastListenerWarning = AtomicLong(-REFUSED_WARN_EVERY_MS)

    // The audio thread's own.
    private var listener: IVoiceListener? = null
    private var listenerGeneration = 0
    private var unlink: (() -> Unit)? = null

    /**
     * Binder thread, right after the gate committed the attach as [generation]: the listener takes over from any
     * earlier one. An attach without a listener ends what was attached: the old listener's death link carries the old
     * generation and could no longer tear it down.
     */
    fun attach(
        l: IVoiceListener?,
        generation: Int,
    ) {
        if (l == null) {
            Log.w(TAG, "attach without a listener: refused")
            post { died(generation) }
            return
        }
        post { attached(l, generation) }
    }

    fun setCanTalk(on: Boolean) = postAttached { tx.canTalk = on }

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

    /** PTT devices arrive in S11. */
    @Suppress("UNUSED_PARAMETER")
    fun scanPtt(on: Boolean) = Unit

    /** PTT devices arrive in S11. */
    @Suppress("UNUSED_PARAMETER")
    fun selectPtt(address: String?) = Unit

    /** Audio thread: TxController's way into the foreground; see the class comment. */
    fun ensureForeground() {
        if (tx.foreground || listener == null) return // never a microphone foreground service with nobody attached
        if (!hasMicPermission()) {
            Log.w(TAG, "no RECORD_AUDIO: the microphone foreground service is not started")
            fault(FAULT_MIC_PERMISSION)
            return
        }
        if (!startForeground()) {
            fault(if (hasMicPermission()) FAULT_NOT_FOREGROUND else FAULT_MIC_PERMISSION)
            return
        }
        tx.foreground = true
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
    ) {
        if (!gate.isCurrent(generation)) return // detached, or a newer attach came meanwhile and its task follows
        dropListener()
        // A re-attach with no teardown before it (ATAK reloaded while another bind kept the service): no input of the
        // old attach may stay held or locked out into this one.
        tx.abort(withTone = false)
        dispatcher.releaseAll()
        listener = l
        listenerGeneration = generation
        val link = linkToDeath(l) { post { died(generation) } }
        if (link == null) {
            died(generation) // dead already
            return
        }
        unlink = link
        tx.canTalk = false // until the plugin's core says otherwise, after every (re)attach
        ensureForeground()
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
        tx.canTalk = false
        tx.foreground = false
        releaseAudio()
        stopForeground()
    }

    private fun dropListener() {
        unlink?.invoke()
        unlink = null
        listener = null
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
