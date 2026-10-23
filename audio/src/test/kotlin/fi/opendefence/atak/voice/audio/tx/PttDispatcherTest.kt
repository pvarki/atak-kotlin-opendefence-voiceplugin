// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/PttDispatcherTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.tx

import fi.opendefence.atak.voice.audio.ManualScheduler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The dispatcher, rewritten without MockK or Robolectric: transmit is a recording fake and the timers run on a
 * manual clock. XV's latched mode, slots and owner tracking are not ported, nor its source enum: ids are opaque,
 * except VOX's.
 */
class PttDispatcherTest {
    private val scheduler = ManualScheduler()
    private val calls = mutableListOf<String>()
    private val starts = mutableListOf<String>() // the input each start was for
    private val bursts = mutableListOf<Int>() // and the number it was told: VOX's, or 0 for a press
    private var startAccepted = true
    private val dispatcher =
        PttDispatcher(
            scheduler = scheduler,
            start = { id, burst ->
                calls += "start"
                starts += id
                bursts += burst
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

    // ---- VOX's id (VOICE-ROADMAP M6c) ----

    @Test
    fun `transmit is told VOX's number, and 0 for a press`() {
        assertTrue(dispatcher.down(INPUT_VOX, -2))
        dispatcher.up(INPUT_VOX)
        assertTrue(dispatcher.down(SCREEN))
        assertEquals(listOf(INPUT_VOX, SCREEN), starts)
        assertEquals(listOf(-2, 0), bursts)
    }

    @Test
    fun `VOX begins a burst only with nothing held or locked out, and holds its id only for a burst it began`() {
        dispatcher.down(SCREEN)
        assertFalse(dispatcher.down(INPUT_VOX, -2), "a screen held: VOX never joins a burst")
        dispatcher.up(SCREEN)
        dispatcher.down(KEY)
        scheduler.advance(TX_CAP_MS)
        assertFalse(dispatcher.down(INPUT_VOX, -3), "a key locked out after the cap, still held")
        assertEquals(listOf(SCREEN, KEY), starts, "transmit never heard VOX")
        dispatcher.up(KEY)
        startAccepted = false
        assertFalse(dispatcher.down(INPUT_VOX, -4), "transmit refused it")
        assertEquals(0, scheduler.queued, "a refused open arms no timers")
        startAccepted = true
        calls.clear()
        assertTrue(dispatcher.down(SCREEN), "VOX left the held set, so the screen begins a burst of its own")
        assertEquals(listOf("start"), calls, "with no stop for VOX")
    }

    @Test
    fun `any other input ends VOX's burst before its own begins, with the timers armed from the press`() {
        assertTrue(dispatcher.down(INPUT_VOX, -2))
        scheduler.advance(10_000)
        assertTrue(dispatcher.down(SCREEN), "the press begins a burst of its own")
        assertEquals(listOf("start", "stop", "start"), calls)
        assertEquals(listOf(INPUT_VOX, SCREEN), starts)
        scheduler.advance(TX_CAP_MS - WARN_LEAD_MS - 1)
        assertEquals(listOf("start", "stop", "start"), calls, "VOX's timers went with its burst")
        scheduler.advance(1)
        assertEquals("warn@35000", calls.last(), "the press's run from the press")
        dispatcher.up(INPUT_VOX)
        assertEquals("warn@35000", calls.last(), "VOX's late up ends nothing: it no longer holds the burst")
        dispatcher.up(SCREEN)
        assertEquals("stop", calls.last())
    }

    @Test
    fun `forgetVox drops VOX's id with no stop, disarms the timers, and ends its lock-out`() {
        assertTrue(dispatcher.down(INPUT_VOX, -2))
        dispatcher.forgetVox() // transmit ended VOX's burst itself
        assertEquals(listOf("start"), calls, "no stop")
        assertEquals(0, scheduler.queued, "nothing held: the warning and the cap are disarmed")
        dispatcher.up(INPUT_VOX)
        assertEquals(listOf("start"), calls, "VOX's id is no longer held, so its up stops nothing")

        assertTrue(dispatcher.down(INPUT_VOX, -3))
        scheduler.advance(TX_CAP_MS)
        dispatcher.forgetVox()
        assertTrue(dispatcher.down(INPUT_VOX, -4), "forgetVox ended VOX's lock-out")
    }

    @Test
    fun `forgetVox leaves a press alone, whose warning and cap still come and whose release still stops it`() {
        dispatcher.down(SCREEN)
        dispatcher.forgetVox()
        scheduler.advance(TX_CAP_MS)
        assertEquals(listOf("start", "warn@25000", "cap@30000"), calls)
        dispatcher.up(SCREEN) // ends its lock-out
        dispatcher.down(KEY)
        dispatcher.forgetVox()
        dispatcher.up(KEY)
        assertEquals(listOf("start", "warn@25000", "cap@30000", "start", "stop"), calls)
    }

    @Test
    fun `the cap locks VOX out until its up or forgetVox`() {
        var b = -2
        for (end in listOf({ dispatcher.up(INPUT_VOX) }, { dispatcher.forgetVox() })) {
            assertTrue(dispatcher.down(INPUT_VOX, b--))
            scheduler.advance(TX_CAP_MS)
            assertEquals("cap@${scheduler.now}", calls.last())
            assertFalse(dispatcher.down(INPUT_VOX, b--), "locked out")
            end()
            assertTrue(dispatcher.down(INPUT_VOX, b--), "free again")
            dispatcher.up(INPUT_VOX)
        }
        assertEquals(listOf(-2, -4, -5, -7), bursts, "transmit heard only the opens that were not locked out")
    }

    private companion object {
        const val SCREEN = "screen"
        const val KEY = "key"
        const val GATT = "gatt"
    }
}
