// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/util/SamsungActiveKey.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.devices

/**
 * The Samsung Active Key (XCover, Tab Active), a [HoldKey] on supported models only ([supported]). It arrives as
 * KeyEvent [KEY_CODE], a down on the press and an up on the release; the system's broadcast for it never comes on
 * the firmware tested (XV docs/hardware/samsung-active-key.md).
 */
internal object SamsungKey {
    /** Samsung's PTT key code, the side Active Key. */
    const val KEY_CODE = 1015

    // The models with the key that XV listed: Tab Active5, Tab Active4 Pro, Tab Active3, XCover7, XCover6 Pro.
    private val MODELS =
        listOf("SM-X300", "SM-X306", "SM-X308", "SM-T630", "SM-T636", "SM-T570", "SM-T575", "SM-T577", "SM-G556", "SM-G736")

    /** True on a Samsung model that has the key, from Build.MANUFACTURER and Build.MODEL. */
    fun supported(
        manufacturer: String,
        model: String,
    ): Boolean {
        if (!manufacturer.equals("samsung", ignoreCase = true)) return false
        val m = model.trim()
        return m.isNotEmpty() && MODELS.any { m.startsWith(it, ignoreCase = true) }
    }
}
