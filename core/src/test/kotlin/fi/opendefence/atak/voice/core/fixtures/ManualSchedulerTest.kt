// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.fixtures

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ManualSchedulerTest {
    private val scheduler = ManualScheduler()
    private val ran = mutableListOf<String>()

    @Test
    fun `nothing runs until the test pumps, then in submission order`() {
        scheduler.execute { ran += "a" }
        scheduler.execute { ran += "b" }
        assertEquals(emptyList(), ran)
        assertEquals(2, scheduler.pending)
        scheduler.runUntilIdle()
        assertEquals(listOf("a", "b"), ran)
    }

    @Test
    fun `runUntilIdle runs work that tasks submit for now, but not delayed work`() {
        scheduler.execute { scheduler.execute { ran += "nested" } }
        scheduler.schedule({ ran += "later" }, 10, TimeUnit.MILLISECONDS)
        scheduler.runUntilIdle()
        assertEquals(listOf("nested"), ran)
        assertEquals(0, scheduler.now)
    }

    @Test
    fun `advance runs delayed tasks at their time, in time order`() {
        scheduler.schedule({ ran += "20@${scheduler.now}" }, 20, TimeUnit.MILLISECONDS)
        scheduler.schedule({ ran += "10@${scheduler.now}" }, 10, TimeUnit.MILLISECONDS)
        scheduler.advance(15)
        assertEquals(listOf("10@10"), ran)
        scheduler.advance(5)
        assertEquals(listOf("10@10", "20@20"), ran)
        assertEquals(20, scheduler.now)
    }

    @Test
    fun `fixed rate repeats and fixed delay counts from the run`() {
        val rate = scheduler.scheduleAtFixedRate({ ran += "r${scheduler.now}" }, 0, 10, TimeUnit.MILLISECONDS)
        scheduler.scheduleWithFixedDelay({ ran += "d${scheduler.now}" }, 5, 20, TimeUnit.MILLISECONDS)
        scheduler.advance(25)
        assertEquals(listOf("r0", "d5", "r10", "r20", "d25"), ran)
        rate.cancel(false)
        scheduler.advance(20)
        assertEquals(listOf("r0", "d5", "r10", "r20", "d25", "d45"), ran)
    }

    @Test
    fun `a cancelled task never runs and a callable yields its value`() {
        scheduler.schedule({ ran += "x" }, 1, TimeUnit.MILLISECONDS).cancel(false)
        val value = scheduler.schedule<Int>({ 42 }, 2, TimeUnit.MILLISECONDS)
        scheduler.advance(5)
        assertEquals(emptyList(), ran)
        assertEquals(42, value.get())
    }

    @Test
    fun `a cancelled task is not pending and does not block termination`() {
        scheduler.schedule({ ran += "x" }, 10, TimeUnit.SECONDS).cancel(false)
        assertEquals(0, scheduler.pending)
        scheduler.shutdown()
        assertTrue(scheduler.isTerminated)
    }

    @Test
    fun `after shutdown submissions are rejected and shutdownNow returns the queue`() {
        scheduler.execute { ran += "queued" }
        assertEquals(1, scheduler.shutdownNow().size)
        assertTrue(scheduler.isShutdown && scheduler.isTerminated)
        assertFailsWith<RejectedExecutionException> { scheduler.execute { ran += "late" } }
        scheduler.runUntilIdle()
        assertEquals(emptyList(), ran)
    }
}
