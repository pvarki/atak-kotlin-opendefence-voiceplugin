// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/audio/AudioController.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.focus

/**
 * The one audio-focus path (no Telecom), cut to what transmit and playback use. Callers start and stop audio only
 * through it, never through AudioManager's focus or mode directly. SCO is not part of it: ScoLink owns SCO. The one
 * implementation is [AudioControllerImpl]; the interface is the seam the transmit tests use (plan §11.8).
 * Focus is held while either direction runs and given back once both have ended and the cool-down passed.
 */
internal interface AudioController {
    /** Focus and the mode are held: a direction runs, or the cool-down after one has not ended. */
    val warm: Boolean

    /** Incoming voice is about to play. True when focus is held afterwards; never engages SCO. */
    fun enterRx(): Boolean

    /** The user keys the microphone. True when focus is held afterwards; playback keeps going (full duplex). */
    fun enterTx(): Boolean

    /** Transmit ended. Playback, if it runs, keeps focus and the mode. */
    fun exitTx()

    /** Playback ended. Transmit, if it runs, keeps focus, the mode and SCO. */
    fun exitRx()

    /** Drops everything at once, focus kept through a cool-down too: unbind, death, teardown. Safe in any state. */
    fun returnToIdle()

    /** Permanent: the controller is unusable afterwards. */
    fun shutdown()
}
