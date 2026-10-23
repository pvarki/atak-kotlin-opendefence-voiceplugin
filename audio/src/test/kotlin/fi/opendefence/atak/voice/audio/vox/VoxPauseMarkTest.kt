// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
    fun `a fresh install starts paused until a lift, and a pause is found by a new process until lifted`() {
        assertEquals(VoxPause.USER, VoxPauseMark(file).read(), "no token: paused")
        VoxPauseMark(file).erase()
        assertNull(VoxPauseMark(file).read())
        VoxPauseMark(file).write(VoxPause.MIC)
        assertEquals(VoxPause.MIC, VoxPauseMark(file).read())
        VoxPauseMark(file).write(VoxPause.HEADSET) // the caller latches the first; the mark keeps what it is given
        assertEquals(VoxPause.HEADSET, VoxPauseMark(file).read())
        VoxPauseMark(file).erase()
        assertNull(VoxPauseMark(file).read())
    }

    @Test
    fun `a pause needs no space for its reason, and a reason that cannot be read is USER`() {
        VoxPauseMark(file).erase()
        file.mkdir() // the reason cannot be written, as on a full /data
        VoxPauseMark(file).write(VoxPause.MIC)
        assertEquals(VoxPause.USER, VoxPauseMark(file).read(), "paused all the same")
        file.delete()
        file.writeText("LATER") // a later version's reason
        assertEquals(VoxPause.USER, VoxPauseMark(file).read())
    }

    @Test
    fun `every reason, the cap's and the duty limit's too, is found by a new process`() {
        for (pause in VoxPause.entries) {
            VoxPauseMark(file).erase()
            VoxPauseMark(file).write(pause)
            assertEquals(pause, VoxPauseMark(file).read(), "$pause")
        }
    }

    @Test
    fun `a pause whose token cannot go holds for later instances of the process, until lifted`() {
        val token = File(file.path + ".may-arm")
        token.mkdir()
        File(token, "pin").writeText("") // a token that will not delete
        VoxPauseMark(file).write(VoxPause.USER)
        assertEquals(VoxPause.USER, VoxPauseMark(file).read(), "a new service instance finds it")
        VoxPauseMark(file).erase()
        assertNull(VoxPauseMark(file).read())
    }
}
