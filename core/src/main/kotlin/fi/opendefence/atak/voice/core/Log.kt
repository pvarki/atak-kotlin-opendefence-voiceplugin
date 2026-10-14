// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core

import java.util.logging.Level
import java.util.logging.Logger

/**
 * The core's one logger. Android routes java.util.logging to logcat with the logger's name as the tag, so the
 * core logs under the same tag as the edges. Never log keys, passwords, audio, positions or chat; an AUDIT line
 * carries no username or callsign either.
 */
internal val log: Logger = Logger.getLogger("ODVoice")

/** Security events: above SEVERE (1000), so no filter drops them and logcat shows them as ERROR. */
internal object Audit : Level("AUDIT", 1100)

/**
 * One M2 measurement line (VOICE-ROADMAP M2): `TIMING <line> t=<System.nanoTime()>` at FINE, which logcat shows as
 * DEBUG once `log.tag.ODVoice` is DEBUG. Only a client built with timing on calls it, and root A builds one in debug
 * builds only. [line] is an event name and numbers: indices, sequence numbers, nanoTime values and durations.
 */
internal fun logTiming(line: String) {
    if (!log.isLoggable(Level.FINE)) log.level = Level.FINE // inherited INFO would drop the line
    log.fine("TIMING $line t=${System.nanoTime()}")
}
