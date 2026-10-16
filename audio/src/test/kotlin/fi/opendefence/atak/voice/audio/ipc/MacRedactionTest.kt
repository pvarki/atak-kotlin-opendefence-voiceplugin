// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/aina/MacRedactionTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.ipc

import kotlin.test.Test
import kotlin.test.assertEquals

/** Neither the logs nor the pane show a full MAC address (plan §11.6): the first and last octets only. */
class MacRedactionTest {
    @Test
    fun `keeps the first and last octets, with XX between`() = assertEquals("AA:XX:XX:XX:XX:FF", redactMac("AA:BB:CC:DD:EE:FF"))

    @Test
    fun `lowercase and mixed-case hex are redacted too`() {
        assertEquals("aa:XX:XX:XX:XX:ff", redactMac("aa:bb:cc:dd:ee:ff"))
        assertEquals("Ab:XX:XX:XX:XX:Ef", redactMac("Ab:CD:eF:01:23:Ef"))
    }

    @Test
    fun `an already redacted address passes unchanged`() {
        assertEquals("AA:XX:XX:XX:XX:FF", redactMac("AA:XX:XX:XX:XX:FF"))
        assertEquals("aa:xx:xx:xx:xx:ff", redactMac("aa:xx:xx:xx:xx:ff"))
    }

    @Test
    fun `a string that is no MAC address passes unchanged`() {
        assertEquals("not-a-mac", redactMac("not-a-mac"))
        assertEquals("AA:BB:CC", redactMac("AA:BB:CC"))
        assertEquals("GG:HH:II:JJ:KK:LL", redactMac("GG:HH:II:JJ:KK:LL"))
        assertEquals("AA-BB-CC-DD-EE-FF", redactMac("AA-BB-CC-DD-EE-FF"))
    }

    @Test
    fun `null or empty gives a placeholder`() {
        assertEquals("??", redactMac(null))
        assertEquals("??", redactMac(""))
    }
}
