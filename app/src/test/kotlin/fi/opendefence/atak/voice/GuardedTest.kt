// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import android.util.Log
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A throwable never leaves plugin code for ATAK's thread, and one failed step skips no other (plan §11.5 f). */
class GuardedTest {
    @BeforeTest
    fun clearLog() = Log.lines.clear()

    @Test
    fun `a throwing step is logged by its type only, and the next step still runs`() {
        val ran = mutableListOf<String>()
        guarded("stop outputs") { throw IllegalStateException("CN=Alpha") }
        guarded("stop client") { ran += "client" }
        assertEquals(listOf("client"), ran)
        assertEquals(listOf("E/ODVoice: stop outputs failed: IllegalStateException"), Log.lines)
    }

    @Test
    fun `a guarded task runs its block and swallows what it throws`() {
        var runs = 0
        val task =
            guardedTask("voice state") {
                runs++
                error("CN=Alpha")
            }
        task.run()
        assertEquals(1, runs)
        assertEquals(listOf("E/ODVoice: voice state failed: IllegalStateException"), Log.lines)
    }
}
