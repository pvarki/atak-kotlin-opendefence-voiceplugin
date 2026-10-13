// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/plugin/PermissionRequestActivity.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.service

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import fi.opendefence.atak.voice.audio.R

private const val REQUEST_CODE = 1

/**
 * The APK's runtime permissions not granted yet, all it ever asks for: the microphone, Bluetooth connect, the BLE
 * PTT scan (declared neverForLocation) and, from API 33 where it exists, [notifications].
 */
internal fun permissionsToAsk(
    notifications: String?,
    granted: (String) -> Boolean,
): List<String> =
    listOfNotNull(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
        notifications,
    ).filterNot(granted)

/**
 * Asks for the APK's runtime permissions: the microphone to transmit, Bluetooth for a headset and a BLE PTT, the scan
 * to find the PTT, notifications for the foreground service's notification. These permissions belong to the APK's
 * UID, not ATAK's, so only an activity of this APK can ask. Exported, because ATAK starts it ("Allow microphone", plan
 * §11.6). It reads no intent extras and takes no input: a caller can only make the platform show its own dialog for
 * that fixed set.
 */
class PermissionRequestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return // re-created while the dialog shows: it answers this instance
        val notifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.POST_NOTIFICATIONS else null
        val missing = permissionsToAsk(notifications) { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            finish()
            return
        }
        requestPermissions(missing.toTypedArray(), REQUEST_CODE)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CODE) return
        if (grantResults.isEmpty() || grantResults.any { it != PackageManager.PERMISSION_GRANTED }) {
            Toast.makeText(this, R.string.permissions_denied, Toast.LENGTH_LONG).show()
        }
        finish()
    }
}
