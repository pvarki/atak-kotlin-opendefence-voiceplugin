// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/PttDispatcherTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.tx

import fi.opendefence.atak.voice.audio.ManualScheduler
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The dispatcher, rewritten without MockK or Robolectric: transmit is a recording fake and the timers run on a
 * manual clock. XV's latched mode, slots and owner tracking are not ported, nor its source enum: ids are opaque.
 */
class PttDispatcherTest {
    private val scheduler = ManualScheduler()
    private val calls = mutableListOf<String>()
    private val starts = mutableListOf<String>() // the input each start was for
    private var startAccepted = true
    private val dispatcher =
        PttDispatcher(
            scheduler = scheduler,
            start = {
                calls += "start"
                starts += it
                startAccepted
            },
            stop = { calls += "stop" },
            warn = { calls += "warn@${scheduler.now}" },
            cap = { calls += "cap@${scheduler.now}" },
        )

    @Test
    fun `a press starts transmit and its release stops it`() {
        dispatcher.down(SCREEN)
        assertEquals(listOf("start"), calls)
        dispatcher.up(SCREEN)
        assertEquals(listOf("start", "stop"), calls)
        assertEquals(0, scheduler.queued, "the release disarms both timers")
    }

    @Test
    fun `OR-gate - a second input joins the burst and the burst lasts until the last release`() {
        dispatcher.down(SCREEN)
        dispatcher.down(KEY)
        assertEquals(listOf("start"), calls, "a second input never restarts the burst")
        dispatcher.up(SCREEN)
        assertEquals(listOf("start"), calls, "releasing one input does not release the other")
        dispatcher.up(KEY)
        assertEquals(listOf("start", "stop"), calls)
    }

    @Test
    fun `transmit is told the input that began the burst, never one that joined it`() {
        dispatcher.down(KEY)
        dispatcher.down(GATT)
        dispatcher.up(KEY)
        dispatcher.up(GATT)
        dispatcher.down(GATT)
        assertEquals(listOf(KEY, GATT), starts)
    }

    @Test
    fun `releasing an input that is not held releases nothing`() {
        dispatcher.down(SCREEN)
        dispatcher.up(KEY)
        dispatcher.up(GATT)
        assertEquals(listOf("start"), calls)
        scheduler.advance(TX_CAP_MS - WARN_LEAD_MS)
        assertEquals(listOf("start", "warn@25000"), calls, "the burst and its timers run on")
    }

    @Test
    fun `a repeated down of a held input is idempotent`() {
        dispatcher.down(GATT)
        dispatcher.down(GATT)
        assertEquals(listOf("start"), calls)
        dispatcher.up(GATT)
        assertEquals(listOf("start", "stop"), calls, "one up ends it")
    }

    @Test
    fun `the warning comes WARN_LEAD_MS before the cap, and the cap aborts`() {
        dispatcher.down(SCREEN)
        scheduler.advance(TX_CAP_MS - WARN_LEAD_MS - 1)
        assertEquals(listOf("start"), calls)
        scheduler.advance(1)
        assertEquals(listOf("start", "warn@25000"), calls)
        scheduler.advance(WARN_LEAD_MS)
        assertEquals(listOf("start", "warn@25000", "cap@30000"), calls)
        assertEquals(0, scheduler.queued)
    }

    @Test
    fun `a release before the warning cancels both timers`() {
        dispatcher.down(SCREEN)
        scheduler.advance(10_000)
        dispatcher.up(SCREEN)
        scheduler.advance(TX_CAP_MS)
        assertEquals(listOf("start", "stop"), calls)
    }

    @Test
    fun `the timers run from the press that started the burst, not from a later input`() {
        dispatcher.down(SCREEN)
        scheduler.advance(20_000)
        dispatcher.down(KEY)
        dispatcher.up(SCREEN)
        scheduler.advance(10_000)
        assertEquals(listOf("start", "warn@25000", "cap@30000"), calls)
    }

    @Test
    fun `held past the cap, a repeated down of the same input starts nothing until its up`() {
        dispatcher.down(GATT)
        scheduler.advance(TX_CAP_MS)
        calls.clear()
        dispatcher.down(GATT) // a GATT re-notify, or a key still held
        dispatcher.down(GATT)
        assertEquals(emptyList(), calls, "no second burst, so no second permit tone")
        dispatcher.up(GATT)
        assertEquals(emptyList(), calls, "the up only ends the lock-out: transmit already stopped at the cap")
        dispatcher.down(GATT)
        assertEquals(listOf("start"), calls, "a fresh press after the up starts a new burst")
    }

    @Test
    fun `the cap locks out every held input, each until its own up`() {
        dispatcher.down(SCREEN)
        dispatcher.down(KEY)
        scheduler.advance(TX_CAP_MS)
        calls.clear()
        dispatcher.up(SCREEN)
        dispatcher.down(KEY)
        assertEquals(emptyList(), calls, "the key is still locked out after the screen's up")
        dispatcher.down(SCREEN)
        assertEquals(listOf("start"), calls, "the released screen input starts a new burst")
        dispatcher.down(KEY)
        dispatcher.up(SCREEN)
        assertEquals(listOf("start", "stop"), calls, "the locked-out key never joined, so it does not hold the burst")
        dispatcher.up(KEY)
        dispatcher.down(KEY)
        dispatcher.up(KEY)
        assertEquals(listOf("start", "stop", "start", "stop"), calls, "after its up the key presses afresh")
    }

    @Test
    fun `releaseAll stops transmit and forgets held and locked-out inputs`() {
        dispatcher.down(SCREEN)
        scheduler.advance(TX_CAP_MS)
        dispatcher.down(KEY)
        calls.clear()
        dispatcher.releaseAll()
        assertEquals(listOf("stop"), calls)
        assertEquals(0, scheduler.queued, "no timer survives")
        dispatcher.down(SCREEN)
        assertEquals(listOf("stop", "start"), calls, "the formerly locked-out input presses afresh")
        dispatcher.releaseAll()
        dispatcher.releaseAll()
        assertEquals(listOf("stop", "start", "stop", "stop"), calls, "idempotent: transmit ignores a stop when idle")
    }

    @Test
    fun `a press transmit refuses arms no timers`() {
        startAccepted = false
        dispatcher.down(SCREEN)
        scheduler.advance(TX_CAP_MS)
        assertEquals(listOf("start"), calls, "no warning or cap for a denied or ignored press")
        dispatcher.up(SCREEN)
        startAccepted = true
        dispatcher.down(SCREEN)
        assertEquals(listOf("start", "stop", "start"), calls, "the next press tries again")
    }

    private companion object {
        const val SCREEN = "screen"
        const val KEY = "key"
        const val GATT = "gatt"
    }
}
