// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.ipc

import fi.opendefence.atak.voice.audio.gatt.redactMac

/**
 * A PTT device's address as the plugin's pane shows it: the first and last octets, as the APK's logs carry it. The
 * pane reaches :audio only through this package (single-audio-owner), so the one redaction is offered here.
 */
fun redactedAddress(address: String): String = redactMac(address)
