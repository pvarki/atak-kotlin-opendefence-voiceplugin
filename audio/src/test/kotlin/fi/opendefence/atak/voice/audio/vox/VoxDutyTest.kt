// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import kotlin.test.Test
import kotlin.test.assertEquals

/** VOX's time on air over D3's sliding 2 minutes (VOICE-ROADMAP M6c). */
class VoxDutyTest {
    private val duty = VoxDuty()

    @Test
    fun `time on air counts only the trailing 2 minutes, the running span with it`() {
        duty.open(0)
        assertEquals(30_000L, duty.usedMs(30_000), "the running span")
        duty.close(30_000)
        duty.open(100_000)
        assertEquals(40_000L, duty.usedMs(110_000))
        assertEquals(50_000L, duty.usedMs(140_000), "the closed span from 20 s on, and the running one")
        assertEquals(60_000L, duty.usedMs(160_000), "the running span alone")
        assertEquals(DUTY_WINDOW_MS, duty.usedMs(300_000), "a span longer than the window fills it")
    }

    @Test
    fun `spans slide out of the window, and clear empties it`() {
        duty.open(0)
        duty.close(10_000)
        duty.open(20_000)
        duty.close(30_000)
        assertEquals(20_000L, duty.usedMs(120_000))
        assertEquals(15_000L, duty.usedMs(125_000), "the first span from 5 s on")
        assertEquals(10_000L, duty.usedMs(130_000), "the first span slid out")
        assertEquals(0L, duty.usedMs(150_000))
        duty.open(200_000)
        duty.clear()
        duty.close(210_000)
        assertEquals(0L, duty.usedMs(210_000), "the running span went with the rest")
    }
}
