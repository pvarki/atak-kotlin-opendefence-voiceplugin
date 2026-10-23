// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/audio/AudioController.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.focus

/** Transmit's view of [AudioControllerImpl], and the seam the transmit tests use (plan §11.8). */
internal interface AudioController {
    /** Focus and the mode are held: a direction runs, or the cool-down after one has not ended. */
    val warm: Boolean

    /**
     * A press or a VOX open keys the microphone. True when focus is held afterwards; playback keeps going (full
     * duplex). A refusal is not logged here: the caller logs its own, or, for VOX's open, nothing.
     */
    fun enterTx(): Boolean

    /** Transmit ended. Playback, if it runs, keeps focus and the mode. */
    fun exitTx()
}
