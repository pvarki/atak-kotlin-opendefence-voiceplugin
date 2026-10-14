// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core

import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LogTest {
    @Test
    fun `audit outranks severe`() = assertTrue(Audit.intValue() > Level.SEVERE.intValue())

    @Test
    fun `logs under the ODVoice tag at each level`() {
        val records = mutableListOf<LogRecord>()
        val handler =
            object : Handler() {
                override fun publish(record: LogRecord) {
                    records += record
                }

                override fun flush() = Unit

                override fun close() = Unit
            }
        log.addHandler(handler)
        try {
            log.info("i")
            log.log(Audit, "a")
        } finally {
            log.removeHandler(handler)
        }
        assertEquals("ODVoice", log.name)
        assertEquals(listOf(Level.INFO to "i", Audit to "a"), records.map { it.level to it.message })
        assertEquals("AUDIT", records.last().level.name)
    }

    @Test
    fun `a timing line carries its event and numbers and the monotonic time, at FINE`() {
        log.level = null // inherits INFO, which would drop FINE
        try {
            val before = System.nanoTime()
            val record = logged { logTiming("x.y a=12345678901 b=-1") }.single()
            val t = record.message.substringAfterLast(" t=").toLong()
            assertEquals("TIMING x.y a=12345678901 b=-1 t=$t", record.message)
            assertEquals(Level.FINE, record.level)
            assertTrue(t >= before && t <= System.nanoTime())
        } finally {
            log.level = null
        }
    }
}
