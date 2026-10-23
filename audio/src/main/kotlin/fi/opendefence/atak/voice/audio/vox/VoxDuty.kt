// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

/** D3's window: VOX may be on air for at most half of any 2 minutes. */
internal const val DUTY_WINDOW_MS = 120_000L

/** More than this on air within any [DUTY_WINDOW_MS] pauses VOX (D3); exactly half does not. */
internal const val DUTY_MAX_MS = DUTY_WINDOW_MS / 2

/**
 * VOX's time on air (D3, VOICE-ROADMAP M6c), on the audio thread, in ms of one monotonic clock: a span from each taken
 * open to its burst's end, the running one included. Only the trailing [DUTY_WINDOW_MS] counts, so a span is dropped
 * once it ended before the window. In memory only: a lift clears it, and a restart starts it empty, while a pause
 * outlives both in VoxPauseMark.
 */
internal class VoxDuty {
    private class Span(
        val start: Long,
        val end: Long,
    )

    private val spans = ArrayDeque<Span>() // closed, oldest first
    private var openedAt: Long? = null // the running span's start

    fun open(t: Long) {
        openedAt = t
    }

    fun close(t: Long) {
        val start = openedAt ?: return
        spans.addLast(Span(start, t))
        openedAt = null
    }

    /** The time on air from [t] - [DUTY_WINDOW_MS] to [t], the running span included. */
    fun usedMs(t: Long): Long {
        val from = t - DUTY_WINDOW_MS
        while (spans.isNotEmpty() && spans.first().end <= from) spans.removeFirst()
        val running = openedAt?.let { t - maxOf(it, from) } ?: 0L
        return running + spans.sumOf { it.end - maxOf(it.start, from) }
    }

    fun clear() {
        spans.clear()
        openedAt = null
    }
}
