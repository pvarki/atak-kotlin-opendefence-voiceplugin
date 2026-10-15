// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.route

import android.media.AudioDeviceInfo

/** An audio device as AudioRouter's picker sees it: its type, and the platform device behind it (none in JVM tests). */
internal class Device(
    val type: Int,
    val info: AudioDeviceInfo? = null,
)
