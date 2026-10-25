// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.volume

import android.media.AudioManager.ADJUST_LOWER
import android.media.AudioManager.ADJUST_RAISE
import android.media.AudioManager.ADJUST_SAME
import android.os.Process
import android.util.Log
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val APP_UID = 10_456

/** Volume up outside ATAK's window (VOICE-ROADMAP M11) on a fake session and mode listener. */
class VolumeKeySessionTest {
    private var inCall = false
    private var armed = true
    private var watching = 0
    private val sessions = mutableListOf<Int>() // the ids of the sessions open now
    private val log = mutableListOf<String>()

    private val keys =
        VolumeKeySession(
            inCall = { inCall },
            armed = { armed },
            watch = {
                watching++
                val stop: () -> Unit = { watching-- }
                stop
            },
            open = { _, id ->
                sessions += id
                val close: () -> Unit = { sessions -= id }
                close
            },
            key = { log += if (it) "press" else "release" },
            lower = { log += "lower" },
            foreign = { log += "foreign $it" },
        )

    /** The open session's id, or null for none. */
    private fun session(): Int? {
        assertTrue(sessions.size <= 1, "one session at most")
        return sessions.singleOrNull()
    }

    private fun adjust(
        direction: Int,
        uid: Int = Process.SYSTEM_UID,
    ) = keys.adjust(checkNotNull(session()), direction, uid)

    /** The setting on and volume up held. */
    private fun hold() {
        keys.setting(true)
        adjust(ADJUST_RAISE)
        assertEquals(listOf("press"), log)
    }

    @Test
    fun `a press, its repeats and the release give exactly one press and one release`() {
        keys.setting(true)
        adjust(ADJUST_RAISE)
        repeat(3) { adjust(ADJUST_RAISE) }
        adjust(ADJUST_SAME)
        adjust(ADJUST_SAME)
        assertEquals(listOf("press", "release"), log)
    }

    @Test
    fun `another uid's adjustment is dropped and audited`() {
        keys.setting(true)
        adjust(ADJUST_RAISE, APP_UID)
        adjust(ADJUST_LOWER, APP_UID)
        adjust(ADJUST_RAISE, UNKNOWN_UID)
        assertEquals(listOf("foreign $APP_UID", "foreign $APP_UID", "foreign $UNKNOWN_UID"), log)
    }

    @Test
    fun `volume down lowers voice's volume and leaves a hold alone`() {
        hold()
        adjust(ADJUST_LOWER)
        assertEquals(listOf("press", "lower"), log)
    }

    @Test
    fun `the setting going off releases the press and removes the session and listener`() {
        hold()
        keys.setting(false)
        assertEquals(listOf("press", "release"), log)
        assertNull(session())
        assertEquals(0, watching)
    }

    @Test
    fun `a disarm releases the press and removes the session and listener`() {
        hold()
        armed = false
        keys.evaluate()
        assertEquals(listOf("press", "release"), log)
        assertNull(session())
        assertEquals(0, watching)
    }

    @Test
    fun `nothing exists before the arm or with the setting off`() {
        armed = false
        keys.setting(true)
        armed = true
        keys.setting(false)
        assertNull(session())
        assertEquals(0, watching)
    }

    @Test
    fun `a released session's late adjustments do nothing, and a new one starts unpressed`() {
        hold()
        val old = checkNotNull(session())
        keys.setting(false)
        keys.adjust(old, ADJUST_RAISE, Process.SYSTEM_UID)
        keys.setting(true)
        keys.adjust(old, ADJUST_RAISE, Process.SYSTEM_UID)
        keys.adjust(old, ADJUST_SAME, Process.SYSTEM_UID)
        assertEquals(listOf("press", "release"), log)
        adjust(ADJUST_RAISE)
        assertEquals(listOf("press", "release", "press"), log)
    }

    @Test
    fun `a release without a press, and an unknown direction, do nothing`() {
        keys.setting(true)
        adjust(ADJUST_SAME)
        adjust(101) // ADJUST_MUTE
        assertEquals(emptyList(), log)
    }

    @Test
    fun `no session exists while a call rings or runs, and a call while held releases the press`() {
        inCall = true
        keys.setting(true)
        assertNull(session())
        inCall = false
        keys.evaluate() // the mode listener
        adjust(ADJUST_RAISE)
        inCall = true
        keys.evaluate()
        assertEquals(listOf("press", "release"), log)
        assertNull(session())
    }

    @Test
    fun `a call no listener reported yet drops the press and removes the session`() {
        keys.setting(true)
        inCall = true
        adjust(ADJUST_RAISE)
        assertEquals(emptyList(), log)
        assertNull(session())
    }

    @Test
    fun `the session's adds, removes and adjustments are traced at INFO with numbers only`() {
        Log.lines.clear()
        keys.setting(true)
        adjust(ADJUST_RAISE)
        adjust(ADJUST_RAISE, APP_UID)
        keys.setting(false)
        val lines =
            listOf(
                "volume session add id=1",
                "volume adjust dir=1 uid=${Process.SYSTEM_UID} taken=1",
                "volume adjust dir=1 uid=$APP_UID taken=0",
                "volume session remove id=1 on=0 armed=1 call=0",
            )
        assertEquals(lines.map { "I/ODVoice: $it" }, Log.lines)
    }
}
