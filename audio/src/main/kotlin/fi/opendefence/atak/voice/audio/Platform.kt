// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio

import android.util.Log
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** The plugin's one logcat tag, as in :core; security events log as Log.e(TAG, "AUDIT ..."). */
internal const val TAG = "ODVoice"

/** Runs [task] on this scheduler [ms] from now. */
internal fun ScheduledExecutorService.after(
    ms: Long,
    task: () -> Unit,
): ScheduledFuture<*> = schedule(Runnable(task), ms, TimeUnit.MILLISECONDS)

/**
 * At most one WARNING of a kind this often: refused binder input and failed listener calls (plan §11.6), a full
 * playback queue, failing decoders.
 */
internal const val WARN_EVERY_MS = 10_000L

/** One kind of WARNING, logged at most once per [WARN_EVERY_MS], from any thread; the first one always logs. */
internal class WarnLimiter(
    private val now: () -> Long,
) {
    private val last = AtomicLong(-WARN_EVERY_MS)

    fun warn(line: String) {
        val t = now()
        val previous = last.get()
        if (t - previous >= WARN_EVERY_MS && last.compareAndSet(previous, t)) Log.w(TAG, line)
    }
}
