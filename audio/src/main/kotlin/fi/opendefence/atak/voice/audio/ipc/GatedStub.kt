// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.ipc

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import fi.opendefence.atak.voice.audio.service.CallerGate

/**
 * [IVoicePlant.Stub] with [gate] in front of every transaction (plan §11.2): `attach` must come from a pinned
 * signer, every other call from the attached UID. A refused caller gets SecurityException before the call's
 * arguments are read, and the gate logs it (rate-limited). A refused one-way transaction is dropped instead: its
 * caller could not receive the exception, and the platform would log a stack trace for every one.
 *
 * `attach` is checked without side effects before its arguments are read ([CallerGate.mayAttach]), and committed
 * ([CallerGate.attach]) only once they were read: a malformed attach from the attached UID then starts no
 * generation that no listener belongs to. Its generation goes to [attached] with the listener, and the attach returns
 * what [attached] returns: the arm token. A listener that is this binder itself counts as none: its death would
 * never come.
 *
 * The binder's own codes are refused too, but the interface query (ping never reaches Java): nothing uses dump or
 * shell commands here, and a one-way shell command from any app would otherwise make the platform log a stack
 * trace per call. Lives in this package because the generated transaction codes are package-private. No caller
 * gets the local object, so an in-process one goes through the gate too.
 */
internal abstract class GatedStub(
    private val gate: CallerGate,
) : IVoicePlant.Stub() {
    override fun queryLocalInterface(descriptor: String): IInterface? = null

    /** An attach the gate committed: [l] (null for none) belongs to the gate's [generation]. Returns its arm token. */
    abstract fun attached(
        l: IVoiceListener?,
        generation: Int,
    ): ByteArray?

    final override fun attach(l: IVoiceListener?): ByteArray? {
        val uid = Binder.getCallingUid()
        val generation = gate.attach(uid) ?: refuse(uid) // another UID attached since onTransact asked
        return attached(l?.takeUnless { it.asBinder() === this }, generation)
    }

    override fun onTransact(
        code: Int,
        data: Parcel,
        reply: Parcel?,
        flags: Int,
    ): Boolean {
        if (code == IBinder.INTERFACE_TRANSACTION) return super.onTransact(code, data, reply, flags)
        val uid = Binder.getCallingUid()
        val allowed =
            when (code) {
                !in IBinder.FIRST_CALL_TRANSACTION..IBinder.LAST_CALL_TRANSACTION -> false
                IVoicePlant.Stub.TRANSACTION_attach -> gate.mayAttach(uid)
                else -> gate.check(uid)
            }
        if (!allowed) {
            if ((flags and IBinder.FLAG_ONEWAY) != 0) {
                gate.rejected(uid)
                return true // one-way: nobody to throw to
            }
            refuse(uid)
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun refuse(uid: Int): Nothing {
        gate.rejected(uid)
        throw SecurityException("voice service caller refused")
    }
}
