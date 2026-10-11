// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core

import java.util.logging.Level
import java.util.logging.Logger

/**
 * The plugin's logger. Security events go to [audit], above SEVERE, so no filter drops them.
 * Never log keys, credentials, positions or message content.
 */
class PluginLog(
    tag: String,
) {
    private val logger = Logger.getLogger(tag)

    fun info(message: String) = logger.log(Level.INFO, message)

    fun audit(message: String) = logger.log(AUDIT, message)

    companion object {
        /** pvarki's AUDIT level, ranked above SEVERE. */
        val AUDIT: Level = object : Level("AUDIT", Level.SEVERE.intValue() + 100) {}
    }
}
