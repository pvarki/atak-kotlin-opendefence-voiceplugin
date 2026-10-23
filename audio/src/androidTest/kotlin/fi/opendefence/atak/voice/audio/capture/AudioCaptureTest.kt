// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.capture

import android.Manifest
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_MIC_PERMISSION
import fi.opendefence.atak.voice.audio.service.noMicRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * AudioCapture on a real handset or emulator (the owner runs these). Without the RECORD_AUDIO grant,
 * AudioRecord.Builder.build() would throw UnsupportedOperationException, the same as for a refused format, so the
 * grant is checked first. The test APK declares the permission (from :audio's manifest), and the service cases
 * grant it, so this runs only in the run without it: the noMic argument, on a fresh install (README).
 */
@RunWith(AndroidJUnit4::class)
class AudioCaptureTest {
    @Test
    fun startWithoutRecordAudioReportsTheMicPermissionFault() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("runs with noMic=true only (README)", noMicRun())
        assertNotEquals(
            "RECORD_AUDIO is granted: run on a fresh install",
            PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO),
        )
        val faults = mutableListOf<Int>()
        val capture =
            AudioCapture(
                context,
                onFrame = { _, _ -> },
                onFault = { faults += it },
                onSilenced = { _, _ -> },
                onVoxClose = {},
            )
        capture.start(1)
        capture.stop()
        assertEquals(listOf(FAULT_MIC_PERMISSION), faults)
    }
}
