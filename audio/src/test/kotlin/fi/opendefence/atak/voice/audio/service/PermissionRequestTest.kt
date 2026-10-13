// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.service

import kotlin.test.Test
import kotlin.test.assertEquals

private const val MIC = "android.permission.RECORD_AUDIO"
private const val BT = "android.permission.BLUETOOTH_CONNECT"
private const val SCAN = "android.permission.BLUETOOTH_SCAN"
private const val NOTIFY = "android.permission.POST_NOTIFICATIONS"

/** The permission activity asks for a fixed set: exactly the runtime permissions the APK declares, and only missing ones. */
class PermissionRequestTest {
    @Test
    fun `the set is exactly the microphone, Bluetooth connect, the scan and, from API 33, notifications`() {
        assertEquals(listOf(MIC, BT, SCAN, NOTIFY), permissionsToAsk(NOTIFY) { false })
        assertEquals(listOf(MIC, BT, SCAN), permissionsToAsk(null) { false })
    }

    @Test
    fun `only the permissions not granted yet are asked for`() {
        assertEquals(emptyList(), permissionsToAsk(NOTIFY) { true })
        assertEquals(listOf(BT), permissionsToAsk(NOTIFY) { it != BT })
        assertEquals(listOf(SCAN), permissionsToAsk(NOTIFY) { it != SCAN })
    }
}
