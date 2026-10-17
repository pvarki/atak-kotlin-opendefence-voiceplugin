// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.focus

import android.media.AudioDeviceInfo
import android.media.AudioManager

/**
 * A recording stand-in for the AudioManager calls, shared by the controller tests. Focus is one flag, as the controller
 * asks with one listener: asking again still holds it once, and giving it back drops it whichever direction asked. It
 * keys the mode by process, as Android 12 does: [mode] is this process's request and [otherAppMode] another app's.
 */
class FakeAudio {
    var mode = AudioManager.MODE_NORMAL
    val modes = mutableListOf<Int>() // every mode set, in order
    var otherAppMode = AudioManager.MODE_NORMAL
    var stream = AudioManager.STREAM_VOICE_CALL // the stream voice plays on
    var output: Int? = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER // the output it plays on
    private val volumes = HashMap<Pair<Int, Int?>, Int>() // as Android keeps them: per stream and output

    /** The current stream's volume on the current output; AOSP's minimum index for STREAM_VOICE_CALL until set. */
    var volume: Int
        get() = volumes[stream to output] ?: MIN_VOLUME
        set(value) {
            volumes[stream to output] = value
        }
    val setOn = mutableListOf<Int>() // the stream of each volume set
    var speaker = false
    var grant = true
    val speakerCalls = mutableListOf<Boolean>()
    var modeAtSpeaker: Int? = null // the mode when the speaker was last selected
    var requests = 0
    var abandons = 0
    var holdsFocus = false
        private set

    internal val system =
        SystemAudio(
            requestFocus = {
                requests++
                if (grant) holdsFocus = true
                grant
            },
            abandonFocus = {
                abandons++
                holdsFocus = false
            },
            setMode = {
                mode = it
                modes += it
            },
            speakerOn = { speaker },
            setSpeaker = {
                speakerCalls += it
                if (it) modeAtSpeaker = mode
                speaker = it
            },
            voiceStream = { stream },
            output = { output },
            voiceVolume = { on -> volumes[on to output] ?: MIN_VOLUME },
            minVoiceVolume = { MIN_VOLUME },
            maxVoiceVolume = { 10 },
            setVoiceVolume = { on, to ->
                setOn += on
                volumes[on to output] = to
            },
        )

    private companion object {
        const val MIN_VOLUME = 1
    }
}
