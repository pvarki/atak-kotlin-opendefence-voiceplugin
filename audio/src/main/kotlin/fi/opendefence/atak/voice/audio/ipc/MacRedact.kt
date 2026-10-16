// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/aina/MacRedact.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.ipc

private val MAC = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")

/**
 * A Bluetooth address as the APK's logs and the plugin's pane show it (plan §11.6: never a full MAC address): the
 * first and last octets, enough to tell two devices apart, with the four in between as XX. A string that is no MAC
 * address, an already redacted one among them, passes unchanged; null or empty gives "??". It lives in this package
 * because the pane reaches :audio only through it (single-audio-owner).
 */
fun redactMac(mac: String?): String {
    if (mac.isNullOrEmpty()) return "??"
    if (!MAC.matches(mac)) return mac
    return "${mac.substring(0, 2)}:XX:XX:XX:XX:${mac.substring(mac.length - 2)}"
}
