// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
import android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
import android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
import fi.opendefence.atak.voice.audio.route.Port
import fi.opendefence.atak.voice.audio.route.RouteSnapshot
import java.io.File
import kotlin.io.path.createTempDirectory

/**
 * A real Vox with the devices, the arm, can-talk and the keyguard as plain fields, and its pause mark in a temp
 * directory, which [restart] reads again as a new process would.
 */
internal class VoxRig {
    private val dir = createTempDirectory("vox").toFile()
    val mark = VoxPauseMark(File(dir, "vox-pause")).also { it.erase() } // as the plugin's first switch-off leaves it

    var inputs = listOf(MIC)
    var output: Port? = SPEAKER
    var scoClass: Int? = null
    var armed = true
    var canTalk = true
    var locked = false

    val reports = mutableListOf<VoxState>()
    var lockedConnects = 0
        private set

    var vox = newVox()
        private set

    private fun newVox() =
        Vox(
            mark = mark,
            devices = { RouteSnapshot(inputs, output, scoClass, null) },
            armed = { armed },
            canTalk = { canTalk },
            locked = { locked },
            report = { reports += it },
            lockedConnect = { lockedConnects++ },
        )

    /** The service starts again, a new process too: a new Vox over the same mark. */
    fun restart() {
        vox = newVox()
    }

    fun plugWired() = devices(listOf(MIC, WIRED_IN), WIRED_OUT, null)

    fun unplug() = devices(listOf(MIC), SPEAKER, null)

    private fun devices(
        inputs: List<Port>,
        output: Port,
        bluetoothClass: Int?,
    ) {
        this.inputs = inputs
        this.output = output
        scoClass = bluetoothClass
        vox.devicesChanged()
    }

    fun removeDir() = dir.deleteRecursively()

    companion object {
        val MIC = Port(TYPE_BUILTIN_MIC, 1, "bottom")
        val SPEAKER = Port(TYPE_BUILTIN_SPEAKER, 2, "")
        val WIRED_IN = Port(TYPE_WIRED_HEADSET, 10, "")
        val WIRED_OUT = Port(TYPE_WIRED_HEADSET, 11, "")
    }
}
