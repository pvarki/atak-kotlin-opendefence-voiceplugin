// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/audio/TptTone.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.tx

/**
 * The tones transmit plays locally, synthesized in code by [TptToneGenerator] (no sampled audio). They are fixed:
 * no setting turns one off or swaps it, so a squatting caller cannot key the microphone without the permit tone
 * (REV 1, plan §2.4).
 */
internal enum class TptTone {
    /** Talk permit: the operator may speak now. */
    PERMIT,

    /** Transmit refused or ended by the plugin: no net, no Speak, the link down, the cap, a dead microphone. */
    DENY,

    /** The transmit cap is near: WARN_LEAD_MS before TX_CAP_MS. */
    WARNING,
}
