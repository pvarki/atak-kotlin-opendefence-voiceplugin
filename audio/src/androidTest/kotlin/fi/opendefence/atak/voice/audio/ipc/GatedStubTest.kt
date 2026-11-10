package fi.opendefence.atak.voice.audio.ipc

import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import fi.opendefence.atak.voice.audio.service.CallerGate
import fi.opendefence.atak.voice.audio.service.PIN_BYTES
import fi.opendefence.atak.voice.audio.service.RejectionLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileDescriptor
import java.io.PrintWriter

/** IBinder.SHELL_COMMAND_TRANSACTION, which the SDK hides: '_CMD'. */
private const val SHELL_COMMAND_TRANSACTION = ('_'.code shl 24) or ('C'.code shl 16) or ('M'.code shl 8) or 'D'.code

/** The package the gate allows: these tests check the signer side through the UID. */
private const val ATAK = "com.atakmap.app.civ"

/**
 * The generated stub behind GatedStub, on a device (plan §11.8 S8): table-driven over every transaction code, plus
 * the binder's own codes and malformed attaches. The caller here is this process's UID; "another UID" is the UID
 * the gate attached, which is not ours.
 */
@RunWith(AndroidJUnit4::class)
class GatedStubTest {
    private val me = Process.myUid()
    private val atak = me + 1 // stands for ATAK's UID: anything but ours

    /** Every call of IVoicePlant, by name, with arguments the stub can read. */
    private val calls: Map<String, Pair<Int, (Parcel) -> Unit>> =
        mapOf(
            "attach" to (IVoicePlant.Stub.TRANSACTION_attach to { p: Parcel -> p.writeStrongBinder(null) }),
            "setCanTalk" to (IVoicePlant.Stub.TRANSACTION_setCanTalk to { p: Parcel -> p.writeBoolean(true) }),
            "setTones" to (IVoicePlant.Stub.TRANSACTION_setTones to { p: Parcel -> p.writeBoolean(true) }),
            "pttDown" to (IVoicePlant.Stub.TRANSACTION_pttDown to { p: Parcel -> p.writeString(IVoicePlant.INPUT_SCREEN) }),
            "pttUp" to (IVoicePlant.Stub.TRANSACTION_pttUp to { p: Parcel -> p.writeString(IVoicePlant.INPUT_SCREEN) }),
            "play" to (
                IVoicePlant.Stub.TRANSACTION_play to { p: Parcel ->
                    p.writeInt(1)
                    p.writeByteArray(ByteArray(10))
                    p.writeBoolean(false)
                }
            ),
            "prepare" to (IVoicePlant.Stub.TRANSACTION_prepare to { _: Parcel -> }),
            "scanPtt" to (IVoicePlant.Stub.TRANSACTION_scanPtt to { p: Parcel -> p.writeBoolean(true) }),
            "selectPtt" to (IVoicePlant.Stub.TRANSACTION_selectPtt to { p: Parcel -> p.writeString(null) }),
            "setVox" to (IVoicePlant.Stub.TRANSACTION_setVox to { p: Parcel -> p.writeBoolean(true) }),
            "setVoxSensitivity" to (IVoicePlant.Stub.TRANSACTION_setVoxSensitivity to { p: Parcel -> p.writeInt(50) }),
            "setVolumeKey" to (IVoicePlant.Stub.TRANSACTION_setVolumeKey to { p: Parcel -> p.writeBoolean(true) }),
            "setHeadsetTalk" to (IVoicePlant.Stub.TRANSACTION_setHeadsetTalk to { p: Parcel -> p.writeBoolean(true) }),
        )

    private val reached = mutableListOf<String>()
    private val listeners = mutableListOf<IVoiceListener?>()
    private val generations = mutableListOf<Int>()

    private fun stub(gate: CallerGate) =
        object : GatedStub(gate) {
            override fun attached(
                l: IVoiceListener?,
                generation: Int,
            ): ByteArray? {
                reached += "attach"
                listeners += l
                generations += generation
                return null
            }

            override fun dump(
                fd: FileDescriptor,
                fout: PrintWriter,
                args: Array<out String>?,
            ) {
                reached += "dump"
            }

            override fun setCanTalk(canTalk: Boolean) {
                reached += "setCanTalk"
            }

            override fun setTones(on: Boolean) {
                reached += "setTones"
            }

            override fun pttDown(inputId: String?) {
                reached += "pttDown"
            }

            override fun pttUp(inputId: String?) {
                reached += "pttUp"
            }

            override fun play(
                session: Int,
                opus: ByteArray?,
                last: Boolean,
            ) {
                reached += "play"
            }

            override fun prepare() {
                reached += "prepare"
            }

            override fun scanPtt(on: Boolean) {
                reached += "scanPtt"
            }

            override fun selectPtt(address: String?) {
                reached += "selectPtt"
            }

            override fun setVox(on: Boolean) {
                reached += "setVox"
            }

            override fun setVoxSensitivity(position: Int) {
                reached += "setVoxSensitivity"
            }

            override fun setVolumeKey(on: Boolean) {
                reached += "setVolumeKey"
            }

            override fun setHeadsetTalk(on: Boolean) {
                reached += "setHeadsetTalk"
            }
        }

    private fun gate(signed: Int) =
        CallerGate(
            signedBy = { uid, _ -> uid == signed },
            packagesOf = { arrayOf(ATAK) },
            pins = listOf(ByteArray(PIN_BYTES)),
            packages = listOf(ATAK),
            rejections = RejectionLog(SystemClock::elapsedRealtime),
        )

    private fun transact(
        binder: IBinder,
        name: String,
        flags: Int = 0,
    ): Boolean {
        val (code, args) = calls.getValue(name)
        return transact(binder, code, flags) {
            it.writeInterfaceToken(IVoicePlant.DESCRIPTOR)
            args(it)
        }
    }

    private fun transact(
        binder: IBinder,
        code: Int,
        flags: Int = 0,
        write: (Parcel) -> Unit,
    ): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            write(data)
            return binder.transact(code, data, reply, flags)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    @Test
    fun theTableCoversEveryCall() {
        val codes = calls.values.map { it.first }.sorted()
        assertEquals((IBinder.FIRST_CALL_TRANSACTION until IBinder.FIRST_CALL_TRANSACTION + calls.size).toList(), codes)
        val binder = stub(gate(signed = me))
        transact(binder, "attach")
        val next = IBinder.FIRST_CALL_TRANSACTION + calls.size // a call added to IVoicePlant and missing here
        assertFalse(transact(binder, next) { it.writeInterfaceToken(IVoicePlant.DESCRIPTOR) })
    }

    @Test
    fun afterAnotherUidAttachedEveryCodeFromUsIsRefused() {
        val gate = gate(signed = atak)
        assertNotNull(gate.attach(atak))
        val binder = stub(gate)
        calls.keys.forEach { name -> assertThrows(name, SecurityException::class.java) { transact(binder, name) } }
        assertEquals(emptyList<String>(), reached)
    }

    @Test
    fun aRefusedOneWayPlayOrPrepareIsDroppedWithoutAnException() {
        val gate = gate(signed = atak)
        assertNotNull(gate.attach(atak))
        val binder = stub(gate)
        assertTrue(transact(binder, "play", IBinder.FLAG_ONEWAY)) // no SecurityException for the platform to log
        assertTrue(transact(binder, "prepare", IBinder.FLAG_ONEWAY))
        assertEquals(emptyList<String>(), reached)
    }

    @Test
    fun beforeAnyAttachEveryCodeIsRefused() {
        val binder = stub(gate(signed = atak)) // our UID's signer is not pinned
        calls.keys.forEach { name -> assertThrows(name, SecurityException::class.java) { transact(binder, name) } }
        assertEquals(emptyList<String>(), reached)
    }

    @Test
    fun theAttachedCallerReachesEveryCall() {
        val binder = stub(gate(signed = me))
        calls.keys.forEach { transact(binder, it) } // attach first: the map keeps its order
        assertEquals(calls.keys.toList(), reached)
    }

    @Test
    fun aMalformedAttachFromTheAttachedUidStartsNoGeneration() {
        val gate = gate(signed = me)
        val binder = stub(gate)
        transact(binder, "attach")
        val first = gate.generation
        assertThrows(SecurityException::class.java) {
            transact(binder, IVoicePlant.Stub.TRANSACTION_attach) { it.writeInterfaceToken("another.Interface") }
        }
        assertEquals("the gate committed an attach no listener belongs to", first, gate.generation)
        assertTrue(gate.isCurrent(first)) // so the first listener's death link still ends it
        assertEquals(listOf(first), generations)
    }

    @Test
    fun aListenerThatIsThePlantBinderItselfCountsAsNone() {
        val binder = stub(gate(signed = me))
        transact(binder, IVoicePlant.Stub.TRANSACTION_attach) {
            it.writeInterfaceToken(IVoicePlant.DESCRIPTOR)
            it.writeStrongBinder(binder)
        }
        assertEquals(listOf<IVoiceListener?>(null), listeners)
    }

    @Test
    fun theBinderOwnCodesAreRefusedButTheInterfaceQuery() {
        val binder = stub(gate(signed = me))
        transact(binder, "attach") // even the attached caller
        assertThrows(SecurityException::class.java) { transact(binder, IBinder.DUMP_TRANSACTION) { } }
        // A one-way shell command from any app: dropped, no exception for the platform to log with a stack trace.
        assertTrue(transact(binder, SHELL_COMMAND_TRANSACTION, IBinder.FLAG_ONEWAY) { })
        assertEquals(listOf("attach"), reached)
        assertTrue(transact(binder, IBinder.INTERFACE_TRANSACTION) { }) // what asInterface's callers may ask
    }

    @Test
    fun noCallerGetsTheLocalObject() {
        assertNull(stub(gate(signed = me)).queryLocalInterface(IVoicePlant.DESCRIPTOR))
    }
}
