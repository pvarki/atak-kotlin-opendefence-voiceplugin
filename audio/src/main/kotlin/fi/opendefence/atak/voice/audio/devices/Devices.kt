// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.devices

import fi.opendefence.atak.voice.audio.gatt.GattPttConfig

/**
 * The BLE PTT device families the APK knows (plan §2.3): the only list of them. Root B scans for and reads exactly
 * these, and names none of them. One file per family in this package.
 */
internal val DEVICES: List<GattPttConfig> = listOf(PRYME)
