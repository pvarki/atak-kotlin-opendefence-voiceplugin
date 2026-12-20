// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/aina/PrymeBleReader.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.devices

import fi.opendefence.atak.voice.audio.gatt.GattPttConfig
import java.util.UUID

/**
 * Pryme BT-PTT-Z: an HM-10 (TI CC2540) transparent-UART button, found by scanning and never OS-bonded (XV
 * docs/hardware/pryme-bt-ptt-z.md). Its GATT tree offers the service 0xFFE0 with the notify characteristic 0xFFE1,
 * which carries a button-state byte: any non-zero value is the PTT held, until wire-format documentation tells the
 * buttons apart. XV's second service UUID, taken from the Vx APK, is dropped.
 *
 * The name prefix is the "PTT-Z" family's: a PTT-Z mini advertises as "PTT-Z" and works unbonded through 0xFFE0 and
 * 0xFFE1. Its separate classic Bluetooth entry carries only audio.
 */
internal val PRYME =
    GattPttConfig(
        namePrefix = "PTT-Z",
        service = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"),
        characteristic = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb"),
        pttMask = 0xFF,
    )
