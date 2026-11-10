package fi.opendefence.atak.voice

import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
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

/** TAK Product Center's plugin signer, which TPP signs this APK with: the release build's only pin. */
private const val TPP_PLUGIN = "f24a38057275fcecf67be975ab803d12f75dc23581bef69cba9eb03a15bb8c17" // pragma: allowlist secret

private const val PKG = "fi.opendefence.atak.voice"

/** PlantClient's rules (plan §11.3, §11.6, §7 S9 commit 5) over a fake service; main is a queue the test runs. */
class PlantClientTest {
    private val main = ArrayDeque<Runnable>()
    private var connection: ServiceConnection? = null
    private var binds = 0
    private var unbinds = 0
    private var signedWith = SDK_KEY
    private val links = mutableListOf<PlantLink>()
    private val events = mutableListOf<String>()
    private val keyings = mutableListOf<Int>() // on the binder thread
    private val arms = mutableListOf<List<Byte>>()
    private var mic = true
    private var armRefusal: RuntimeException? = null
    private var clock = 0L // elapsedRealtime

    private fun client(
        pins: List<String> = listOf(SDK_KEY),
        onLink: (PlantLink) -> Unit = { links += it },
    ) = PlantClient(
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
        startForegroundService = { token ->
            armRefusal?.let { throw it }
            arms += token.toList()
        },
        micGranted = { mic },
        now = { clock },
        post = { main.addLast(it) },
        onLink = onLink,
        onTx = { opus, last -> events += "tx ${opus.size} $last" },
        onPtt = { events += "ptt $it" },
        onDevice = { name, address, connected -> events += "device $name $address $connected" },
        onFault = { events += "fault $it" },
        keying = { keyings += it },
        onVox = { events += "vox $it" },
        wrap = { it },
    )

    private fun runMain() {
        while (main.isNotEmpty()) main.removeFirst().run()
    }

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
    fun `arm starts the service with the attach's token, only while attached and with the mic grant`() {
        val client = client()
        client.arm() // never bound
        client.bind()
        client.arm() // bound, not attached yet
        val plant = FakePlant()
        client.connect(plant)
        mic = false
        client.arm()
        assertEquals(emptyList(), arms)
        mic = true
        client.arm()
        assertEquals(listOf(plant.token.toList()), arms)
        client.unbind()
        client.arm()
        assertEquals(1, arms.size, "the token went with the attach")
    }

    @Test
    fun `letting go turns the service's inputs off, the locked volume key too, then unbinds`() {
        val client = client()
        client.bind()
        val plant = FakePlant()
        client.connect(plant)
        client.letGo()
        assertEquals(
            listOf("attach", "canTalk false", "select null", "scan false", "volume key false", "headset talk false"),
            plant.calls,
        )
        assertEquals(1, unbinds)
    }

    @Test
    fun `the tone, VOX, volume key and headset talk settings reach the attached service`() {
        val client = client()
        client.setTones(true) // unbound: dropped
        client.setVox(true)
        client.setVoxSensitivity(70)
        client.setVolumeKey(true)
        client.setHeadsetTalk(true)
        client.bind()
        val plant = FakePlant()
        client.connect(plant)
        client.setTones(true)
        client.setVox(false)
        client.setVoxSensitivity(30)
        client.setVolumeKey(true)
        client.setHeadsetTalk(true)
        assertEquals(
            listOf("attach", "tones true", "vox false", "sensitivity 30", "volume key true", "headset talk true"),
            plant.calls,
        )
    }

    @Test
    fun `a stray VOX goes off again with AUDIT vox_stray_corrected, the first at once, then one a minute with the count`() {
        val client = client()
        client.bind()
        val plant = FakePlant()
        client.connect(plant)
        client.correctVox()
        repeat(3) { client.correctVox() } // a caller that turns VOX on in a loop
        clock += STRAY_LOG_EVERY_MS - 1
        client.correctVox()
        clock += 1
        client.correctVox()
        assertEquals(listOf("E/ODVoice: AUDIT vox_stray_corrected", "E/ODVoice: AUDIT vox_stray_corrected count=5"), audits())
        assertEquals(listOf("attach") + List(6) { "vox false" }, plant.calls, "every one goes off")
    }

    @Test
    fun `VOX's state reaches main, and a state the binder does not define is dropped`() {
        val client = client()
        client.bind()
        val l = client.connect(FakePlant())
        l.onVox(IVoiceListener.VOX_ARMED)
        l.onVox(IVoiceListener.VOX_PAUSED_USER)
        l.onVox(IVoiceListener.VOX_PAUSED_USER + 1)
        l.onVox(-1)
        assertEquals(emptyList(), events, "on main only")
        runMain()
        assertEquals(listOf("vox 2", "vox 8"), events)
    }

    @Test
    fun `a new attach arms with its own token`() {
        val client = client()
        client.bind()
        client.connect(FakePlant())
        assertNotNull(connection).onServiceDisconnected(null)
        client.arm() // the service died: no token
        val second = FakePlant()
        client.connect(second)
        client.arm()
        assertEquals(listOf(second.token.toList()), arms)
    }

    @Test
    fun `a refused arm is logged and dropped`() {
        val client = client()
        client.bind()
        client.connect(FakePlant())
        armRefusal = IllegalStateException("not in front")
        client.arm()
        armRefusal = SecurityException("no")
        client.arm()
        assertEquals(2, Log.lines.count { "may not be armed now" in it })
        armRefusal = null
        client.arm()
        assertEquals(1, arms.size)
    }

    @Test
    fun `an arm up to ARM_FRESH_MS after the bind starts the service`() {
        val client = client()
        client.bind()
        val plant = FakePlant()
        client.connect(plant)
        clock = ARM_FRESH_MS
        client.arm()
        assertEquals(listOf(plant.token.toList()), arms)
        assertEquals(1, binds)
        assertEquals(0, unbinds)
    }

    @Test
    fun `the age counts from the bind, not from a late attach`() {
        val client = client()
        client.bind()
        clock = 7_000 // a slow cold start of the APK's process
        client.connect(FakePlant())
        clock = ARM_FRESH_MS + 1
        client.arm()
        assertEquals(emptyList(), arms, "the record is as old as the bind")
        assertEquals(2, binds)
    }

    @Test
    fun `a start ATAK could not send is no arm, so a stale binding is still bound anew`() {
        val client = client()
        client.bind()
        client.connect(FakePlant())
        armRefusal = IllegalStateException("not in front")
        client.arm()
        armRefusal = null
        clock = ARM_FRESH_MS + 1
        client.arm()
        assertEquals(emptyList(), arms)
        assertEquals(2, binds)
    }

    @Test
    fun `a binding older than ARM_FRESH_MS with no arm is bound anew, and its new attach arms`() {
        val client = client()
        client.bind() // ATAK's Plugins screen is in front: no focus, no arm
        val first = FakePlant()
        client.connect(first)
        clock = ARM_FRESH_MS + 1 // the map gains focus
        mic = false
        client.arm()
        assertEquals(0, unbinds, "without the grant no service could be armed")
        mic = true
        client.arm()
        assertEquals(emptyList(), arms, "Android would refuse this service the microphone")
        assertEquals(1, unbinds)
        assertEquals(2, binds)
        assertEquals(listOf(PlantLink.ATTACHED, PlantLink.UNBOUND), links)
        assertEquals(1, Log.lines.count { "binding it anew" in it })
        val second = FakePlant()
        client.connect(second)
        client.arm() // plantLinked(ATTACHED), with ATAK in front
        assertEquals(listOf(second.token.toList()), arms)
        assertEquals(2, binds)
        assertEquals(listOf("attach"), first.calls)
    }

    @Test
    fun `a FAULT_ARM_REFUSED makes the next arm bind anew`() {
        val client = client()
        client.bind()
        val first = FakePlant()
        val l = client.connect(first)
        client.arm()
        l.onFault(IVoiceListener.FAULT_ARM_REFUSED) // the record was older than the binding
        runMain()
        assertEquals(listOf("fault ${IVoiceListener.FAULT_NOT_FOREGROUND}"), events, "the pane shows it as a refused press")
        client.arm() // ATAK's window gains focus again
        assertEquals(1, arms.size)
        assertEquals(2, binds)
        val second = FakePlant()
        client.connect(second)
        client.arm()
        assertEquals(listOf(first.token.toList(), second.token.toList()), arms)
    }

    @Test
    fun `other faults bind nothing anew, nor does a refused arm a transmission followed`() {
        val client = client()
        client.bind()
        val l = client.connect(FakePlant())
        listOf(IVoiceListener.FAULT_NOT_FOREGROUND, IVoiceListener.FAULT_MIC_PERMISSION).forEach {
            l.onFault(it) // a press refused while unarmed, or no grant
            runMain()
            client.arm()
        }
        listOf(IVoiceListener.PTT_PERMIT, IVoiceListener.PTT_TALKING).forEach {
            l.onFault(IVoiceListener.FAULT_ARM_REFUSED)
            l.onPtt(it) // a transmission: a later arm held after all
            runMain()
            client.arm()
        }
        assertEquals(4, arms.size)
        assertEquals(1, binds)
        assertEquals(0, unbinds)
    }

    @Test
    fun `a press denied after a refused arm still makes the next arm bind anew`() {
        val client = client()
        client.bind()
        val l = client.connect(FakePlant())
        client.arm()
        l.onFault(IVoiceListener.FAULT_ARM_REFUSED)
        l.onFault(IVoiceListener.FAULT_NOT_FOREGROUND) // then a press, refused as the service is unarmed
        l.onPtt(IVoiceListener.PTT_DENIED)
        l.onPtt(IVoiceListener.PTT_IDLE)
        l.onFault(IVoiceListener.FAULT_CAPTURE)
        runMain()
        assertEquals("fault ${IVoiceListener.FAULT_CAPTURE}", events.last(), "only the refused arm shows as another fault")
        client.arm()
        assertEquals(1, arms.size)
        assertEquals(2, binds)
    }

    @Test
    fun `an arm that goes out clears a refused one, so an arm Android took is never bound anew`() {
        val client = client()
        client.bind()
        client.connect(FakePlant())
        clock = ARM_FRESH_MS + 1
        client.arm() // stale: bound anew
        val l = client.connect(FakePlant())
        client.arm() // plantLinked(ATTACHED)
        l.onFault(IVoiceListener.FAULT_ARM_REFUSED) // refused although new
        runMain()
        client.arm() // within ARM_FRESH_MS of the rebind the start goes again, and Android takes it
        clock += ARM_FRESH_MS
        client.arm() // a later focus
        assertEquals(3, arms.size)
        assertEquals(2, binds)
    }

    @Test
    fun `an armed service whose process restarted arms again on its binding`() {
        val client = client()
        client.bind()
        client.connect(FakePlant())
        client.arm()
        assertNotNull(connection).onServiceDisconnected(null) // the APK process died
        clock = 1_000
        val second = FakePlant()
        client.connect(second) // BIND_AUTO_CREATE restarted it, under its old record
        client.arm()
        assertEquals(second.token.toList(), arms.last(), "a record that was in the foreground arms again")
        assertEquals(1, binds)
    }

    @Test
    fun `a rebind that gets the old binder back logs AUDIT service_record_held and never rebinds away from it`() {
        val client = client()
        client.bind()
        val held = FakePlant()
        client.connect(held)
        clock = ARM_FRESH_MS + 1
        client.arm() // stale: bound anew
        val l = client.connect(held) // another app's bind kept the old record: its binder again
        assertEquals(listOf("E/ODVoice: AUDIT service_record_held"), audits())
        repeat(3) {
            clock += ARM_FRESH_MS
            client.arm()
            l.onFault(IVoiceListener.FAULT_ARM_REFUSED) // that record refuses every arm
            runMain()
        }
        assertEquals(3, arms.size)
        assertEquals(2, binds, "binding anew cannot replace that record")
        client.unbind() // voice off and on in Settings: the plugin's own bind
        client.bind()
        client.connect(FakePlant()) // nothing holds the old record any more: a new service
        clock += ARM_FRESH_MS + 1
        client.arm()
        assertEquals(4, binds, "a new binder may be bound anew again")
        assertEquals(1, audits().size)
    }

    @Test
    fun `rebinds come at most once per ARM_FRESH_MS, so a service that is never armable is never rebound in a loop`() {
        val client = client()
        client.bind()
        var l = client.connect(FakePlant())
        var seen = binds
        while (clock < 20_000) {
            client.arm() // ATAK's window gains focus
            if (binds > seen) {
                seen = binds
                l = client.connect(FakePlant())
                client.arm() // plantLinked(ATTACHED)
            }
            l.onFault(IVoiceListener.FAULT_ARM_REFUSED) // every arm refused, even by a new service
            runMain()
            clock += 500
        }
        assertEquals(4, binds, "the first bind, then a rebind at 0.5 s, 8.5 s and 16.5 s: not one per focus")
    }

    @Test
    fun `calls while unbound are dropped, never queued for the next attach`() {
        val client = client()
        client.pttDown(IVoicePlant.INPUT_SCREEN)
        client.bind()
        client.pttDown(IVoicePlant.INPUT_SCREEN)
        client.setCanTalk(true)
        client.play(1, ByteArray(3), false)
        client.selectPtt("AA:BB")
        val first = FakePlant()
        client.connect(first)
        assertEquals(listOf("attach"), first.calls)

        assertNotNull(connection).onServiceDisconnected(null)
        client.pttUp(IVoicePlant.INPUT_SCREEN)
        client.play(1, ByteArray(3), true)
        val second = FakePlant()
        client.connect(second)
        assertEquals(listOf("attach"), second.calls)
        assertEquals(listOf("attach"), first.calls)
        assertEquals(listOf(PlantLink.ATTACHED, PlantLink.UNBOUND, PlantLink.ATTACHED), links)
    }

    @Test
    fun `calls reach the attached service`() {
        val client = client()
        client.bind()
        val plant = FakePlant()
        client.connect(plant)
        client.setCanTalk(true)
        client.pttDown(IVoicePlant.INPUT_SCREEN)
        client.pttUp(IVoicePlant.INPUT_SCREEN)
        client.play(7, ByteArray(5), true)
        client.prepare()
        client.scanPtt(false)
        client.selectPtt(null)
        assertEquals(
            listOf("attach", "canTalk true", "down screen", "up screen", "play 7 5 true", "prepare", "scan false", "select null"),
            plant.calls,
        )
    }

    @Test
    fun `every PTT state reaches keying on the binder thread, and PRIMING never reaches main`() {
        val client = client()
        client.bind()
        val l = client.connect(FakePlant())
        l.onPtt(IVoiceListener.PTT_PRIMING)
        l.onTx(ByteArray(3), false)
        l.onPtt(IVoiceListener.PTT_IDLE)
        assertEquals(listOf(IVoiceListener.PTT_PRIMING, IVoiceListener.PTT_IDLE), keyings)
        assertEquals(listOf("tx 3 false"), events)
        runMain()
        assertEquals(listOf("tx 3 false", "ptt ${IVoiceListener.PTT_IDLE}"), events, "no face for PRIMING")
        assertNotNull(connection).onServiceDisconnected(null)
        l.onPtt(IVoiceListener.PTT_PRIMING)
        assertEquals(2, keyings.size, "an older listener's state is dropped")
    }

    @Test
    fun `every callback of an older listener is dropped`() {
        val client = client()
        client.bind()
        val old = client.connect(FakePlant())
        assertNotNull(connection).onServiceDisconnected(null)
        val current = client.connect(FakePlant())

        old.onTx(ByteArray(4), false)
        old.onPtt(IVoiceListener.PTT_TALKING)
        old.onPttDevice("old", "AA", true)
        old.onFault(IVoiceListener.FAULT_CAPTURE)
        old.onVox(IVoiceListener.VOX_ARMED)
        runMain()
        assertEquals(emptyList(), events)

        current.onTx(ByteArray(4), true)
        current.onPtt(IVoiceListener.PTT_PERMIT)
        current.onPttDevice("dev", "BB", false)
        current.onFault(IVoiceListener.FAULT_MIC_PERMISSION)
        assertEquals(listOf("tx 4 true"), events) // the frame on the binder thread; the rest waits for main
        runMain()
        assertEquals(listOf("tx 4 true", "ptt 1", "device dev BB false", "fault 1"), events)
    }

    @Test
    fun `a callback waiting for main is dropped when a newer bind came first`() {
        val client = client()
        client.bind()
        val old = client.connect(FakePlant())
        old.onPtt(IVoiceListener.PTT_DENIED)
        old.onFault(IVoiceListener.FAULT_NOT_FOREGROUND)
        assertNotNull(connection).onServiceDisconnected(null)
        client.connect(FakePlant())
        runMain()
        assertEquals(emptyList(), events)
    }

    @Test
    fun `after unbind no callback runs and unbindService runs once`() {
        val client = client()
        client.bind()
        val l = client.connect(FakePlant())
        l.onPtt(IVoiceListener.PTT_TALKING)
        client.unbind()
        client.unbind()
        l.onTx(ByteArray(2), false)
        l.onFault(IVoiceListener.FAULT_CAPTURE)
        runMain()
        assertEquals(emptyList(), events)
        assertEquals(1, unbinds)
    }

    @Test
    fun `a refused attach logs AUDIT service_refused, unbinds and stays unbound`() {
        val client = client()
        client.bind()
        val plant = FakePlant().apply { refuse = true }
        assertNotNull(connection).onServiceConnected(null, plant.binder)
        runMain()
        assertEquals(listOf("E/ODVoice: AUDIT service_refused"), audits())
        assertEquals(1, unbinds)
        assertEquals(listOf(PlantLink.REFUSED), links)
        plant.refuse = false
        client.pttDown(IVoicePlant.INPUT_SCREEN)
        assertEquals(emptyList(), plant.calls)
        assertEquals(1, binds) // no rebind until the plugin reloads
    }

    @Test
    fun `a call made while the attach runs is dropped, never refused`() {
        val client = client()
        client.bind()
        val plant = FakePlant().apply { duringAttach = { client.setCanTalk(true) } } // odvoice-core, meanwhile
        client.connect(plant)
        runMain()
        assertEquals(listOf("attach"), plant.calls)
        assertEquals(listOf(PlantLink.ATTACHED), links)
        assertEquals(emptyList(), audits())
        assertEquals(0, unbinds)
        client.setCanTalk(true)
        assertEquals(listOf("attach", "canTalk true"), plant.calls)
    }

    @Test
    fun `a refusal of a later call never reaches the caller and unbinds`() {
        val client = client()
        client.bind()
        val plant = FakePlant()
        client.connect(plant)
        plant.refuse = true
        client.setCanTalk(false) // throws nothing on the core thread
        client.pttDown(IVoicePlant.INPUT_SCREEN)
        runMain()
        assertEquals(1, unbinds)
        assertEquals(listOf(PlantLink.ATTACHED, PlantLink.REFUSED), links)
        assertEquals(listOf("E/ODVoice: AUDIT service_refused"), audits()) // one refusal, one line
    }

    @Test
    fun `a remote exception with a live binder drops only that call`() {
        val client = client()
        client.bind()
        val plant = FakePlant()
        client.connect(plant)
        plant.failNext = true
        client.pttDown(IVoicePlant.INPUT_SCREEN)
        runMain()
        client.pttUp(IVoicePlant.INPUT_SCREEN)
        assertEquals(listOf("attach", "up screen"), plant.calls)
        assertEquals(listOf(PlantLink.ATTACHED), links)
    }

    @Test
    fun `a remote exception with a dead binder ends the generation`() {
        val client = client()
        client.bind()
        val plant = FakePlant()
        val l = client.connect(plant)
        plant.failNext = true
        plant.binder.alive = false
        client.pttDown(IVoicePlant.INPUT_SCREEN)
        runMain()
        assertEquals(listOf(PlantLink.ATTACHED, PlantLink.UNBOUND), links)
        l.onTx(ByteArray(1), true)
        client.pttUp(IVoicePlant.INPUT_SCREEN)
        assertEquals(emptyList(), events)
        assertEquals(listOf("attach"), plant.calls)
        assertEquals(0, unbinds) // still bound: BIND_AUTO_CREATE connects the restarted service
    }

    @Test
    fun `root A re-sends the last can-talk after every re-attach`() {
        lateinit var rootA: PlantClient
        val mirror = CanTalkMirror { rootA.setCanTalk(it) }
        rootA = client(onLink = { if (it == PlantLink.ATTACHED) mirror.resend() }) // root A posts this to odvoice-core
        rootA.bind()
        val first = FakePlant()
        rootA.connect(first)
        mirror.mirror(true)
        mirror.mirror(true) // unchanged: not sent again
        assertEquals(listOf("attach", "canTalk false", "canTalk true"), first.calls)

        assertNotNull(connection).onServiceDisconnected(null) // the APK process died
        val second = FakePlant()
        rootA.connect(second)
        assertEquals(listOf("attach", "canTalk true"), second.calls)

        mirror.mirror(false)
        assertNotNull(connection).onServiceDisconnected(null)
        val third = FakePlant()
        rootA.connect(third)
        assertEquals(listOf("attach", "canTalk false"), third.calls)
    }

    @Test
    fun `debug pins exactly the SDK development key, release exactly TPP's plugin signer`() {
        val pins = BuildConfig.SERVICE_SIGNERS_SHA256.map(PlantClient::sha256Of)
        // The SDK key is public: never in a release.
        assertContentEquals(PlantClient.sha256Of(if (BuildConfig.DEBUG) SDK_KEY else TPP_PLUGIN), pins.single())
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
    var alive = true

    override fun getInterfaceDescriptor(): String = IVoicePlant.DESCRIPTOR

    override fun pingBinder() = alive

    override fun isBinderAlive() = alive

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
 * it refuses every call but the attach until an attach returned. [duringAttach] runs inside the attach.
 */
private class FakePlant : IVoicePlant {
    val binder = FakeBinder(this)
    val calls = mutableListOf<String>()
    var listener: IVoiceListener? = null
    var refuse = false
    var failNext = false
    var duringAttach: () -> Unit = {}
    val token = kotlin.random.Random.nextBytes(16)
    private var attached = false

    private fun record(call: String) {
        if (refuse || !(attached || call == "attach")) throw SecurityException("voice service caller refused")
        if (failNext) {
            failNext = false
            throw RemoteException()
        }
        calls += call
    }

    override fun asBinder(): IBinder = binder

    override fun attach(l: IVoiceListener?): ByteArray {
        record("attach")
        duringAttach()
        listener = l
        attached = true
        return token
    }

    override fun setCanTalk(canTalk: Boolean) = record("canTalk $canTalk")

    override fun setTones(on: Boolean) = record("tones $on")

    override fun pttDown(inputId: String?) = record("down $inputId")

    override fun pttUp(inputId: String?) = record("up $inputId")

    override fun play(
        session: Int,
        opus: ByteArray?,
        last: Boolean,
    ) = record("play $session ${opus?.size} $last")

    override fun prepare() = record("prepare")

    override fun scanPtt(on: Boolean) = record("scan $on")

    override fun selectPtt(address: String?) = record("select $address")

    override fun setVox(on: Boolean) = record("vox $on")

    override fun setVoxSensitivity(position: Int) = record("sensitivity $position")

    override fun setVolumeKey(on: Boolean) = record("volume key $on")

    override fun setHeadsetTalk(on: Boolean) = record("headset talk $on")
}
