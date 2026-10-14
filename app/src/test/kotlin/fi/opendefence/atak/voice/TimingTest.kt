// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import android.util.Log
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The M2 press line: debug builds only, so the release unit tests check that it logs nothing. */
class TimingTest {
    @BeforeTest
    fun clearLog() = Log.lines.clear()

    @AfterTest
    fun restore() {
        Log.loggable = true
    }

    @Test
    fun `a press line carries the input, its event's age and the monotonic time, in debug builds only`() {
        timePress("screen", eventTime = 993, now = 1_000)
        if (BuildConfig.DEBUG) {
            val line = Log.lines.single()
            assertTrue(Regex("D/ODVoice: TIMING tx\\.press in=screen age_ms=7 t=\\d+").matches(line), line)
        } else {
            assertEquals(emptyList(), Log.lines, "a release build logs no timing line")
        }
    }

    @Test
    fun `without log tag ODVoice at DEBUG, no press line`() {
        Log.loggable = false
        timePress("key", eventTime = 993, now = 1_000)
        assertEquals(emptyList(), Log.lines)
    }
}
