// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.capture

import android.Manifest
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_MIC_PERMISSION
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * AudioCapture on a real handset or emulator (the owner runs these). Without the RECORD_AUDIO grant,
 * AudioRecord.Builder.build() would throw UnsupportedOperationException, the same as for a refused format, so the
 * grant is checked first. The test APK declares the permission (from :audio's manifest), so this runs only while
 * it is not granted: install without granting runtime permissions, or revoke it before the run.
 */
@RunWith(AndroidJUnit4::class)
class AudioCaptureTest {
    @Test
    fun startWithoutRecordAudioReportsTheMicPermissionFault() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
        val faults = mutableListOf<Int>()
        val capture = AudioCapture(context, onFrame = { _, _ -> }, onFault = { faults += it }, onSilenced = { _, _ -> })
        capture.start(1)
        capture.stop()
        assertEquals(listOf(FAULT_MIC_PERMISSION), faults)
    }
}
