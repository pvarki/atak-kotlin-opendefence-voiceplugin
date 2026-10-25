// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.util.Log
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** The VOX pause that outlives the process: what a new instance over the same files finds. */
class VoxPauseMarkTest {
    private val dir = createTempDirectory("vox").toFile()
    private val file = File(dir, "vox-pause")

    @AfterTest
    fun removeMark() {
        dir.deleteRecursively()
    }

    @Test
    fun `a fresh install starts unpaused, and every pause is found by a new process until lifted`() {
        assertNull(VoxPauseMark(file).read(), "nothing kept: no pause")
        for (pause in VoxPause.entries) {
            VoxPauseMark(file).write(pause) // the caller latches the first; the mark keeps what it is given
            assertEquals(pause, VoxPauseMark(file).read(), "$pause")
        }
        VoxPauseMark(file).erase()
        assertNull(VoxPauseMark(file).read())
    }

    @Test
    fun `a reason lost or unknown is USER, still a pause, and a lift that cannot delete it keeps it`() {
        file.writeText("") // what a power cut can leave
        assertEquals(VoxPause.USER, VoxPauseMark(file).read())
        file.writeText("LATER") // a later version's reason
        assertEquals(VoxPause.USER, VoxPauseMark(file).read())
        file.delete()
        file.mkdir()
        File(file, "pin").writeText("") // a mark that can be neither read nor deleted
        assertEquals(VoxPause.USER, VoxPauseMark(file).read())
        Log.lines.clear()
        VoxPauseMark(file).erase()
        assertEquals(listOf("W/ODVoice: VOX pause lifted for this process only: the next start finds VOX paused"), Log.lines)
        assertEquals(VoxPause.USER, VoxPauseMark(file).read())
    }

    @Test
    fun `a pause that cannot be written is logged, and the next start finds none`() {
        val unwritable = File(dir, "gone/vox-pause") // as on a full /data, the write fails
        Log.lines.clear()
        VoxPauseMark(unwritable).write(VoxPause.USER)
        assertEquals(listOf("W/ODVoice: VOX pause not written: the next start may find VOX unpaused"), Log.lines)
        assertNull(VoxPauseMark(unwritable).read())
    }

    @Test
    fun `an older build's HEADSET, CAP and DUTY, and its lifts, read as no pause`() {
        for (name in listOf("HEADSET", "CAP", "DUTY")) {
            file.writeText(name)
            assertNull(VoxPauseMark(file).read(), name)
        }
        val token = File(file.path + ".may-arm")
        token.writeText("") // the older build's lift: its token, and the reason it left behind
        file.writeText("USER")
        assertNull(VoxPauseMark(file).read())
        assertFalse(token.exists() || file.exists(), "the first read clears both")
        VoxPauseMark(file).write(VoxPause.MIC)
        assertEquals(VoxPause.MIC, VoxPauseMark(file).read(), "and a pause after it is found")
    }
}
