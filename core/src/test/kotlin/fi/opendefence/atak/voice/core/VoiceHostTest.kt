package fi.opendefence.atak.voice.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VoiceHostTest {
    @Test
    fun `the voice server is mumble beside tak`() = assertEquals("mumble.deploy.example.fi", VoiceHost.of("tak.deploy.example.fi"))

    @Test
    fun `a host is read without case or its trailing dot`() = assertEquals("mumble.example.fi", VoiceHost.of("TAK.Example.fi."))

    @Test
    fun `a TAK host not named tak dot something has no voice server`() {
        assertNull(VoiceHost.of("example.fi"))
        assertNull(VoiceHost.of("takserver.example.fi"))
        assertNull(VoiceHost.of("10.0.2.2"))
        assertNull(VoiceHost.of("tak."))
        assertNull(VoiceHost.of(""))
    }
}
