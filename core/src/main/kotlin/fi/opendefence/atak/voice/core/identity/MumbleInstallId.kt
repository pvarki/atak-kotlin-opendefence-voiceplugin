// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/transport/mumble/MumbleInstallId.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.core.identity

import java.security.MessageDigest

/**
 * The per-device slot after the `---` in the Mumble username `<callsign>---<slot>` (plan §5.1).
 *
 * Format: `<6hex>VS1`, where `<6hex>` is the first 24 bits of SHA-256 of the ATAK device UID, in lowercase hex.
 * It is XVoice's primary slot, so people moving from the fork keep their Murmur user (N3). It is stable for a
 * device, and the truncated hash does not reveal the UID.
 *
 * Two devices sharing a slot would keep kicking each other off, so there is no fallback UID: a blank UID
 * throws, and the caller refuses to dial (NO_IDENTITY).
 */
object MumbleInstallId {
    private const val SLOT_TAG = "VS1"
    private const val HASH_BYTES = 3

    /** The slot for [deviceUid]; [IllegalArgumentException] if it is blank. */
    fun slot(deviceUid: String): String {
        require(deviceUid.isNotBlank()) { "blank device UID" }
        val digest = MessageDigest.getInstance("SHA-256").digest(deviceUid.toByteArray(Charsets.UTF_8))
        return digest.take(HASH_BYTES).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') } + SLOT_TAG
    }
}
