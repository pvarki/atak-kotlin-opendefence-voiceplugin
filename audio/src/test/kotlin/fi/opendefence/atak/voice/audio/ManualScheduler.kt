// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio

import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.Delayed
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * A single-thread scheduler on a manual clock (plan §11.8): every task, delayed or not, waits until the test calls
 * [runUntilIdle] or [advance], and then runs on the test's thread in time order.
 */
class ManualScheduler :
    AbstractExecutorService(),
    ScheduledExecutorService {
    var now = 0L
        private set

    private var sequence = 0L
    private val tasks = mutableListOf<Task<*>>()
    private var shutdown = false
    private val byTime = compareBy<Task<*>>({ it.at }, { it.order })

    /** Tasks still due, delayed or not. */
    val queued: Int
        get() = tasks.count { !it.isCancelled }

    inner class Task<V>(
        val at: Long,
        val order: Long,
        private val body: () -> V,
    ) : ScheduledFuture<V> {
        private var cancelled = false
        private var done = false
        private var value: V? = null

        fun run() {
            if (cancelled) return
            done = true
            value = body()
        }

        override fun getDelay(unit: TimeUnit): Long = unit.convert(at - now, TimeUnit.MILLISECONDS)

        override fun compareTo(other: Delayed): Int = getDelay(TimeUnit.MILLISECONDS).compareTo(other.getDelay(TimeUnit.MILLISECONDS))

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            if (done || cancelled) return false
            cancelled = true
            return true
        }

        override fun isCancelled(): Boolean = cancelled

        override fun isDone(): Boolean = done || cancelled

        override fun get(): V = checkNotNull(value) { "not run" }

        override fun get(
            timeout: Long,
            unit: TimeUnit,
        ): V = get()
    }

    private fun <V> add(
        delayMs: Long,
        body: () -> V,
    ): Task<V> {
        check(!shutdown) { "scheduler shut down" }
        return Task(now + delayMs, sequence++, body).also { tasks += it }
    }

    /** The thread is busy in a call for [ms]: the clock moves on and nothing runs; overdue tasks run next. */
    fun block(ms: Long) {
        now += ms
    }

    /** Runs every task due now, including those they schedule for now. */
    fun runUntilIdle() = advance(0)

    /** Moves the clock forward by [ms], running each task as its time comes. */
    fun advance(ms: Long) {
        val until = now + ms
        while (true) {
            val next = tasks.filter { !it.isCancelled && it.at <= until }.minWithOrNull(byTime) ?: break
            tasks -= next
            now = maxOf(now, next.at)
            next.run()
        }
        tasks.removeAll { it.isCancelled }
        now = until
    }

    override fun execute(command: Runnable) {
        add(0) { command.run() }
    }

    override fun schedule(
        command: Runnable,
        delay: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> = add(unit.toMillis(delay)) { command.run() }

    override fun <V> schedule(
        callable: Callable<V>,
        delay: Long,
        unit: TimeUnit,
    ): ScheduledFuture<V> = add(unit.toMillis(delay)) { callable.call() }

    override fun scheduleAtFixedRate(
        command: Runnable,
        initialDelay: Long,
        period: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> = throw UnsupportedOperationException("no periodic tasks in :audio")

    override fun scheduleWithFixedDelay(
        command: Runnable,
        initialDelay: Long,
        delay: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> = throw UnsupportedOperationException("no periodic tasks in :audio")

    override fun shutdown() {
        shutdown = true
    }

    override fun shutdownNow(): MutableList<Runnable> {
        shutdown = true
        tasks.clear()
        return mutableListOf()
    }

    override fun isShutdown(): Boolean = shutdown

    override fun isTerminated(): Boolean = shutdown && tasks.isEmpty()

    override fun awaitTermination(
        timeout: Long,
        unit: TimeUnit,
    ): Boolean = isTerminated

    /** A [schedule]-shaped function for code that takes one, such as TrackSink. */
    fun delayed(): (Long, Runnable) -> () -> Unit =
        { ms, task ->
            val future = schedule(task, ms, TimeUnit.MILLISECONDS)
            val cancel: () -> Unit = { future.cancel(false) }
            cancel
        }
}
