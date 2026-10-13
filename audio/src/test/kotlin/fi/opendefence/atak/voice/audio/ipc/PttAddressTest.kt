// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.ipc

import kotlin.test.Test
import kotlin.test.assertEquals

/** The pane shows a PTT device's address the way the logs do. */
class PttAddressTest {
    @Test
    fun `the address is shown redacted`() = assertEquals("00:XX:XX:XX:XX:55", redactedAddress("00:11:22:33:44:55"))
}
