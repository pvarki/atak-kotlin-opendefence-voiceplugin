// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption

/**
 * Why VOX is paused. Only a press, or switching VOX off and on, lifts a pause (VOICE-ROADMAP §1.3). [VoxPauseMark]
 * stores the name, so none is renamed.
 */
internal enum class VoxPause { MIC, USER }

/**
 * VOX's pause, kept in [file] so that it outlives a re-attach, the service and the process: a pause writes its reason
 * there, and a lift deletes it. No file is no pause, as after a fresh install. A reason lost or unknown is
 * [VoxPause.USER], still a pause, but an older build's HEADSET, CAP or DUTY, pauses this build no longer has, reads as
 * none. An older build's lift kept a token next to [file] and left the reason behind: the first read clears both. A
 * pause is made durable by [sync], which its owner calls once the record is closed; one that cannot be written, as on
 * a full /data, is logged, and may last only until the service ends. A lift that cannot delete the file, or that a
 * power cut loses, leaves the next start paused. Called on the audio thread, but for the read when the service is
 * built.
 */
internal class VoxPauseMark(
    private val file: File,
) {
    private val token = File(file.path + ".may-arm") // an older build's

    /** The pause in force, or null for none. */
    fun read(): VoxPause? {
        if (token.delete()) file.delete()
        val name =
            try {
                String(Files.readAllBytes(file.toPath())).trim()
            } catch (_: NoSuchFileException) {
                return null
            } catch (_: IOException) {
                ""
            }
        return when (name) {
            "HEADSET", "CAP", "DUTY" -> null
            else -> VoxPause.entries.firstOrNull { it.name == name } ?: VoxPause.USER
        }
    }

    /** Pauses for [pause]: its reason goes to [file]. */
    fun write(pause: VoxPause) {
        try {
            file.writeText(pause.name)
        } catch (_: IOException) {
            Log.w(TAG, "VOX pause not written: the next start may find VOX unpaused")
        }
    }

    /** Lifts the pause: [file] goes. Unsynced, as a lift lost to a power cut only leaves VOX paused. */
    fun erase() {
        try {
            Files.deleteIfExists(file.toPath())
        } catch (_: IOException) {
            Log.w(TAG, "VOX pause lifted for this process only: the next start finds VOX paused")
        }
    }

    /** Makes a pause's file durable against a power cut, if not its reason: a directory sync, which can take long. */
    fun sync() {
        val dir = file.absoluteFile.parentFile ?: return
        try {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (_: IOException) {
            // Best effort: the file system commits the directory soon anyway.
        }
    }
}
