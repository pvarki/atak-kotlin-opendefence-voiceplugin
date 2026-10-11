// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core

import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PluginLogTest {
    @Test
    fun `audit outranks severe`() = assertTrue(PluginLog.AUDIT.intValue() > Level.SEVERE.intValue())

    @Test
    fun `logs under the plugin tag at each level`() {
        val records = mutableListOf<LogRecord>()
        val handler =
            object : Handler() {
                override fun publish(record: LogRecord) {
                    records += record
                }

                override fun flush() = Unit

                override fun close() = Unit
            }
        // A strong reference for the whole test: JUL holds loggers weakly.
        val logger = Logger.getLogger("test-tag").apply { addHandler(handler) }
        try {
            PluginLog("test-tag").apply {
                info("i")
                audit("a")
            }
        } finally {
            logger.removeHandler(handler)
        }
        assertEquals(listOf(Level.INFO to "i", PluginLog.AUDIT to "a"), records.map { it.level to it.message })
    }
}
