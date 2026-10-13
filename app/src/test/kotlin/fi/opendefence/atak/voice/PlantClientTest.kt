// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant
import java.io.FileDescriptor
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/** The SDK's development key, the debug build's one service pin. */
private const val SDK_KEY = "ccb0994def1e512877a02bf84ef1099ebae3d156dd78e638b77f5c31c9ac7234" // pragma: allowlist secret
private const val PKG = "fi.opendefence.atak.voice"

/** PlantClient's bind rules (plan §11.3, §11.6, §7 S9 commit 5) over a fake service; main is a queue the test runs. */
class PlantClientTest {
    private val main = ArrayDeque<Runnable>()
    private var connection: ServiceConnection? = null
    private var binds = 0
    private var unbinds = 0
    private var signedWith = SDK_KEY
    private val links = mutableListOf<PlantLink>()
    private val events = mutableListOf<String>()

    private fun client(pins: List<String> = listOf(SDK_KEY)) =
        PlantClient(
            pkg = PKG,
            pins = pins.map(PlantClient::sha256Of),
            signedBy = { pkg, sha256 -> pkg == PKG && sha256.contentEquals(PlantClient.sha256Of(signedWith)) },
            bindService = { c ->
                binds++
                connection = c
                true
            },
            unbindService = {
                unbinds++
                connection = null
            },
            post = { main.addLast(it) },
            onLink = { links += it },
            onTx = { opus, last -> events += "tx ${opus.size} $last" },
            onPtt = { events += "ptt $it" },
            onDevice = { name, address, connected -> events += "device $name $address $connected" },
            onFault = { events += "fault $it" },
            wrap = { it },
        )

    private fun audits() = Log.lines.filter { "AUDIT" in it }

    /** The client bound, then [plant] connects: returns the listener the plant was given. */
    private fun PlantClient.connect(plant: FakePlant): IVoiceListener {
        assertNotNull(connection).onServiceConnected(null, plant.binder)
        return assertNotNull(plant.listener)
    }

    @BeforeTest
    fun clearLog() = Log.lines.clear()

    @Test
    fun `an unpinned service signer is refused before any bind`() {
        signedWith = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff" // pragma: allowlist secret
        client().bind()
        assertEquals(0, binds)
        assertEquals(listOf(PlantLink.UNTRUSTED), links)
        assertEquals(listOf("E/ODVoice: AUDIT service_signer_rejected"), audits())
    }

    @Test
    fun `a build with no service pin binds nothing`() {
        client(pins = emptyList()).bind()
        assertEquals(0, binds)
        assertEquals(listOf(PlantLink.UNTRUSTED), links)
        assertEquals(listOf("E/ODVoice: AUDIT service_signer_rejected"), audits())
    }

    @Test
    fun `a pinned signer binds once and attaches one listener`() {
        val client = client()
        client.bind()
        client.bind()
        assertEquals(1, binds)
        val plant = FakePlant()
        client.connect(plant)
        assertEquals(listOf("attach"), plant.calls)
        assertEquals(listOf(PlantLink.ATTACHED), links)
        assertEquals(emptyList(), audits())
    }

    @Test
    fun `after unbind unbindService runs once`() {
        val client = client()
        client.bind()
        client.connect(FakePlant())
        client.unbind()
        client.unbind()
        assertEquals(1, unbinds)
    }

    @Test
    fun `a refused attach logs AUDIT service_refused, unbinds and stays unbound`() {
        val client = client()
        client.bind()
        val plant = FakePlant().apply { refuse = true }
        assertNotNull(connection).onServiceConnected(null, plant.binder)
        assertEquals(listOf("E/ODVoice: AUDIT service_refused"), audits())
        assertEquals(1, unbinds)
        assertEquals(listOf(PlantLink.REFUSED), links)
        assertEquals(1, binds) // no rebind until the plugin reloads
    }

    @Test
    fun `debug pins exactly the SDK development key, release pins nothing`() {
        val pins = BuildConfig.SERVICE_SIGNERS_SHA256.map(PlantClient::sha256Of)
        if (BuildConfig.DEBUG) {
            assertContentEquals(PlantClient.sha256Of(SDK_KEY), pins.single())
        } else {
            assertEquals(emptyList(), pins) // the SDK key is public: a release binds no service until its pin is known
        }
    }

    @Test
    fun `a pin that is not 64 lowercase hex digits fails`() {
        listOf(SDK_KEY.drop(2), "zz" + SDK_KEY.drop(2), "-1" + SDK_KEY.drop(2), "+f".repeat(32), SDK_KEY.uppercase()).forEach { pin ->
            assertFailsWith<IllegalArgumentException>(pin) { PlantClient.sha256Of(pin) }
        }
    }
}

/** A binder that hands out [plant] locally, as the platform does in-process. */
private class FakeBinder(
    private val plant: IVoicePlant,
) : IBinder {
    override fun getInterfaceDescriptor(): String = IVoicePlant.DESCRIPTOR

    override fun pingBinder() = true

    override fun isBinderAlive() = true

    override fun queryLocalInterface(descriptor: String): IVoicePlant = plant

    override fun dump(
        fd: FileDescriptor,
        args: Array<out String>?,
    ) = Unit

    override fun dumpAsync(
        fd: FileDescriptor,
        args: Array<out String>?,
    ) = Unit

    override fun transact(
        code: Int,
        data: Parcel,
        reply: Parcel?,
        flags: Int,
    ) = false

    override fun linkToDeath(
        recipient: IBinder.DeathRecipient,
        flags: Int,
    ) = Unit

    override fun unlinkToDeath(
        recipient: IBinder.DeathRecipient,
        flags: Int,
    ) = true
}

/**
 * The voice service as the plugin sees it: records every call; [refuse] is the gate saying no, and like CallerGate
 * it refuses every call but the attach until an attach returned.
 */
private class FakePlant : IVoicePlant {
    val binder = FakeBinder(this)
    val calls = mutableListOf<String>()
    var listener: IVoiceListener? = null
    var refuse = false
    private var attached = false

    private fun record(call: String) {
        if (refuse || !(attached || call == "attach")) throw SecurityException("voice service caller refused")
        calls += call
    }

    override fun asBinder(): IBinder = binder

    override fun attach(l: IVoiceListener?) {
        record("attach")
        listener = l
        attached = true
    }

    override fun setCanTalk(canTalk: Boolean) = record("canTalk $canTalk")

    override fun pttDown(inputId: String?) = record("down $inputId")

    override fun pttUp(inputId: String?) = record("up $inputId")

    override fun play(
        session: Int,
        opus: ByteArray?,
        last: Boolean,
    ) = record("play $session ${opus?.size} $last")

    override fun scanPtt(on: Boolean) = record("scan $on")

    override fun selectPtt(address: String?) = record("select $address")
}
