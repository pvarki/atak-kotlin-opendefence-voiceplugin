package fi.opendefence.atak.voice.audio.service

import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import fi.opendefence.atak.voice.audio.BuildConfig
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_MIC_PERMISSION
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PERMIT
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PRIMING
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_ARMED
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_KEY
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_SCREEN
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.MAX_OPUS_BYTES
import fi.opendefence.atak.voice.audio.ipc.PLANT_ACTION
import fi.opendefence.atak.voice.audio.ipc.PLANT_SERVICE
import fi.opendefence.atak.voice.audio.tx.INPUT_GATT
import fi.opendefence.atak.voice.audio.tx.INPUT_VOX
import fi.opendefence.atak.voice.audio.tx.REFRACTORY_COLD_MS
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * A PTT device address with no device behind it: its reader's connect does not finish within a test, so nothing but
 * the test reports an edge or a link for it.
 */
private const val PTT_ADDRESS = "00:11:22:33:44:55"

/** How much longer than the refractory a test waits before its next press. */
private const val REFRACTORY_MARGIN_MS = 100L

/**
 * The voice service on a device (plan §11.8 S8; the owner runs these). Which cases run depends on the test APK's
 * signer: with the takDebugKey settings it is the SDK development key, the debug pin, and the attached-caller cases
 * run; with the platform debug key (no settings, or -PforeignTestSigner=true) the service refuses this caller, and
 * the foreign-signer case runs. Against the release build type (-PreleaseCandidateTest=true) the SDK-signed test APK
 * must be refused: there the foreign-signer case and the release case fail instead of skipping. Every case that attaches grants RECORD_AUDIO first, so none depends on the order the
 * cases run in; the case without it runs only with the noMic argument. Each run skips the others' cases with a
 * message that says why: take all of them (README).
 */
@RunWith(AndroidJUnit4::class)
class VoiceServiceTest {
    private val rig = ServiceRig()
    private val listener = RecordingListener()

    @After
    fun unbind() {
        rig.close()
        rig.awaitStopped()
    }

    private fun plant(): IVoicePlant = checkNotNull(rig.bind().await()) { "no binder" }

    /** The plant behind [plant], in this process: the BLE PTT cases act as the selected device's reader through it. */
    private fun local(plant: IVoicePlant): Plant = (plant.asBinder() as VoiceService.PlantBinder).plant

    /** Selects the BLE PTT device through [plant] and returns its reader's id, which the BLE cases act as. */
    private fun selectReader(plant: IVoicePlant): Int {
        val p = local(plant)
        val before = p.readerId // ids only grow; an attach sets 0
        plant.selectPtt(PTT_ADDRESS)
        assertTrue("no PTT reader opened", rig.within { p.readerId > before })
        return p.readerId
    }

    /**
     * The next PTT state the listener hears other than PRIMING, which a permitted press reports first (its key-up);
     * null when none comes within [WAIT_MS].
     */
    private fun nextPttPastPriming(): Int? {
        val end = SystemClock.elapsedRealtime() + WAIT_MS
        while (true) {
            val left = end - SystemClock.elapsedRealtime()
            if (left <= 0) return null
            val state = listener.ptt.poll(left, TimeUnit.MILLISECONDS) ?: return null
            if (state != PTT_PRIMING) return state
        }
    }

    /** A press on the screen with can-talk true, after an attach and its arm: the plugin's ordinary talk. */
    private fun attachAndPress(plant: IVoicePlant) {
        rig.arm(plant.attach(listener))
        plant.setCanTalk(true)
        plant.pttDown(INPUT_SCREEN)
    }

    @Test
    fun aCallerSignedWithAnotherKeyIsRefusedOnEveryCall() {
        if (releaseCandidateRun()) {
            assertFalse("the release pins accept this test APK", rig.pinned)
        } else {
            assumeFalse("the test APK is signed with a pinned key", rig.pinned)
        }
        val plant = plant()
        assertThrows(SecurityException::class.java) { plant.attach(listener) }
        assertThrows(SecurityException::class.java) { plant.setCanTalk(true) }
        assertThrows(SecurityException::class.java) { plant.setTones(true) }
        assertThrows(SecurityException::class.java) { plant.setVox(true) }
        assertThrows(SecurityException::class.java) { plant.setVoxSensitivity(50) }
        assertThrows(SecurityException::class.java) { plant.setVolumeKey(true) }
        assertThrows(SecurityException::class.java) { plant.setHeadsetTalk(true) }
        assertThrows(SecurityException::class.java) { plant.pttDown(INPUT_SCREEN) }
        assertThrows(SecurityException::class.java) { plant.pttUp(INPUT_SCREEN) }
        assertThrows(SecurityException::class.java) { plant.scanPtt(true) }
        assertThrows(SecurityException::class.java) { plant.selectPtt(null) }
        plant.play(1, ByteArray(10), false) // one-way: dropped without an exception
        assertThrows(SecurityException::class.java) { plant.attach(listener) } // and the service carries on
        assertFalse(rig.recording)
    }

    @Test
    fun theReleaseBuildRefusesTheSdkSignedTestApk() {
        assumeTrue("runs with -PreleaseCandidateTest=true only (README)", releaseCandidateRun())
        assertEquals("not the release build type", "release", BuildConfig.BUILD_TYPE)
        val sdkKey = checkNotNull(sdkKeyArgument()) { "no SDK key digest: run with -PreleaseCandidateTest=true" }
        assertTrue("the test APK is not SDK-signed: add the takDebugKey settings", rig.signedWith(sdkKey))
        assertFalse("the release pins accept the SDK-signed test APK", rig.pinned)
    }

    @Test
    fun attachWithoutRecordAudioReportsTheFaultAndDoesNotCrash() {
        assumeTrue("runs with noMic=true only (README)", noMicRun())
        assertTrue("the noMic run needs the takDebugKey settings", rig.pinned)
        assertFalse("RECORD_AUDIO is granted: run on a fresh install", rig.micGranted)
        val plant = plant()
        plant.attach(listener) // the plugin arms only with the grant (Plant), so this attach stays out of the foreground
        plant.setCanTalk(true)
        plant.pttDown(INPUT_SCREEN) // a press out of the foreground reports the missing grant
        assertEquals(FAULT_MIC_PERMISSION, listener.faults.poll(WAIT_MS, TimeUnit.MILLISECONDS))
        assertEquals(PTT_DENIED, listener.ptt.poll(WAIT_MS, TimeUnit.MILLISECONDS))
        plant.pttUp(INPUT_SCREEN)
        plant.setCanTalk(false) // the service still answers
    }

    /** True once VOX reports ARMED: a qualifying headset, connected while the phone was unlocked. */
    private fun voxArmed(): Boolean {
        val end = SystemClock.elapsedRealtime() + WAIT_MS
        while (SystemClock.elapsedRealtime() < end) {
            if (listener.vox.poll(end - SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS) == VOX_ARMED) return true
        }
        return false
    }

    /** True once nothing records, polling every 10 ms for at most [ms]. */
    private fun recordClosedWithin(ms: Long): Boolean {
        val end = SystemClock.elapsedRealtime() + ms
        while (rig.recording) {
            if (SystemClock.elapsedRealtime() >= end) return false
            SystemClock.sleep(10)
        }
        return true
    }

    @Test
    fun voxRecordClosesWithin100msOfEachDisarm() {
        assumeTrue(rig.pinned)
        rig.grantMic()
        val plant = plant()
        rig.arm(plant.attach(listener))
        val disarms =
            listOf<Pair<String, () -> Unit>>(
                "setVox(false)" to { plant.setVox(false) },
                "setCanTalk(false)" to { plant.setCanTalk(false) },
                "the notification's Pause" to { checkNotNull(voxPauseHook).invoke() },
                "the unbind" to { rig.close() },
            )
        for ((name, disarm) in disarms) {
            plant.setVox(false) // lifts the Pause's pause
            plant.setCanTalk(true)
            plant.setVox(true)
            assumeTrue("needs a qualifying headset, connected while unlocked (README)", voxArmed())
            disarm()
            assertTrue("the armed record outlived $name by 100 ms", recordClosedWithin(100))
        }
    }

    @Test
    fun otherInputIdsChangeNothing() {
        assumeTrue(rig.pinned)
        rig.grantMic()
        val plant = plant()
        plant.attach(listener)
        plant.setCanTalk(true)
        listOf(INPUT_GATT, INPUT_VOX, UUID.randomUUID().toString(), "").forEach {
            plant.pttDown(it)
            plant.pttUp(it)
        }
        assertNull("a foreign id reached transmit", listener.ptt.poll(500, TimeUnit.MILLISECONDS))
        assertFalse(rig.recording)
        plant.pttDown(INPUT_SCREEN) // the control: the screen id does reach transmit
        assertNotNull(listener.ptt.poll(WAIT_MS, TimeUnit.MILLISECONDS))
        plant.pttUp(INPUT_SCREEN)
    }

    @Test
    fun anOversizedPlayIsDroppedAndTheServiceCarriesOn() {
        assumeTrue(rig.pinned)
        rig.grantMic() // as every attaching case (the class)
        val plant = plant()
        plant.attach(listener)
        plant.play(1, ByteArray(MAX_OPUS_BYTES + 1), false) // dropped before AudioPlayback (PlantTest shows where)
        plant.play(1, ByteArray(64 * 1024), true)
        plant.setCanTalk(false) // a later call is served
        assertNull(listener.faults.poll(500, TimeUnit.MILLISECONDS))
    }

    @Test
    fun unbindStopsCapture() {
        assumeTrue("the test APK is not signed with a pinned key", rig.pinned)
        rig.grantMic()
        val connection = rig.bind()
        attachAndPress(checkNotNull(connection.await()))
        assertTrue("capture never started", rig.within { rig.recording })
        connection.unbind()
        assertTrue("capture outlived the unbind", rig.within { !rig.recording })
    }

    @Test
    fun aSecondClientStaysBoundThroughAtaksTeardownAndCaptureNeverStarts() {
        assumeTrue("the test APK is not signed with a pinned key", rig.pinned)
        rig.grantMic()
        val atak = rig.bind()
        val plugin = checkNotNull(atak.await())
        val squatter = checkNotNull(rig.bind().await()) // a second app; another UID would fail the gate as well
        plugin.attach(listener)
        plugin.setCanTalk(true)
        plugin.setCanTalk(false) // ATAK's teardown (plan §11.5 f, step 3), then its unbind
        atak.unbind()
        squatter.pttDown(INPUT_SCREEN) // onUnbind never ran: the squatter keeps the service alive
        assertEquals(PTT_DENIED, listener.ptt.poll(WAIT_MS, TimeUnit.MILLISECONDS))
        assertFalse("capture started without can-talk", rig.recording)
        squatter.pttUp(INPUT_SCREEN)
    }

    @Test
    fun anUnbindOfAnotherIntentLeavesTheAttachInPlace() {
        assumeTrue("the test APK is not signed with a pinned key", rig.pinned)
        rig.grantMic()
        val plant = plant()
        rig.arm(plant.attach(listener))
        plant.setCanTalk(true)
        // Another app's binds: each intent differs from the plugin's, so each has its own bind record and onUnbind.
        val others =
            listOf(
                Intent(PLANT_ACTION).addCategory("x").setClassName(rig.context, PLANT_SERVICE),
                Intent().setClassName(rig.context, PLANT_SERVICE), // no action: no binder, but an unbind all the same
            ).map { rig.bind(intent = it) }
        SystemClock.sleep(500) // the binds reach the service
        others.forEach { it.unbind() }
        SystemClock.sleep(500) // and so would their onUnbind's teardown
        plant.pttDown(INPUT_SCREEN) // the gate still knows the attached caller: no SecurityException
        assertEquals("transmit was torn down", PTT_PERMIT, nextPttPastPriming())
        plant.pttUp(INPUT_SCREEN)
    }

    @Test
    fun everyUnloadEndsTheAttachWhileAnotherBindKeepsTheServiceAlive() {
        assumeTrue("the test APK is not signed with a pinned key", rig.pinned)
        rig.grantMic()
        // Another app's bind of another intent, held: no binder, but the service stays alive across the plugin's binds.
        rig.bind(intent = Intent().setClassName(rig.context, PLANT_SERVICE))
        repeat(2) { cycle ->
            val connection = rig.bind()
            val plant = checkNotNull(connection.await())
            attachAndPress(plant)
            assertTrue("capture never started in cycle $cycle", rig.within { rig.recording })
            connection.unbind() // the plugin unloads
            assertTrue("capture outlived unload $cycle", rig.within { !rig.recording })
            assertTrue("the gate kept the attach of unload $cycle", rig.within { refused { plant.setCanTalk(true) } })
            // The other bind keeps this service instance: the next arm waits for its own foreground, and the next press
            // for the end of this burst's refractory.
            assertTrue("unload $cycle left the service in the foreground", rig.within { !rig.foreground() })
            SystemClock.sleep(REFRACTORY_COLD_MS + REFRACTORY_MARGIN_MS)
        }
    }

    /** True when [call] is refused by the gate. */
    private fun refused(call: () -> Unit): Boolean =
        try {
            call()
            false
        } catch (_: SecurityException) {
            true
        }

    @Test
    fun aForeignStartIsUndoneAndTheBoundClientIsUntouched() {
        assumeTrue(rig.pinned)
        rig.grantMic()
        val connection = rig.bind()
        val plant = checkNotNull(connection.await())
        plant.attach(listener)
        assertNotNull(rig.context.startService(rig.intent()))
        plant.setCanTalk(true) // still served
        plant.pttDown(INPUT_SCREEN)
        assertNotNull("no PTT state after the start", listener.ptt.poll(WAIT_MS, TimeUnit.MILLISECONDS))
        plant.pttUp(INPUT_SCREEN)
        connection.unbind()
        // The start was undone: with no client left the service is gone, and a bind that creates nothing finds none.
        assertTrue("the start kept the service alive", rig.within { !rig.running() })
        val probe = rig.bind(flags = 0)
        assertNull("a bind that creates nothing found a service", probe.await(1_000))
    }

    @Test
    fun aBinderReleaseOfTheBleIdDuringABleHoldChangesNothing() {
        assumeTrue("the test APK is not signed with a pinned key", rig.pinned)
        rig.grantMic()
        val plant = plant()
        rig.arm(plant.attach(listener))
        plant.setCanTalk(true)
        val reader = selectReader(plant)
        local(plant).gatt(reader, true) // the selected device's PTT goes down
        assertTrue("capture never started", rig.within { rig.recording })
        listOf(INPUT_GATT, INPUT_SCREEN, INPUT_KEY).forEach(plant::pttUp) // the binder's releases
        SystemClock.sleep(500)
        assertTrue("a binder release ended the BLE hold", rig.recording)
        assertFalse(listener.ptt.contains(PTT_IDLE))
        local(plant).gatt(reader, false) // the control: the device's own release ends it
        assertTrue("capture outlived the BLE release", rig.within { !rig.recording })
    }

    @Test
    fun aBleDownAfterAtaksTeardownWithASecondClientBoundGivesTheDenyToneAndNeverCaptures() {
        assumeTrue("the test APK is not signed with a pinned key", rig.pinned)
        rig.grantMic()
        val atak = rig.bind()
        val plugin = checkNotNull(atak.await())
        val squatter = checkNotNull(rig.bind().await()) // keeps the plugin's intent bound, so onUnbind never runs
        plugin.attach(listener)
        plugin.setCanTalk(true)
        val reader = selectReader(plugin)
        plugin.setCanTalk(false) // ATAK's teardown (plan §11.5 f, step 3), with the device still selected
        atak.unbind()
        local(squatter).gatt(reader, true)
        assertEquals(PTT_DENIED, listener.ptt.poll(WAIT_MS, TimeUnit.MILLISECONDS))
        assertFalse("capture started without can-talk", rig.recording)
        local(squatter).gatt(reader, false)
    }
}
