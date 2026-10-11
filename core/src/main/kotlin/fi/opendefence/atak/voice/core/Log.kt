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
