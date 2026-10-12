// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.service

import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Past the platform's wait for startForeground after startForegroundService, with a margin. Android 12 and 12L
 * (API 31-32): 10 s, then the ANR. Android 13 and later: activity_manager's DeviceConfig
 * service_start_foreground_timeout_ms (30 s by default) stops the service, and the ANR follows
 * service_start_foreground_anr_delay_ms (10 s by default) later, so about 40 s.
 */
private val FOREGROUND_TIMEOUT_MS = if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) 15_000L else 60_000L

/** The instrumentation argument that runs this class: it kills the process it runs in. */
private const val RUN_ARGUMENT = "n19"

/** An instrumentation argument that replaces [FOREGROUND_TIMEOUT_MS], for a device whose DeviceConfig differs. */
private const val WAIT_ARGUMENT = "n19WaitMs"

/**
 * N19 (plan §9, §4.4 P6), on a device: a foreign startForegroundService while the service is bound but not in the
 * foreground. The service ignores the start (stopSelf, no startForeground), and the AOSP source says the platform
 * then ANR-kills the APK process when its foreground timeout passes: stopSelf does not bring a bound service down,
 * so the platform keeps waiting for startForeground. That is about 10 s after the start on Android 12 and 12L, and
 * about 40 s on Android 13 and later ([FOREGROUND_TIMEOUT_MS]). With no client bound the crash comes at once
 * instead. No workaround in code (N19).
 *
 * The service runs in this test process, so the expected outcome is that process crashing: a pass would lose every
 * test after it. The class therefore runs only on its own, when the owner asks for it with the instrumentation
 * argument `n19=true` (README). Reaching the end of the test means the process outlived the timeout, which
 * contradicts the source reading, and fails.
 */
@RunWith(AndroidJUnit4::class)
class ForeignForegroundStartTest {
    private val rig = ServiceRig()

    @After
    fun unbind() = rig.close()

    @Test
    fun aForegroundStartWhileBoundButNotForegroundKillsTheProcess() {
        assumeTrue("run on its own with n19=true", InstrumentationRegistry.getArguments().getString(RUN_ARGUMENT) == "true")
        val waitMs = InstrumentationRegistry.getArguments().getString(WAIT_ARGUMENT)?.toLong() ?: FOREGROUND_TIMEOUT_MS
        val connection = rig.bind() // bound, never attached: not in the foreground
        checkNotNull(connection.await()) { "no binder" }
        assertNotNull(rig.context.startForegroundService(rig.intent()))
        SystemClock.sleep(waitMs)
        fail("the process outlived the foreground timeout: N19 did not reproduce")
    }
}
