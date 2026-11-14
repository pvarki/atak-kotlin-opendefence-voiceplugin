package fi.opendefence.atak.voice.audio.service

import android.media.AudioManager.ADJUST_RAISE
import android.media.AudioManager.ADJUST_SAME
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import android.util.Log
import fi.opendefence.atak.voice.audio.WARN_EVERY_MS
import fi.opendefence.atak.voice.audio.gatt.PttReader
import fi.opendefence.atak.voice.audio.headset.HeadsetTalk
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_ARM_REFUSED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_CAPTURE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_MIC_PERMISSION
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_NOT_FOREGROUND
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PERMIT
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_ARMED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_NOT_ARMED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_NO_HEADSET
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_OFF
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_PAUSED_MIC
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_WAITING_NET
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_KEY
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_SCREEN
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.MAX_OPUS_BYTES
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.PREPARE_GAP_MS
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_MAX
import fi.opendefence.atak.voice.audio.route.RouteSnapshot
import fi.opendefence.atak.voice.audio.route.ScoLink
import fi.opendefence.atak.voice.audio.tx.INPUT_GATT
import fi.opendefence.atak.voice.audio.tx.INPUT_VOLUME
import fi.opendefence.atak.voice.audio.tx.INPUT_VOX
import fi.opendefence.atak.voice.audio.tx.PttDispatcher
import fi.opendefence.atak.voice.audio.tx.TX_CAP_MS
import fi.opendefence.atak.voice.audio.tx.TxController
import fi.opendefence.atak.voice.audio.tx.TxRig
import fi.opendefence.atak.voice.audio.volume.VolumeKeySession
import fi.opendefence.atak.voice.audio.vox.Vox
import fi.opendefence.atak.voice.audio.vox.VoxPause
import fi.opendefence.atak.voice.audio.vox.VoxPauseMark
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.WIRED_IN
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.WIRED_OUT
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ATAK_UID = 10_123
private const val ATAK_PACKAGE = "com.atakmap.app.civ"
private const val PTT_A = "00:11:22:33:44:55"
private const val PTT_B = "66:77:88:99:AA:BB"

/** The plugin's side of the binder: what the service hands back to it. Every call throws [fail] while it is set. */
internal class FakeListener : IVoiceListener {
    val ptt = mutableListOf<Int>()
    val faults = mutableListOf<Int>()
    val tx = mutableListOf<Pair<List<Byte>, Boolean>>()
    val devices = mutableListOf<Triple<String?, String?, Boolean>>()
    val vox = mutableListOf<Int>()
    var fail: RemoteException? = null

    override fun onTx(
        opus: ByteArray?,
        last: Boolean,
    ) {
        fail?.let { throw it }
        tx += (opus ?: ByteArray(0)).toList() to last
    }

    override fun onPtt(state: Int) {
        fail?.let { throw it }
        ptt += state
    }

    override fun onPttDevice(
        name: String?,
        address: String?,
        connected: Boolean,
    ) {
        fail?.let { throw it }
        devices += Triple(name, address, connected)
    }

    override fun onFault(code: Int) {
        fail?.let { throw it }
        faults += code
    }

    override fun onVox(state: Int) {
        fail?.let { throw it }
        vox += state
    }

    override fun asBinder(): IBinder? = null
}

/**
 * Root B's binder side (plan §2.4, §11.3, §11.5 a and f, §11.8 S8) on the transmit rig: a real TxController and
 * PttDispatcher on the manual clock, the gate on a fake signer check, and the platform calls recorded.
 */
class PlantTest {
    private val rig = TxRig()
    private val scheduler = rig.scheduler
    private val tx = rig.tx
    private var micGranted = true
    private var foregroundAllowed = true
    private var revokeAtStart = false
    private var foregroundStarts = 0
    private var foregroundStops = 0
    private val stopped = mutableListOf<Int>() // stopSelf's start ids
    private var foreign = 0
    private var lastStartId = 0
    private var token: ByteArray? = null // the last attach's
    private var releases = 0
    private var linkWorks = true
    private var listenerAlive = true
    private val deaths = mutableListOf<() -> Unit>()
    private var unlinks = 0
    private val played = mutableListOf<Triple<Int, Int, Boolean>>()
    private var prepared = 0
    private val scans = mutableListOf<Boolean>()
    private val sensitivities = mutableListOf<Int>() // what reached VOX's detector
    private val opened = mutableListOf<String>()
    private val closed = mutableListOf<String>()
    private val adapterStates = mutableListOf<Pair<String, Boolean>>()
    private val gate =
        CallerGate(
            signedBy = { uid, _ -> uid == ATAK_UID },
            packagesOf = { arrayOf(ATAK_PACKAGE) },
            pins = listOf(ByteArray(PIN_BYTES)),
            packages = listOf(ATAK_PACKAGE),
            rejections = RejectionLog { scheduler.now },
        )
    private val dispatcher = PttDispatcher(scheduler, tx::start, tx::stop, tx::warn) { tx.abort(withTone = true) }
    private val voxDir = createTempDirectory("vox").toFile()
    private val voxMark = VoxPauseMark(File(voxDir, "vox-pause"))
    private var headset = false
    private var voxArms = 0
    private var voxEvaluations = 0
    private val volumeSessions = mutableListOf<Int>() // the ids of the volume key's sessions open now
    private val volumeKey =
        VolumeKeySession(
            inCall = { false },
            armed = { tx.foreground },
            watch = {
                val stop: () -> Unit = {}
                stop
            },
            open = { _, id ->
                volumeSessions += id
                val close: () -> Unit = { volumeSessions -= id }
                close
            },
            key = { plant.volume(it) },
            lower = {},
            foreign = {},
        )
    private val headsetReceivers = mutableListOf<Int>() // the ids of the headset talk's receivers open now
    private val headsetTalk =
        HeadsetTalk(
            inCall = { false },
            armed = { tx.foreground },
            open = { _, id ->
                headsetReceivers += id
                val close: () -> Unit = { headsetReceivers -= id }
                close
            },
            key = { plant.headset(it) },
        )
    private val vox: Vox =
        Vox(
            audio = scheduler,
            scoLink = rig.link,
            mark = voxMark,
            devices = {
                voxEvaluations++
                RouteSnapshot(if (headset) listOf(WIRED_IN) else listOf(), WIRED_OUT.takeIf { headset }, null, null)
            },
            armed = { tx.foreground },
            canTalk = { tx.canTalk },
            transmitting = { tx.state != TxController.State.IDLE },
            locked = { false },
            arm = { ++voxArms },
            start = {},
            stop = {},
            releaseHold = {},
            holdMode = {},
            report = { plant.vox(it.code) },
            lockedConnect = {},
            lockedUsbOpen = {},
            switched = {},
            lifted = { _, _ -> },
            release = {},
            onAir = {},
            refusedLockedUsb = {},
        )
    private val plant: Plant =
        Plant(
            audio = scheduler,
            tx = tx,
            vox = vox,
            voxSensitivity = { sensitivities += it },
            volumeKey = volumeKey,
            headsetTalk = headsetTalk,
            dispatcher = dispatcher,
            playback = { session, opus, last -> played += Triple(session, opus.size, last) },
            gate = gate,
            hasMicPermission = { micGranted },
            startForeground = {
                foregroundStarts++
                if (revokeAtStart) micGranted = false
                foregroundAllowed
            },
            stopForeground = { foregroundStops++ },
            stopSelf = { stopped += it },
            foreignStart = { foreign++ },
            linkToDeath = { _, onDeath ->
                if (linkWorks) {
                    deaths += onDeath
                    val unlink: () -> Unit = { unlinks++ }
                    unlink
                } else {
                    null
                }
            },
            alive = { listenerAlive },
            releaseAudio = { releases++ },
            scan = { scans += it },
            openPtt = { address, _ ->
                opened += address
                object : PttReader {
                    override fun close() {
                        closed += address
                    }

                    override fun bluetooth(on: Boolean) {
                        adapterStates += address to on
                    }
                }
            },
            now = { scheduler.now },
            keyUp = { prepared++ },
        )

    init {
        rig.onEnsureForeground = { plant.pressedUnarmed() }
        tx.canTalk = false
        tx.foreground = false // a fresh service: not in the foreground until an attach puts it there
    }

    @BeforeTest
    fun clearLog() = Log.lines.clear()

    @AfterTest
    fun removeVoxMark() {
        voxDir.deleteRecursively()
    }

    /** VOX armed on a wired headset and then paused by a fault on its record: what only a manual press lifts. */
    private fun pauseVox() {
        plant.setVox(true)
        scheduler.runUntilIdle()
        vox.onRoute(WIRED_IN, voxArms)
        vox.onFault()
        assertEquals(VoxPause.MIC, voxMark.read())
    }

    /** What GatedStub does for an attach (the gate commits, then the call carries its generation), then ATAK's arm. */
    private fun attach(l: IVoiceListener = FakeListener()): IVoiceListener {
        token = plant.attach(l, admit())
        scheduler.runUntilIdle()
        arm()
        return l
    }

    /** ATAK's start with the last attach's token, as the platform delivers it. */
    private fun arm() {
        plant.start(token, ++lastStartId)
        scheduler.runUntilIdle()
    }

    private fun admit(): Int = assertNotNull(gate.attach(ATAK_UID))

    private fun attachAndTalk(): FakeListener {
        val l = attach() as FakeListener
        plant.setCanTalk(true)
        plant.pttDown(INPUT_SCREEN)
        scheduler.runUntilIdle()
        assertEquals(TxController.State.PRIMING, tx.state)
        assertEquals(1, rig.capturing, "capture runs for the press")
        return l
    }

    private fun warnings(text: String) = Log.lines.count { it.startsWith("W/") && text in it }

    /** Selects [address] and returns its reader's id, which the BLE cases act as. */
    private fun select(address: String): Int {
        plant.selectPtt(address)
        scheduler.runUntilIdle()
        return plant.readerId.also { assertTrue(it != 0, "no reader opened") }
    }

    /** What every teardown leaves behind. */
    private fun assertTornDown() {
        assertEquals(TxController.State.IDLE, tx.state)
        assertNull(rig.capturing, "capture stopped")
        assertFalse(tx.canTalk)
        assertFalse(tx.foreground)
        assertEquals(1, releases, "the audio is given back")
        assertEquals(1, foregroundStops, "the service leaves the foreground")
        assertFalse(gate.check(ATAK_UID), "the gate is detached")
    }

    @Test
    fun `an arm starts the microphone foreground service, and the attach links the caller's death`() {
        val l = attach() as FakeListener
        assertEquals(1, foregroundStarts)
        assertTrue(tx.foreground)
        assertEquals(1, deaths.size)
        assertEquals(emptyList(), l.faults)
    }

    @Test
    fun `transmit's end lets VOX act on what waited for it`() {
        rig.onPttAlso = { plant.onPtt(it) } // as VoiceService wires TxController's onPtt
        attach()
        plant.setCanTalk(true)
        plant.pttDown(INPUT_SCREEN)
        scheduler.runUntilIdle()
        val atRelease = voxEvaluations
        plant.pttUp(INPUT_SCREEN)
        scheduler.runUntilIdle()
        assertEquals(TxController.State.IDLE, tx.state)
        assertEquals(atRelease + 1, voxEvaluations, "one evaluation, once transmit is idle")
    }

    @Test
    fun `a manual press lifts a VOX pause, screen or BLE, and a re-attach, can-talk or the switch's replay never does`() {
        headset = true
        attach()
        plant.setCanTalk(true)
        scheduler.runUntilIdle()
        pauseVox()
        val again = attach() as FakeListener
        plant.setCanTalk(true)
        plant.setVox(true)
        scheduler.runUntilIdle()
        assertEquals(VoxPause.MIC, voxMark.read())
        assertEquals(listOf(VOX_PAUSED_MIC, VOX_PAUSED_MIC), again.vox, "the attach's report, then the replay's")
        plant.pttDown(INPUT_SCREEN)
        scheduler.runUntilIdle()
        assertNull(voxMark.read())
        plant.pttUp(INPUT_SCREEN)
        scheduler.runUntilIdle()
        pauseVox()
        plant.gatt(select(PTT_A), down = true)
        scheduler.runUntilIdle()
        assertNull(voxMark.read())
    }

    @Test
    fun `a VOX report the listener dropped is sent again at the next switch call`() {
        val l = attach() as FakeListener
        l.fail = DeadObjectException() // a full binder buffer in a live ATAK
        plant.setVox(true)
        scheduler.runUntilIdle()
        l.fail = null
        plant.setVox(true) // the plugin's replay at its next focus
        scheduler.runUntilIdle()
        assertEquals(listOf(VOX_OFF, VOX_NO_HEADSET), l.vox)
    }

    @Test
    fun `VOX's switch acts only while attached, and each attach's listener hears VOX's state`() {
        headset = true
        plant.setVox(true) // no attach yet
        scheduler.runUntilIdle()
        val first = attach() as FakeListener
        plant.setCanTalk(true)
        scheduler.runUntilIdle()
        assertEquals(0, voxArms)
        plant.setVox(true)
        scheduler.runUntilIdle()
        vox.onRoute(WIRED_IN, voxArms)
        assertEquals(listOf(VOX_OFF, VOX_OFF, VOX_ARMED), first.vox, "the attach, the switch while it arms, then ARMED")
        scheduler.execute { plant.unbound(gate.generation) }
        plant.setVox(false) // after the teardown
        scheduler.runUntilIdle()
        val second = attach() as FakeListener
        assertEquals(listOf(VOX_NOT_ARMED, VOX_WAITING_NET), second.vox, "every re-attach: until the arm, then the net")
    }

    @Test
    fun `an attach alone starts no foreground service, and only its own token arms it`() {
        val t = assertNotNull(plant.attach(FakeListener(), admit()))
        scheduler.runUntilIdle()
        assertEquals(0, foregroundStarts, "a bind never carries the while-in-use grant")
        plant.start(null, 1)
        plant.start(ByteArray(t.size), 2)
        plant.start(t.copyOf(t.size - 1), 3)
        scheduler.runUntilIdle()
        assertEquals(0, foregroundStarts)
        assertEquals(3, foreign)
        assertEquals(listOf(1, 2, 3), stopped, "each foreign start is undone")
        plant.start(t, 4)
        scheduler.runUntilIdle()
        assertEquals(1, foregroundStarts)
        assertTrue(tx.foreground)
        assertEquals(listOf(1, 2, 3), stopped, "the arm keeps the service started")
    }

    @Test
    fun `only an arm builds the next burst's encoder, and every end of the attach closes it`() {
        token = plant.attach(FakeListener(), admit())
        scheduler.runUntilIdle()
        assertEquals(emptyList(), rig.encoders, "a bind that never arms builds none")
        arm()
        val first = rig.encoders.single()
        attach() // a re-attach, still armed
        val second = rig.encoders.last()
        assertTrue(first.closed)
        assertTrue(second !== first && !second.closed, "the new attach gets a fresh one")
        scheduler.execute { plant.unbound(gate.generation) } // the last unbind, and VoiceService.onDestroy
        scheduler.runUntilIdle()
        assertTrue(second.closed)
        assertEquals(2, rig.encoders.size, "none is built once the attach is over")
    }

    @Test
    fun `a refused arm builds no encoder`() {
        foregroundAllowed = false
        attach()
        assertEquals(emptyList(), rig.encoders)
    }

    @Test
    fun `every attach has a new token, and an older one arms nothing`() {
        val old = assertNotNull(plant.attach(FakeListener(), admit()))
        val new = assertNotNull(plant.attach(FakeListener(), admit()))
        scheduler.runUntilIdle()
        assertFalse(old.contentEquals(new))
        plant.start(old, 1)
        scheduler.runUntilIdle()
        assertEquals(0, foregroundStarts)
        assertEquals(1, foreign)
        plant.start(new, 2)
        scheduler.runUntilIdle()
        assertEquals(1, foregroundStarts)
    }

    @Test
    fun `an armed service ignores another arm, and the teardown undoes the starts handled so far`() {
        attach()
        arm() // ATAK's window gained focus again
        assertEquals(1, foregroundStarts)
        deaths.single()()
        scheduler.runUntilIdle()
        assertTornDown()
        assertEquals(listOf(2), stopped, "the newest start handled: a newer one keeps the service started")
        arm() // the token died with its attach
        assertEquals(1, foreign)
    }

    @Test
    fun `a press while unarmed reports FAULT_NOT_FOREGROUND and starts nothing`() {
        val l = FakeListener()
        plant.attach(l, admit())
        scheduler.runUntilIdle()
        plant.setCanTalk(true)
        plant.pttDown(INPUT_SCREEN)
        scheduler.runUntilIdle()
        assertEquals(listOf(FAULT_NOT_FOREGROUND), l.faults)
        assertEquals(0, foregroundStarts)
        assertEquals(PTT_DENIED, rig.ptt.last())
    }

    @Test
    fun `the plugin's tone setting reaches transmit only while attached`() {
        tx.tones = false
        plant.setTones(true) // nobody attached: dropped
        scheduler.runUntilIdle()
        assertFalse(tx.tones)
        attach()
        plant.setTones(true)
        scheduler.runUntilIdle()
        assertTrue(tx.tones)
    }

    @Test
    fun `VOX's sensitivity reaches its detector only while attached, and one outside 0 to 100 is refused`() {
        plant.setVoxSensitivity(70) // nobody attached: dropped
        scheduler.runUntilIdle()
        attach()
        listOf(-1, VOX_SENSITIVITY_MAX + 1, Int.MIN_VALUE, Int.MAX_VALUE).forEach(plant::setVoxSensitivity)
        plant.setVoxSensitivity(0)
        plant.setVoxSensitivity(VOX_SENSITIVITY_MAX)
        scheduler.runUntilIdle()
        assertEquals(listOf(0, VOX_SENSITIVITY_MAX), sensitivities)
        assertEquals(1, warnings("VOX sensitivity refused"), "rate-limited")
    }

    /** Volume up on the volume key session, from the system. */
    private fun volumeUp(direction: Int = ADJUST_RAISE) {
        scheduler.execute { volumeKey.adjust(volumeSessions.single(), direction, Process.SYSTEM_UID) }
        scheduler.runUntilIdle()
    }

    @Test
    fun `the volume key's setting acts only while attached, and only from the arm`() {
        plant.setVolumeKey(true) // nobody attached: dropped
        scheduler.runUntilIdle()
        token = plant.attach(FakeListener(), admit())
        scheduler.runUntilIdle()
        plant.setVolumeKey(true)
        scheduler.runUntilIdle()
        assertEquals(emptyList(), volumeSessions, "attached, not armed")
        arm()
        assertEquals(1, volumeSessions.size, "the arm adds it")
        attach() // a re-attach starts with it off until the plugin replays it
        assertEquals(emptyList(), volumeSessions)
    }

    @Test
    fun `the volume key session talks, and the attach's end releases it and removes its session`() {
        attach()
        plant.setCanTalk(true)
        plant.setVolumeKey(true)
        scheduler.runUntilIdle()
        volumeUp()
        assertEquals(TxController.State.PRIMING, tx.state)
        volumeUp(ADJUST_SAME)
        assertEquals(TxController.State.IDLE, tx.state)
        volumeUp()
        scheduler.execute { plant.unbound(gate.generation) }
        scheduler.runUntilIdle()
        assertTornDown()
        assertEquals(emptyList(), volumeSessions)
    }

    @Test
    fun `the volume key's setting going off releases its press`() {
        attach()
        plant.setCanTalk(true)
        plant.setVolumeKey(true)
        scheduler.runUntilIdle()
        volumeUp()
        plant.setVolumeKey(false)
        scheduler.runUntilIdle()
        assertEquals(TxController.State.IDLE, tx.state)
        assertNull(rig.capturing)
        assertEquals(emptyList(), volumeSessions)
    }

    @Test
    fun `voice off removes the volume key session while another bind holds the attach`() {
        attach()
        plant.setCanTalk(true)
        plant.setVolumeKey(true)
        scheduler.runUntilIdle()
        // The plugin's let-go (VoicePlugin): no onUnbind follows while another client of its intent stays bound.
        plant.setCanTalk(false)
        plant.selectPtt(null)
        plant.scanPtt(false)
        scheduler.runUntilIdle()
        assertEquals(1, volumeSessions.size, "only the setting's own off removes it")
        plant.setVolumeKey(false)
        scheduler.runUntilIdle()
        assertEquals(emptyList(), volumeSessions)
    }

    /** The headset's talk button, on its receiver open now. */
    private fun headsetEdge(down: Boolean) {
        scheduler.execute { headsetTalk.edge(headsetReceivers.single(), down) }
        scheduler.runUntilIdle()
    }

    @Test
    fun `the headset talk setting acts only while attached, and only from the arm`() {
        plant.setHeadsetTalk(true) // nobody attached: dropped
        scheduler.runUntilIdle()
        token = plant.attach(FakeListener(), admit())
        scheduler.runUntilIdle()
        plant.setHeadsetTalk(true)
        scheduler.runUntilIdle()
        assertEquals(emptyList(), headsetReceivers, "attached, not armed")
        arm()
        assertEquals(1, headsetReceivers.size, "the arm adds it")
        attach() // a re-attach starts with it off until the plugin replays it
        assertEquals(emptyList(), headsetReceivers)
    }

    @Test
    fun `the headset talk button talks, and the attach's end releases it and removes its receiver`() {
        attach()
        plant.setCanTalk(true)
        plant.setHeadsetTalk(true)
        scheduler.runUntilIdle()
        headsetEdge(down = true)
        assertEquals(TxController.State.PRIMING, tx.state)
        headsetEdge(down = false)
        assertEquals(TxController.State.IDLE, tx.state)
        headsetEdge(down = true)
        scheduler.execute { plant.unbound(gate.generation) }
        scheduler.runUntilIdle()
        assertTornDown()
        assertEquals(emptyList(), headsetReceivers)
    }

    @Test
    fun `the headset talk setting going off releases its press`() {
        attach()
        plant.setCanTalk(true)
        plant.setHeadsetTalk(true)
        scheduler.runUntilIdle()
        headsetEdge(down = true)
        plant.setHeadsetTalk(false)
        scheduler.runUntilIdle()
        assertEquals(TxController.State.IDLE, tx.state)
        assertNull(rig.capturing)
        assertEquals(emptyList(), headsetReceivers)
    }

    @Test
    fun `the headset talk button and the screen hold one burst together`() {
        attach()
        plant.setCanTalk(true)
        plant.setHeadsetTalk(true)
        scheduler.runUntilIdle()
        headsetEdge(down = true)
        plant.pttDown(INPUT_SCREEN)
        scheduler.runUntilIdle()
        headsetEdge(down = false)
        assertEquals(TxController.State.PRIMING, tx.state, "the screen still holds it")
        plant.pttUp(INPUT_SCREEN)
        scheduler.runUntilIdle()
        assertEquals(TxController.State.IDLE, tx.state)
    }

    @Test
    fun `binder calls only post, and the audio thread runs them`() {
        attach()
        plant.setCanTalk(true)
        assertFalse(tx.canTalk, "ran on the binder thread")
        scheduler.runUntilIdle()
        assertTrue(tx.canTalk)
    }

    @Test
    fun `an arm without RECORD_AUDIO reports FAULT_MIC_PERMISSION and starts nothing, nor does a press`() {
        micGranted = false
        val l = attach() as FakeListener
        assertEquals(listOf(FAULT_MIC_PERMISSION), l.faults)
        assertEquals(0, foregroundStarts)
        assertFalse(tx.foreground)
        plant.setCanTalk(true)
        plant.pttDown(INPUT_SCREEN)
        scheduler.runUntilIdle()
        assertEquals(listOf(FAULT_MIC_PERMISSION, FAULT_MIC_PERMISSION), l.faults, "the press tried again")
        assertEquals(PTT_DENIED, rig.ptt.last())
        assertEquals(emptyList(), rig.captures, "capture never started")
        assertEquals(emptyList(), stopped, "the start is left to the platform's timeout (N19)")
    }

    @Test
    fun `a refused arm with the grant reports FAULT_ARM_REFUSED, and the next arm tries again`() {
        foregroundAllowed = false // the platform's background-start or while-in-use rules said no
        val l = attach() as FakeListener
        assertEquals(listOf(FAULT_ARM_REFUSED), l.faults, "not FAULT_MIC_PERMISSION: nothing to ask for")
        assertFalse(tx.foreground)
        foregroundAllowed = true // ATAK is in front again
        arm()
        plant.setCanTalk(true)
        plant.pttDown(INPUT_SCREEN)
        scheduler.runUntilIdle()
        assertTrue(tx.foreground)
        assertEquals(1, rig.capturing)
        assertEquals(listOf(1), stopped, "the refused arm's start is undone, the arm that worked keeps its own")
    }

    @Test
    fun `a refused arm undoes its start before it reports FAULT_ARM_REFUSED, and the attach stays`() {
        foregroundAllowed = false // the service's record is over 10 s old: Android checks the APK's own state
        val faults = mutableListOf<Pair<Int, List<Int>>>() // each fault, with the starts undone when it came
        val l =
            object : IVoiceListener by FakeListener() {
                override fun onFault(code: Int) {
                    faults += code to stopped.toList()
                }
            }
        attach(l)
        assertEquals(listOf(FAULT_ARM_REFUSED to listOf(1)), faults, "the plugin's rebind must find no start left")
        assertEquals(0, foreign)
        assertTrue(gate.check(ATAK_UID), "only the start went: the attach and its death link stay")
        assertEquals(0, unlinks)
    }

    @Test
    fun `a refused arm after the grant went reports FAULT_MIC_PERMISSION`() {
        foregroundAllowed = false
        revokeAtStart = true
        val l = attach() as FakeListener
        assertEquals(listOf(FAULT_MIC_PERMISSION), l.faults)
        assertFalse(tx.foreground)
        assertEquals(listOf(1), stopped, "the refused arm's start is undone")
    }

    @Test
    fun `only the screen and key ids reach the dispatcher, with a rate-limited warning`() {
        attach()
        plant.setCanTalk(true)
        listOf(INPUT_GATT, INPUT_VOX, INPUT_VOLUME, "f3b1c9e2-0000-4000-8000-000000000000", null, "", "SCREEN").forEach {
            plant.pttDown(it)
            plant.pttUp(it)
        }
        scheduler.runUntilIdle()
        assertEquals(TxController.State.IDLE, tx.state)
        assertEquals(emptyList(), rig.captures)
        assertEquals(emptyList(), rig.ptt)
        assertEquals(1, warnings("PTT input id refused"))
        assertTrue(Log.lines.none { INPUT_GATT in it }, "the caller's string is never logged")
        scheduler.advance(WARN_EVERY_MS)
        plant.pttDown(INPUT_GATT)
        assertEquals(2, warnings("PTT input id refused"))

        plant.pttDown(INPUT_SCREEN)
        plant.pttDown(INPUT_KEY)
        plant.pttUp(INPUT_KEY)
        scheduler.runUntilIdle()
        assertEquals(1, rig.capturing, "releasing the key never releases the screen")
        plant.pttUp(INPUT_SCREEN)
        scheduler.runUntilIdle()
        assertNull(rig.capturing)
    }

    @Test
    fun `play drops a packet over MAX_OPUS_BYTES before the playback queue, with a rate-limited warning`() {
        attach()
        plant.play(1, ByteArray(MAX_OPUS_BYTES + 1), false)
        plant.play(1, null, false)
        plant.play(1, ByteArray(64 * 1024), false)
        plant.play(2, ByteArray(MAX_OPUS_BYTES), false)
        plant.play(2, ByteArray(0), true) // the terminator
        assertEquals(listOf(Triple(2, MAX_OPUS_BYTES, false), Triple(2, 0, true)), played)
        assertEquals(1, warnings("voice packet over"))
    }

    @Test
    fun `prepare passes one key-up per PREPARE_GAP_MS from every caller together, attached or not`() {
        plant.prepare()
        plant.prepare()
        assertEquals(1, prepared)
        scheduler.advance(PREPARE_GAP_MS - 1L)
        plant.prepare()
        assertEquals(1, prepared)
        scheduler.advance(1)
        plant.prepare()
        assertEquals(2, prepared)
    }

    @Test
    fun `setCanTalk false mid-transmit ends it with the deny tone`() {
        attachAndTalk()
        plant.setCanTalk(false)
        scheduler.runUntilIdle()
        assertEquals(PTT_DENIED, rig.ptt.last())
        assertNull(rig.capturing)
    }

    @Test
    fun `the attached caller's death stops transmit, gives the audio back and leaves the foreground`() {
        val l = attachAndTalk()
        deaths.single()() // a binder thread
        scheduler.runUntilIdle()
        assertTornDown()
        assertEquals(1, unlinks)
        plant.onPtt(PTT_PERMIT)
        assertEquals(emptyList(), l.ptt, "a dead listener hears nothing more")
    }

    @Test
    fun `a death releases transmit's SCO at once, with no cool-down`() {
        rig.scoNeeded = true // an HFP headset
        attach()
        plant.setCanTalk(true)
        plant.pttDown(INPUT_SCREEN)
        scheduler.runUntilIdle()
        rig.sco.comeUp()
        assertEquals(TxController.State.PRIMING, tx.state)
        assertEquals(1, rig.link.holdersCount())
        deaths.single()()
        scheduler.runUntilIdle()
        assertEquals(0, rig.link.holdersCount())
        assertEquals(ScoLink.State.DISCONNECTED, rig.link.state)
    }

    @Test
    fun `a death from an older attach changes nothing`() {
        attach()
        attach() // the plugin re-attached from the same UID
        assertEquals(1, unlinks, "the first listener's link is dropped")
        deaths[0]()
        scheduler.runUntilIdle()
        assertEquals(0, releases)
        assertTrue(gate.check(ATAK_UID))
        assertTrue(tx.foreground)
        deaths[1]()
        scheduler.runUntilIdle()
        assertEquals(1, releases)
    }

    @Test
    fun `the last unbind stops everything as a death does`() {
        attachAndTalk()
        val generation = gate.generation // read on the main thread in onUnbind
        scheduler.execute { plant.unbound(generation) }
        scheduler.runUntilIdle()
        assertTornDown()
        deaths.single()() // the death notice after the unbind finds nothing to do
        scheduler.runUntilIdle()
        assertEquals(1, releases)
    }

    /** After a teardown, a new attach and a press on [id]: transmit must start, with nothing left held. */
    private fun assertNextAttachTalks(id: String = INPUT_SCREEN) {
        scheduler.advance(1_000) // past every cool-down and refractory time
        attach()
        plant.setCanTalk(true)
        plant.pttDown(id)
        scheduler.runUntilIdle()
        assertEquals(TxController.State.PRIMING, tx.state, "the press was ignored: an input outlived the teardown")
    }

    @Test
    fun `a press held at death does not survive into the next attach`() {
        attachAndTalk()
        deaths.single()()
        scheduler.runUntilIdle()
        assertNextAttachTalks()
    }

    @Test
    fun `a press held at the last unbind does not survive into the next attach`() {
        attachAndTalk()
        val generation = gate.generation
        scheduler.execute { plant.unbound(generation) }
        scheduler.runUntilIdle()
        assertNextAttachTalks()
    }

    @Test
    fun `an input locked out by the cap does not stay locked out into the next attach`() {
        attachAndTalk()
        scheduler.advance(TX_CAP_MS) // the cap: the held screen id is locked out until its own up
        assertEquals(TxController.State.IDLE, tx.state)
        deaths.single()()
        scheduler.runUntilIdle()
        assertNextAttachTalks()
    }

    /** The same UID attaches again with no death or unbind before it, then presses: transmit must start. */
    private fun assertReattachTalks() {
        attach()
        scheduler.advance(1_000) // past the refractory time of the abort that the re-attach ran
        plant.setCanTalk(true)
        plant.pttDown(INPUT_SCREEN)
        scheduler.runUntilIdle()
        assertEquals(TxController.State.PRIMING, tx.state, "the press was ignored: an input outlived the re-attach")
    }

    @Test
    fun `a press held at a re-attach does not survive into it`() {
        attachAndTalk()
        assertReattachTalks()
    }

    @Test
    fun `an input locked out by the cap does not stay locked out across a re-attach`() {
        attachAndTalk()
        scheduler.advance(TX_CAP_MS)
        assertEquals(TxController.State.IDLE, tx.state)
        assertReattachTalks()
    }

    @Test
    fun `a listener that is dead at attach is torn down at once`() {
        linkWorks = false
        attach()
        assertEquals(1, releases)
        assertEquals(1, foregroundStops)
        assertEquals(0, foregroundStarts)
        assertFalse(gate.check(ATAK_UID))
    }

    @Test
    fun `every attach starts with can-talk false until the plugin sends it`() {
        attach()
        plant.setCanTalk(true)
        scheduler.runUntilIdle()
        attach()
        assertFalse(tx.canTalk)
    }

    @Test
    fun `callbacks go to the attached listener only`() {
        plant.onPtt(PTT_PERMIT) // nobody attached: dropped
        val l = attach() as FakeListener
        plant.onPtt(PTT_PERMIT)
        plant.onTx(byteArrayOf(7), false)
        plant.fault(FAULT_CAPTURE)
        assertEquals(listOf(PTT_PERMIT), l.ptt)
        assertEquals(listOf(listOf<Byte>(7) to false), l.tx)
        assertEquals(listOf(FAULT_CAPTURE), l.faults)
    }

    @Test
    fun `transmit's frames reach the plugin through the listener`() {
        val l = attach() as FakeListener
        plant.onTx(byteArrayOf(1, 2), false)
        plant.onTx(ByteArray(0), true)
        assertContentEquals(listOf(listOf<Byte>(1, 2) to false, emptyList<Byte>() to true), l.tx)
    }

    @Test
    fun `an attach without a listener gets no token, starts nothing and leaves the gate detached`() {
        assertNull(plant.attach(null, admit()))
        scheduler.runUntilIdle()
        assertEquals(0, foregroundStarts)
        assertEquals(0, deaths.size)
        assertFalse(gate.check(ATAK_UID))
        assertEquals(1, warnings("attach without a listener"))
    }

    @Test
    fun `an attach without a listener ends the attach before it, whose death link is stale now`() {
        attachAndTalk()
        plant.attach(null, admit()) // the attached UID again: a new generation
        scheduler.runUntilIdle()
        assertTornDown()
        assertEquals(1, unlinks)
        deaths.single()() // ATAK dies later: nothing is left to tear down
        scheduler.runUntilIdle()
        assertEquals(1, releases)
    }

    @Test
    fun `a DeadObjectException from a live listener drops that call only, with a rate-limited warning`() {
        val l = attach() as FakeListener
        l.fail = DeadObjectException() // a full binder buffer in a live ATAK
        plant.onTx(byteArrayOf(1), false)
        plant.onPtt(PTT_PERMIT)
        assertTrue(gate.check(ATAK_UID), "the gate stays attached")
        assertTrue(tx.foreground)
        assertEquals(0, releases)
        assertEquals(1, warnings("listener call dropped"))
        scheduler.advance(WARN_EVERY_MS)
        l.fail = RemoteException()
        plant.onPtt(PTT_PERMIT)
        assertEquals(1, warnings("listener call failed"))
        l.fail = null
        plant.onPtt(PTT_PERMIT)
        assertEquals(listOf(PTT_PERMIT), l.ptt, "later calls still arrive")
    }

    @Test
    fun `a DeadObjectException from a dead listener is its death`() {
        val l = attachAndTalk()
        listenerAlive = false
        l.fail = DeadObjectException()
        plant.onTx(byteArrayOf(1), false)
        scheduler.runUntilIdle()
        assertTornDown()
    }

    @Test
    fun `an unbind of an older attach leaves the newer attach in place`() {
        attachAndTalk()
        val unboundAt = gate.generation // ATAK unbound; onUnbind read this on the main thread
        val l = attach() // ATAK rebound and attached before the audio thread ran the unbind
        scheduler.execute { plant.unbound(unboundAt) }
        scheduler.runUntilIdle()
        assertTrue(gate.check(ATAK_UID), "the new attach was detached by the older unbind")
        assertTrue(tx.foreground)
        assertEquals(0, releases)
        plant.onPtt(PTT_PERMIT)
        assertEquals(listOf(PTT_PERMIT), (l as FakeListener).ptt, "the new listener is attached")
        scheduler.execute { plant.unbound(gate.generation) } // its own unbind
        scheduler.runUntilIdle()
        assertTornDown()
    }

    @Test
    fun `an older unbind queued before the newer attach's task leaves that attach in place`() {
        attachAndTalk()
        val unboundAt = gate.generation
        scheduler.execute { plant.unbound(unboundAt) } // queued first
        plant.attach(FakeListener(), admit())
        scheduler.runUntilIdle()
        assertTrue(gate.check(ATAK_UID))
        assertTrue(tx.foreground)
        assertEquals(2, deaths.size, "the new listener is linked")
        deaths[1]() // and its death still tears down
        scheduler.runUntilIdle()
        assertTornDown()
    }

    @Test
    fun `an attach whose generation was unbound before its task ran starts nothing`() {
        val generation = admit() // the rebind's attach passed the gate, then onUnbind read its generation
        scheduler.execute { plant.unbound(generation) }
        plant.attach(FakeListener(), generation)
        scheduler.runUntilIdle()
        assertEquals(0, foregroundStarts, "a microphone foreground service on a detached gate")
        assertEquals(0, deaths.size)
        assertFalse(gate.check(ATAK_UID))
    }

    @Test
    fun `binder calls admitted just before a death do nothing after the teardown`() {
        attach()
        deaths.single()() // the death's task runs first
        plant.setCanTalk(true) // each passed the gate before the death
        plant.pttDown(INPUT_SCREEN)
        scheduler.runUntilIdle()
        assertFalse(tx.canTalk)
        assertEquals(emptyList(), rig.ptt, "the press reached transmit")
        assertEquals(1, foregroundStarts, "only the arm started the foreground service")
        assertEquals(1, foregroundStops)
    }

    @Test
    fun `a press with nobody attached starts no foreground service`() {
        scheduler.execute { dispatcher.down(INPUT_KEY) } // an input of the APK's own
        scheduler.runUntilIdle()
        assertEquals(0, foregroundStarts)
        assertEquals(PTT_DENIED, rig.ptt.single())
        assertEquals(emptyList(), rig.captures)
    }

    @Test
    fun `a dead listener found inside transmit is torn down after the transmit call returns`() {
        rig.scoNeeded = true // an HFP headset: the deny waits for SCO
        rig.onPttAlso = { plant.onPtt(it) } // as VoiceService wires TxController's onPtt
        val l = attach() as FakeListener
        listenerAlive = false
        l.fail = DeadObjectException() // ATAK died; its death notice has not run yet
        plant.pttDown(INPUT_SCREEN) // can-talk false: the deny reports PTT_DENIED to the dead listener
        scheduler.runUntilIdle()
        assertEquals(TxController.State.IDLE, tx.state)
        assertEquals(0, rig.link.holdersCount(), "SCO held after the teardown")
        assertFalse(gate.check(ATAK_UID))
        assertEquals(1, releases)
    }

    // PTT devices (plan §7 S11, §11.8).

    @Test
    fun `only the selected address is opened, and a new selection closes the old reader first`() {
        attach()
        plant.selectPtt(PTT_A)
        scheduler.runUntilIdle()
        assertEquals(listOf(PTT_A), opened)
        plant.selectPtt(PTT_A) // the plugin's re-send after a re-attach of the same service
        scheduler.runUntilIdle()
        assertEquals(listOf(PTT_A), opened, "the open reader stays")
        plant.selectPtt(PTT_B)
        scheduler.runUntilIdle()
        assertEquals(listOf(PTT_A, PTT_B), opened)
        assertEquals(listOf(PTT_A), closed)
        plant.selectPtt(null)
        scheduler.runUntilIdle()
        assertEquals(listOf(PTT_A, PTT_B), closed)
        assertEquals(listOf(PTT_A, PTT_B), opened)
    }

    @Test
    fun `an address not in the platform's form opens nothing, with a rate-limited warning`() {
        attach()
        listOf("00:11:22:33:44:5g", "00:11:22:33:44:55:66", "", "aa:bb:cc:dd:ee:ff", "00-11-22-33-44-55").forEach(plant::selectPtt)
        scheduler.runUntilIdle()
        assertEquals(emptyList(), opened)
        assertEquals(1, warnings("PTT device address refused"))
        assertTrue(Log.lines.none { "00:11" in it || "aa:bb" in it }, "the caller's string is never logged")
    }

    @Test
    fun `a scan opens nothing, and what it finds reaches the plugin`() {
        val l = attach() as FakeListener
        plant.scanPtt(true)
        scheduler.runUntilIdle()
        assertEquals(listOf(false, true), scans, "the attach stops any scan first")
        scheduler.execute { plant.pttFound("ptt", PTT_A) }
        scheduler.runUntilIdle()
        assertEquals(emptyList(), opened)
        assertEquals(listOf(Triple<String?, String?, Boolean>("ptt", PTT_A, false)), l.devices)
    }

    @Test
    fun `the selected device's link reaches the plugin, and a found device shows connected only while linked`() {
        val l = attach() as FakeListener
        val a = select(PTT_A)
        plant.gattLink(a, true)
        plant.gattLink(a + 1, true) // no open reader's: dropped
        plant.gattLink(0, true)
        scheduler.runUntilIdle()
        scheduler.execute {
            plant.pttFound("a", PTT_A)
            plant.pttFound("b", PTT_B)
        }
        plant.gattLink(a, false)
        scheduler.runUntilIdle()
        assertEquals(
            listOf<Triple<String?, String?, Boolean>>(
                Triple(null, PTT_A, true),
                Triple("a", PTT_A, true),
                Triple("b", PTT_B, false),
                Triple(null, PTT_A, false),
            ),
            l.devices,
        )
    }

    @Test
    fun `an edge only from the selected device reaches transmit`() {
        attach()
        plant.setCanTalk(true)
        plant.gatt(0, true) // nothing selected yet
        plant.gatt(1, true)
        scheduler.runUntilIdle()
        assertEquals(emptyList(), rig.captures)
        val a = select(PTT_A)
        plant.gatt(a + 1, true) // another reader's
        scheduler.runUntilIdle()
        assertEquals(emptyList(), rig.captures)
        plant.gatt(a, true)
        scheduler.runUntilIdle()
        assertEquals(1, rig.capturing)
        plant.gatt(a, false)
        scheduler.runUntilIdle()
        assertNull(rig.capturing)
    }

    @Test
    fun `a binder release of the BLE id during a BLE hold changes nothing`() {
        attach()
        plant.setCanTalk(true)
        val a = select(PTT_A)
        plant.gatt(a, true)
        scheduler.runUntilIdle()
        assertEquals(1, rig.capturing)
        listOf(INPUT_GATT, INPUT_SCREEN, INPUT_KEY).forEach(plant::pttUp)
        scheduler.runUntilIdle()
        assertEquals(1, rig.capturing, "the binder released a BLE hold")
        plant.gatt(a, false)
        scheduler.runUntilIdle()
        assertNull(rig.capturing)
    }

    @Test
    fun `a lost link releases a BLE hold, and only it`() {
        attach()
        plant.setCanTalk(true)
        val a = select(PTT_A)
        plant.gattLink(a, true)
        plant.pttDown(INPUT_SCREEN)
        plant.gatt(a, true)
        scheduler.runUntilIdle()
        plant.gattLink(a, false)
        scheduler.runUntilIdle()
        assertEquals(1, rig.capturing, "the screen is still held")
        plant.pttUp(INPUT_SCREEN)
        scheduler.runUntilIdle()
        assertNull(rig.capturing, "the BLE hold outlived its link")
    }

    @Test
    fun `a new selection releases the old device's hold`() {
        attach()
        plant.setCanTalk(true)
        val a = select(PTT_A)
        plant.gatt(a, true)
        scheduler.runUntilIdle()
        assertEquals(1, rig.capturing)
        val b = select(PTT_B)
        assertNull(rig.capturing)
        plant.gatt(a, false) // the old reader's late release finds nothing
        scheduler.advance(1_000) // past the refractory time
        plant.gatt(b, true)
        scheduler.runUntilIdle()
        assertNotNull(rig.capturing, "the new device presses afresh")
    }

    @Test
    fun `an edge a closed reader queued does nothing, even when the same address is selected again`() {
        attach()
        plant.setCanTalk(true)
        val old = select(PTT_A)
        // The old reader's notification task ran on the audio thread while both selections waited behind it: its edge
        // is queued after them.
        plant.selectPtt(null)
        plant.selectPtt(PTT_A)
        plant.gatt(old, true)
        plant.gattLink(old, false)
        scheduler.runUntilIdle()
        assertEquals(listOf(PTT_A, PTT_A), opened)
        assertEquals(listOf(PTT_A), closed)
        assertTrue(plant.readerId != old)
        assertEquals(emptyList(), rig.captures, "the closed reader's down pressed for the new one")
        plant.gatt(plant.readerId, true)
        scheduler.runUntilIdle()
        assertEquals(1, rig.capturing, "the new reader presses")
    }

    @Test
    fun `the adapter's state goes to the open reader only`() {
        attach()
        plant.bluetooth(false) // no reader yet
        scheduler.runUntilIdle()
        select(PTT_A)
        plant.bluetooth(false)
        plant.bluetooth(true)
        scheduler.runUntilIdle()
        plant.selectPtt(null)
        plant.bluetooth(false)
        scheduler.runUntilIdle()
        assertEquals(listOf(PTT_A to false, PTT_A to true), adapterStates)
    }

    @Test
    fun `Bluetooth off ends the scan, so the next scan is new`() {
        attach()
        plant.scanPtt(true)
        plant.bluetooth(true)
        scheduler.runUntilIdle()
        assertEquals(listOf(false, true), scans, "on leaves the scan")
        plant.bluetooth(false)
        scheduler.runUntilIdle()
        assertEquals(listOf(false, true, false), scans)
        plant.scanPtt(true)
        scheduler.runUntilIdle()
        assertEquals(listOf(false, true, false, true), scans)
    }

    @Test
    fun `the teardown stops the scan and closes the reader, and the device's edges do nothing after it`() {
        attach()
        plant.setCanTalk(true)
        val a = select(PTT_A)
        plant.scanPtt(true)
        plant.gatt(a, true)
        scheduler.runUntilIdle()
        scheduler.execute { plant.unbound(gate.generation) }
        scheduler.runUntilIdle()
        assertTornDown()
        assertEquals(listOf(PTT_A), closed)
        assertEquals(false, scans.last())
        assertEquals(0, plant.readerId)
        plant.gatt(a, true)
        scheduler.runUntilIdle()
        assertNull(rig.capturing)
    }

    @Test
    fun `selections and scans made before an attach do nothing`() {
        plant.selectPtt(PTT_A)
        plant.scanPtt(true)
        scheduler.runUntilIdle()
        assertEquals(emptyList(), opened)
        assertEquals(emptyList(), scans)
    }

    @Test
    fun `after ATAK's teardown with another client still bound, a BLE down gives the deny tone and never captures`() {
        attach()
        plant.setCanTalk(true)
        val a = select(PTT_A)
        plant.setCanTalk(false) // ATAK's teardown, step 3 without the device step; the other client keeps onUnbind away
        plant.gatt(a, true)
        scheduler.runUntilIdle()
        assertEquals(PTT_DENIED, rig.ptt.last())
        assertEquals(emptyList(), rig.captures)
    }
}
