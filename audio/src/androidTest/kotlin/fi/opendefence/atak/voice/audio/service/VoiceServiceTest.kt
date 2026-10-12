// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.service

import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_MIC_PERMISSION
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PERMIT
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_SCREEN
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.MAX_OPUS_BYTES
import fi.opendefence.atak.voice.audio.ipc.PLANT_ACTION
import fi.opendefence.atak.voice.audio.ipc.PLANT_SERVICE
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
 * The voice service on a device (plan §11.8 S8; the owner runs these). Which cases run depends on the test APK's
 * signer: with the takDebugKey settings it is the SDK development key, the debug pin, and the attached-caller cases
 * run; with the platform debug key (no settings, or -PforeignTestSigner=true) the service refuses this caller, and
 * the foreign-signer case runs. Every case that attaches grants RECORD_AUDIO first, so none depends on the order the
 * cases run in; the case without it runs only with the noMic argument. Each run skips the others' cases with a
 * message that says why: take all of them (README).
 */
@RunWith(AndroidJUnit4::class)
class VoiceServiceTest {
    private val rig = ServiceRig()
    private val listener = RecordingListener()

    @After
    fun unbind() = rig.close()

    private fun plant(): IVoicePlant = checkNotNull(rig.bind().await()) { "no binder" }

    /** A press on the screen with can-talk true, after an attach: the plugin's ordinary talk. */
    private fun attachAndPress(plant: IVoicePlant) {
        plant.attach(listener)
        plant.setCanTalk(true)
        plant.pttDown(INPUT_SCREEN)
    }

    @Test
    fun aCallerSignedWithAnotherKeyIsRefusedOnEveryCall() {
        assumeFalse("the test APK is signed with a pinned key", rig.pinned)
        val plant = plant()
        assertThrows(SecurityException::class.java) { plant.attach(listener) }
        assertThrows(SecurityException::class.java) { plant.setCanTalk(true) }
        assertThrows(SecurityException::class.java) { plant.pttDown(INPUT_SCREEN) }
        assertThrows(SecurityException::class.java) { plant.pttUp(INPUT_SCREEN) }
        assertThrows(SecurityException::class.java) { plant.scanPtt(true) }
        assertThrows(SecurityException::class.java) { plant.selectPtt(null) }
        plant.play(1, ByteArray(10), false) // one-way: dropped without an exception
        assertThrows(SecurityException::class.java) { plant.attach(listener) } // and the service carries on
        assertFalse(rig.recording)
    }

    @Test
    fun attachWithoutRecordAudioReportsTheFaultAndDoesNotCrash() {
        assumeTrue("runs with noMic=true only (README)", noMicRun())
        assertTrue("the noMic run needs the takDebugKey settings", rig.pinned)
        assertFalse("RECORD_AUDIO is granted: run on a fresh install", rig.micGranted)
        val plant = plant()
        plant.attach(listener)
        assertEquals(FAULT_MIC_PERMISSION, listener.faults.poll(WAIT_MS, TimeUnit.MILLISECONDS))
        plant.setCanTalk(false) // the service still answers
    }

    @Test
    fun otherInputIdsChangeNothing() {
        assumeTrue(rig.pinned)
        rig.grantMic()
        val plant = plant()
        plant.attach(listener)
        plant.setCanTalk(true)
        listOf("gatt", UUID.randomUUID().toString(), "").forEach {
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
        rig.grantMic() // without it the attach itself reports FAULT_MIC_PERMISSION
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
        plant.attach(listener)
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
        assertEquals("transmit was torn down", PTT_PERMIT, listener.ptt.poll(WAIT_MS, TimeUnit.MILLISECONDS))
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
        val probe = rig.bind(flags = 0)
        assertNull("the start kept the service alive", probe.await(1_000))
    }
}
