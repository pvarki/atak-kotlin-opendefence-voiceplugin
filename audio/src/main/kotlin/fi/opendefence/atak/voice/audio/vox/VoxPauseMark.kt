// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Why VOX is paused. Only a press, or switching VOX off and on, lifts a pause (VOICE-ROADMAP §1.3). CAP and DUTY end a
 * burst of VOX's own: at transmit's 30 s cap, and past 60 s on air in any 2 minutes (D3). [VoxPauseMark] stores the
 * name, so none is renamed: a build that does not know a name reads it as USER, still a pause.
 */
internal enum class VoxPause { HEADSET, MIC, USER, CAP, DUTY }

/**
 * VOX's pause, kept so that it outlives a re-attach, the service and the process, even on a full /data: VOX may arm
 * only while a token next to [file] exists, and a pause deletes it, which needs no free space. The reason goes to
 * [file] first, best effort: one that cannot be read gives [VoxPause.USER]. Lifting a pause writes the token again; a
 * lift that cannot write it, or that a power cut loses, holds in this process only, and the next one starts paused. A
 * pause is made durable by [sync], which its owner calls once the record is closed. A token whose existence cannot
 * be checked counts as gone, and a fresh install of the APK has none: VOX starts paused until the plugin's first
 * switch-off or a press lifts it. A stored switch that is off sends that off at the first replay; one that is on,
 * which ATAK's preferences keep across the APK's reinstall, leaves VOX paused until a press or an off and on. Fail
 * closed throughout. Called on the audio thread, but for the read when the service is built.
 */
internal class VoxPauseMark(
    private val file: File,
) {
    private val token = File(file.path + ".may-arm")

    /** The pause in force, or null for none. */
    fun read(): VoxPause? {
        unwritten[file.path]?.let { return it }
        if (Files.exists(token.toPath())) return null
        val name =
            try {
                String(Files.readAllBytes(file.toPath())).trim()
            } catch (_: IOException) {
                ""
            }
        return VoxPause.entries.firstOrNull { it.name == name } ?: VoxPause.USER
    }

    /** Pauses for [pause]: the reason first, then the token goes. One that cannot go holds the pause in this process. */
    fun write(pause: VoxPause) {
        try {
            file.writeText(pause.name)
        } catch (_: IOException) {
            // The reason only: the pause reads as USER without it.
        }
        val gone =
            try {
                Files.deleteIfExists(token.toPath())
                true
            } catch (_: IOException) {
                false
            }
        if (!gone) {
            unwritten[file.path] = pause
            Log.w(TAG, "VOX pause not written: it holds in memory until the process ends")
            return
        }
        unwritten.remove(file.path)
    }

    /** Lifts the pause: the token is back. Unsynced, as a lift lost to a power cut only leaves VOX paused. */
    fun erase() {
        unwritten.remove(file.path)
        try {
            FileOutputStream(token).close()
        } catch (_: IOException) {
            Log.w(TAG, "VOX pause lifted for this process only: the next start finds VOX paused")
        }
    }

    /** Makes a pause's deletion of the token durable against a power cut: a directory sync, which can take long. */
    fun sync() {
        val dir = file.absoluteFile.parentFile ?: return
        try {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (_: IOException) {
            // Best effort: the file system commits the directory soon anyway.
        }
    }

    private companion object {
        /** Pauses whose token could not go, by mark, for the life of the process. */
        val unwritten = ConcurrentHashMap<String, VoxPause>()
    }
}
