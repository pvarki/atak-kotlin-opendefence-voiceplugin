// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.fixtures

import java.util.PriorityQueue
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.Delayed
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.RunnableScheduledFuture
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * A single-thread scheduler driven by the test (plan §11.8). Every task, delayed or not, waits in the queue
 * until the test calls [runUntilIdle] or [advance], and runs on the test's thread. Time is virtual and starts
 * at 0 ms. Other threads may submit while the test pumps; after shutdown, submissions are rejected, as from a
 * real executor.
 */
class ManualScheduler :
    AbstractExecutorService(),
    ScheduledExecutorService {
    /** Virtual time in milliseconds. */
    @Volatile
    var now: Long = 0
        private set

    private val queue = PriorityQueue<Task<*>>()
    private var order = 0L
    private var shutdown = false

    /** Tasks waiting, due or not; cancelled tasks do not count. */
    val pending: Int @Synchronized get() = queue.count { !it.isCancelled }

    /** Runs every task due now, including tasks they submit for now; time does not move. */
    fun runUntilIdle() {
        while (true) (takeDue(now) ?: return).run()
    }

    /** Moves time forward by [ms], running each task when its time comes, in time then submission order. */
    fun advance(ms: Long) {
        require(ms >= 0) { "time only moves forward" }
        val end = now + ms
        while (true) {
            val task = takeDue(end) ?: break
            now = maxOf(now, task.time)
            task.run()
        }
        now = end
        runUntilIdle()
    }

    @Synchronized
    private fun takeDue(limit: Long): Task<*>? {
        while (true) {
            val head = queue.peek() ?: return null
            if (head.isCancelled) {
                queue.poll()
                continue
            }
            return if (head.time <= limit) queue.poll() else null
        }
    }

    @Synchronized
    private fun <V> enqueue(task: Task<V>): Task<V> {
        if (shutdown) throw RejectedExecutionException("ManualScheduler is shut down")
        task.order = order++
        queue.add(task)
        return task
    }

    override fun execute(command: Runnable) {
        enqueue(Task(Executors.callable(command, Unit), now, 0))
    }

    override fun schedule(
        command: Runnable,
        delay: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> = enqueue(Task(Executors.callable(command, Unit), now + unit.toMillis(delay), 0))

    override fun <V> schedule(
        callable: Callable<V>,
        delay: Long,
        unit: TimeUnit,
    ): ScheduledFuture<V> = enqueue(Task(callable, now + unit.toMillis(delay), 0))

    override fun scheduleAtFixedRate(
        command: Runnable,
        initialDelay: Long,
        period: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> {
        require(period > 0) { "period must be positive" }
        return enqueue(Task(Executors.callable(command, Unit), now + unit.toMillis(initialDelay), unit.toMillis(period)))
    }

    override fun scheduleWithFixedDelay(
        command: Runnable,
        initialDelay: Long,
        delay: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> {
        require(delay > 0) { "delay must be positive" }
        return enqueue(Task(Executors.callable(command, Unit), now + unit.toMillis(initialDelay), -unit.toMillis(delay)))
    }

    @Synchronized
    override fun shutdown() {
        shutdown = true
    }

    @Synchronized
    override fun shutdownNow(): List<Runnable> {
        shutdown = true
        return queue.toList().also { queue.clear() }
    }

    @Synchronized
    override fun isShutdown(): Boolean = shutdown

    @Synchronized
    override fun isTerminated(): Boolean = shutdown && queue.none { !it.isCancelled }

    override fun awaitTermination(
        timeout: Long,
        unit: TimeUnit,
    ): Boolean = isTerminated

    // period > 0: fixed rate; period < 0: fixed delay (as in ScheduledThreadPoolExecutor); 0: once.
    private inner class Task<V>(
        callable: Callable<V>,
        var time: Long,
        private val period: Long,
    ) : FutureTask<V>(callable),
        RunnableScheduledFuture<V> {
        var order = 0L

        override fun isPeriodic(): Boolean = period != 0L

        override fun getDelay(unit: TimeUnit): Long = unit.convert(time - now, TimeUnit.MILLISECONDS)

        override fun compareTo(other: Delayed): Int {
            val that = other as Task<*>
            return compareValuesBy(this, that, { it.time }, { it.order })
        }

        override fun run() {
            if (!isPeriodic) {
                super.run()
            } else if (runAndReset()) {
                time = if (period > 0) time + period else now - period
                synchronized(this@ManualScheduler) {
                    if (!shutdown) {
                        order = this@ManualScheduler.order++
                        queue.add(this)
                    }
                }
            }
        }
    }
}
