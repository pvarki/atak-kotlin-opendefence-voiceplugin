// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio

import android.util.Log
import org.junit.Rule
import org.junit.rules.ExternalResource
import org.junit.rules.TestRule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The TIMING lines logged so far, each at DEBUG under the plugin's tag and ending in its monotonic time, which is cut
 * off here: what is left is the event and its fields.
 */
internal fun timings(): List<String> =
    Log.lines.toList().filter { "TIMING" in it }.map {
        assertNotNull(Regex("D/$TAG: TIMING (.+) t=\\d+").matchEntire(it), it).groupValues[1]
    }

/**
 * Clears the log before each test and puts [Timing.on] back after it. A test class declares
 * `@get:Rule val reset: TestRule = TimingReset()`, typed [TestRule] so its public getter exposes no internal class.
 */
internal class TimingReset : ExternalResource() {
    private val initial = Timing.on // JUnit makes an instance per test: each leaves the value it found

    override fun before() = Log.lines.clear()

    override fun after() {
        Timing.on = initial
    }
}

/** The M2 timing line (VOICE-ROADMAP M2): numbers only, debug builds only. */
class TimingTest {
    @get:Rule
    val reset: TestRule = TimingReset()

    @Test
    fun `on, a line carries its event, its numbers and the monotonic time, at DEBUG`() {
        Timing.on = true
        val before = System.nanoTime()
        Timing.event("x.y a=%d b=%d c=%d d=%d e=%d", 12_345_678_901L, -1, 0, 7, 1920)
        Timing.event("x.z")
        val line = Log.lines.first()
        val t = line.substringAfterLast(" t=").toLong()
        assertEquals("D/ODVoice: TIMING x.y a=12345678901 b=-1 c=0 d=7 e=1920 t=$t", line)
        assertTrue(t >= before && t <= System.nanoTime())
        assertEquals(listOf("x.y a=12345678901 b=-1 c=0 d=7 e=1920", "x.z"), timings())
    }

    // Every test restores the value it found, so this is the initializer's, here with log.tag.ODVoice at DEBUG.
    @Test
    fun `timing is on in debug builds only`() = assertEquals(BuildConfig.DEBUG, Timing.on)

    @Test
    fun `off, nothing is logged`() {
        Timing.on = false
        Timing.event("x.y a=%d", 1)
        assertEquals(emptyList(), Log.lines)
    }
}
