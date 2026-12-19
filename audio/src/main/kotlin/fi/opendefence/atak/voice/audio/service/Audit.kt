package fi.opendefence.atak.voice.audio.service

import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.vox.VoxPause
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** After the first line of an AUDIT stream, at most one line for it this often, with the count since the last. */
internal const val REJECT_LOG_EVERY_MS = 60_000L

/** UIDs whose refusals are counted at once; the oldest is forgotten first, so the table stays bounded. */
internal const val REJECT_UIDS_MAX = 64

/** First-refusal lines of all UIDs together per [REJECT_LOG_EVERY_MS]; refusals of further new UIDs are counted. */
internal const val REJECT_FIRSTS_MAX = 8

/** Writes an AUDIT line: [count] 0 is a stream's first line, otherwise the hits since its last line. */
internal fun audit(
    line: String,
    count: Int,
) {
    Log.e(TAG, if (count == 0) "AUDIT $line" else "AUDIT $line count=$count")
}

/**
 * One AUDIT stream's rate limit (plan §11.6): any app can repeat what triggers an AUDIT line, and an unlimited line
 * would rotate the evidence out of logcat (logd prunes the noisiest UID first, which would be this APK's). [hit]
 * answers whether a line is due: 0 for the first hit, then at most once per [REJECT_LOG_EVERY_MS] the count of hits
 * since the last line, and null otherwise. Thread-safe.
 *
 * A limiter must outlive the service instance it serves: the service is bound-only, so any app recreates it by
 * binding and unbinding, and a limiter built with the instance would start clean each time. VoiceService holds
 * them for the process, and an [AuditMark] carries them over to the next process: with [primedAt], the time of the
 * last line any stream wrote, the first line is taken as written then.
 */
internal class AuditLimiter(
    private val now: () -> Long,
    primedAt: Long?,
) {
    /** A limiter with no line behind it. */
    constructor(now: () -> Long) : this(now, null)

    private var loggedAt = primedAt ?: 0L
    private var unlogged = if (primedAt == null) -1 else 0 // -1 until the first hit

    @Synchronized
    fun hit(): Int? {
        val t = now()
        if (unlogged < 0) {
            loggedAt = t
            unlogged = 0
            return 0
        }
        unlogged++
        if (t - loggedAt < REJECT_LOG_EVERY_MS) return null
        loggedAt = t
        return unlogged.also { unlogged = 0 }
    }
}

/**
 * AUDIT `<event> uid=<n>`, by default `caller_rejected uid=<n>` (plan §11.6): one [AuditLimiter] per UID, in a table
 * of at most [REJECT_UIDS_MAX] UIDs that forgets the oldest first. A caller that changes UID (each isolated process of
 * an app gets a new one) would earn a first line per UID, so at most [REJECT_FIRSTS_MAX] first lines are written per
 * [REJECT_LOG_EVERY_MS]; refusals of further new UIDs go to `<event> uids_over_limit`, itself rate-limited. The
 * callers' one is shared by every CallerGate of the process. With [primedAt] (see [AuditLimiter]) the window of first
 * lines is spent already. Lines go to [write].
 */
internal class RejectionLog(
    private val now: () -> Long,
    primedAt: Long?,
    private val write: (String, Int) -> Unit,
    private val event: String = "caller_rejected",
) {
    /** A log with no line behind it, writing through [audit]. */
    constructor(now: () -> Long) : this(now, null, ::audit)

    private val uids =
        object : LinkedHashMap<Int, AuditLimiter>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, AuditLimiter>): Boolean = size > REJECT_UIDS_MAX
        }
    private val overLimit = AuditLimiter(now, primedAt)
    private var windowAt = primedAt ?: -REJECT_LOG_EVERY_MS
    private var firsts = if (primedAt == null) 0 else REJECT_FIRSTS_MAX

    @Synchronized
    fun rejected(uid: Int) {
        val count = uids.getOrPut(uid) { AuditLimiter(now) }.hit() ?: return
        if (count > 0 || firstAllowed()) {
            write("$event uid=$uid", count)
        } else {
            overLimit.hit()?.let { write("$event uids_over_limit", it) }
        }
    }

    private fun firstAllowed(): Boolean {
        val t = now()
        if (t - windowAt >= REJECT_LOG_EVERY_MS) {
            windowAt = t
            firsts = 0
        }
        return firsts++ < REJECT_FIRSTS_MAX
    }
}

/**
 * AUDIT `vox_switch on` and `vox_switch off`: VOX's switch changed (Vox), which any code under ATAK's UID can do (plan
 * P19), and an off then an on lifts any pause. Each value is a stream of its own, limited as [AuditLimiter] says, so a
 * quick off and on both show at once. With [primedAt] (see [AuditLimiter]) a new process writes nothing before the
 * last line's minute is over. Lines go to [write].
 */
internal class VoxSwitchLog(
    now: () -> Long,
    primedAt: Long?,
    private val write: (String, Int) -> Unit,
) {
    private val ons = AuditLimiter(now, primedAt)
    private val offs = AuditLimiter(now, primedAt)

    fun switched(on: Boolean) {
        (if (on) ons else offs).hit()?.let { write(if (on) "vox_switch on" else "vox_switch off", it) }
    }
}

/**
 * AUDIT `vox_pause_lifted reason=<pause> by=<press|switch>`: a press or the switch going off lifted VOX's pause (Vox),
 * so VOX may send again, and any code under ATAK's UID can press or switch (plan P19). Each reason and lifter is a
 * stream of its own, limited as [AuditLimiter] says, so no count mixes two. With [primedAt] (see [AuditLimiter]) a new
 * process writes nothing before the last line's minute is over. Lines go to [write].
 */
internal class VoxLiftLog(
    now: () -> Long,
    primedAt: Long?,
    private val write: (String, Int) -> Unit,
) {
    private val presses = VoxPause.entries.associateWith { AuditLimiter(now, primedAt) }
    private val switches = VoxPause.entries.associateWith { AuditLimiter(now, primedAt) }

    fun lifted(
        pause: VoxPause,
        byPress: Boolean,
    ) {
        val limit = (if (byPress) presses else switches).getValue(pause)
        limit.hit()?.let { write("vox_pause_lifted reason=${pause.name} by=${if (byPress) "press" else "switch"}", it) }
    }
}

/**
 * The time (elapsedRealtime) of the last AUDIT line that any process of this APK wrote, kept in [file] so that the
 * limits survive process death too (plan §11.6). On API 31 to 33 any app holding KILL_BACKGROUND_PROCESSES, an
 * install-time permission, may kill this APK's cached process; with the limits in memory only, every cold start would
 * begin with each stream's first line due, as often as the process starts. A new process whose mark lies within
 * [REJECT_LOG_EVERY_MS] starts every limit from it ([primedAt]): it counts, and writes nothing before the minute is
 * over. [write] marks before each line, so a caller earns at most one write per line the limits allow.
 *
 * A missing or unreadable mark, or one ahead of the clock (an earlier boot), primes nothing: the limits start as
 * in a new boot. A mark of an earlier boot that falls within the minute only defers the first lines, counted.
 */
internal class AuditMark(
    private val file: File,
    private val now: () -> Long,
) {
    /** The mark this process found, when it lay within [REJECT_LOG_EVERY_MS] of the process's start. */
    val primedAt: Long? =
        read()?.let { mark ->
            val t = now()
            mark.takeIf { it <= t && t - it < REJECT_LOG_EVERY_MS }
        }

    /** Marks now, then writes the line through [audit]. */
    fun write(
        line: String,
        count: Int,
    ) {
        mark(now())
        audit(line, count)
    }

    private fun read(): Long? =
        try {
            file.readText().trim().toLongOrNull()
        } catch (_: IOException) {
            null // no mark yet
        }

    /**
     * Replaces the mark by an atomic move, so a reader finds the old one or the new one. A failed write keeps the old.
     * Files.move rather than File.renameTo, which does not replace an existing file on every platform (the JVM tests'
     * Windows hosts among them).
     */
    @Synchronized
    private fun mark(t: Long) {
        val next = File(file.path + ".new")
        try {
            next.writeText(t.toString())
            Files.move(next.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: IOException) {
            next.delete()
        }
    }
}
