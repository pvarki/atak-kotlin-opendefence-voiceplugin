// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.service

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/** This APK's own signing certificate, by SHA-256, read from the package manager. */
internal fun ownSigner(context: Context): ByteArray {
    val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    val signer = checkNotNull(info.signingInfo).apkContentsSigners.first()
    return MessageDigest.getInstance("SHA-256").digest(signer.toByteArray())
}

/**
 * CallerGate's production checks on a device: the signer (PackageManager.hasSigningCertificate by digest) and the
 * package (PackageManager.getPackagesForUid).
 */
@RunWith(AndroidJUnit4::class)
class CallerGateDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val me = Process.myUid()

    private fun gate(
        vararg pins: ByteArray,
        packages: Array<String> = arrayOf(context.packageName),
    ) = CallerGate.create(context, pins.toList(), packages, RejectionLog(SystemClock::elapsedRealtime))

    @Test
    fun ourOwnSignerPinnedLetsUsAttach() {
        assertNotNull(gate(ownSigner(context)).attach(me))
    }

    @Test
    fun aForeignDigestIsRefused() {
        assertNull(gate(ByteArray(PIN_BYTES) { 7 }).attach(me))
    }

    @Test
    fun ourSignerOnAnotherPackageIsRefused() {
        assertNull(gate(ownSigner(context), packages = arrayOf("com.atakmap.app.civ")).attach(me))
    }

    @Test
    fun noPinsRefuseEveryone() {
        assertNull(gate().attach(me))
    }

    @Test
    fun anotherUidIsNotSignedWithOurKey() {
        assertNull(gate(ownSigner(context)).attach(Process.SYSTEM_UID))
    }
}
