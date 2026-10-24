// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core

import fi.opendefence.atak.voice.core.wire.Mumble
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

// Server messages for tests, built the way Murmur sends them: unset fields stay unset.

internal fun channel(
    id: Int,
    parent: Int? = null,
    name: String? = null,
    temporary: Boolean? = null,
): Mumble.ChannelState =
    Mumble.ChannelState
        .newBuilder()
        .also { b ->
            b.setChannelId(id)
            parent?.let { b.setParent(it) }
            name?.let { b.setName(it) }
            temporary?.let { b.setTemporary(it) }
        }.build()

internal fun channelRemove(id: Int): Mumble.ChannelRemove =
    Mumble.ChannelRemove
        .newBuilder()
        .setChannelId(id)
        .build()

internal fun user(
    session: Int,
    name: String? = null,
    channel: Int? = null,
    actor: Int? = null,
    mute: Boolean? = null,
    deaf: Boolean? = null,
    listenAdd: List<Int> = emptyList(),
    listenRemove: List<Int> = emptyList(),
): Mumble.UserState =
    Mumble.UserState
        .newBuilder()
        .also { b ->
            b.setSession(session)
            name?.let { b.setName(it) }
            channel?.let { b.setChannelId(it) }
            actor?.let { b.setActor(it) }
            mute?.let { b.setMute(it) }
            deaf?.let { b.setDeaf(it) }
            b.addAllListeningChannelAdd(listenAdd)
            b.addAllListeningChannelRemove(listenRemove)
        }.build()

internal fun userRemove(
    session: Int,
    reason: String? = null,
): Mumble.UserRemove =
    Mumble.UserRemove
        .newBuilder()
        .also { b ->
            b.setSession(session)
            reason?.let { b.setReason(it) }
        }.build()

internal fun sync(
    session: Int,
    maxBandwidth: Int? = null,
): Mumble.ServerSync =
    Mumble.ServerSync
        .newBuilder()
        .also { b ->
            b.setSession(session)
            maxBandwidth?.let { b.setMaxBandwidth(it) }
        }.build()

internal fun permissions(
    channel: Int,
    bits: Int,
): Mumble.PermissionQuery =
    Mumble.PermissionQuery
        .newBuilder()
        .setChannelId(channel)
        .setPermissions(bits)
        .build()

/** A flush; Murmur's carries the channel the client last queried and our permissions there. */
internal fun flush(
    channel: Int? = null,
    bits: Int? = null,
): Mumble.PermissionQuery =
    Mumble.PermissionQuery
        .newBuilder()
        .also { b ->
            b.setFlush(true)
            channel?.let { b.setChannelId(it) }
            bits?.let { b.setPermissions(it) }
        }.build()

internal fun denied(
    type: Mumble.PermissionDenied.DenyType,
    channel: Int? = null,
    permission: Int? = null,
): Mumble.PermissionDenied =
    Mumble.PermissionDenied
        .newBuilder()
        .also { b ->
            b.setType(type)
            channel?.let { b.setChannelId(it) }
            permission?.let { b.setPermission(it) }
        }.build()

internal fun reject(
    type: Mumble.Reject.RejectType,
    reason: String? = null,
): Mumble.Reject =
    Mumble.Reject
        .newBuilder()
        .also { b ->
            b.setType(type)
            reason?.let { b.setReason(it) }
        }.build()

/** Mumble permission bits (PV enforce.py at 841f2da). */
internal const val ENTER = 0x04
internal const val SPEAK = 0x08
internal const val LISTEN = 0x800

/** A server-to-client Opus voice packet; values below 0x4000. [context] says how it reached us, 0 our channel. */
internal fun voicePacket(
    session: Int,
    sequence: Int,
    opus: ByteArray,
    terminator: Boolean = false,
    context: Int = 0,
): ByteArray {
    val out = ByteArrayOutputStream()

    fun varint(v: Int) {
        require(v in 0 until 0x4000)
        if (v < 0x80) {
            out.write(v)
        } else {
            out.write((v shr 8) or 0x80)
            out.write(v and 0xFF)
        }
    }
    out.write(0x80 or context) // Opus
    varint(session)
    varint(sequence)
    varint(opus.size or (if (terminator) 0x2000 else 0))
    out.write(opus)
    return out.toByteArray()
}

/**
 * Runs [block] and records what the ODVoice logger writes meanwhile, from any thread: the block's result and the
 * records. The logger's level is restored afterwards, since a TIMING line lowers it.
 */
internal fun <T> logging(block: () -> T): Pair<T, List<LogRecord>> {
    val records = Collections.synchronizedList(mutableListOf<LogRecord>())
    val handler =
        object : Handler() {
            override fun publish(record: LogRecord) {
                records += record
            }

            override fun flush() = Unit

            override fun close() = Unit
        }
    val level = log.level
    log.addHandler(handler)
    val result =
        try {
            block()
        } finally {
            log.removeHandler(handler)
            log.level = level
        }
    return result to synchronized(records) { records.toList() }
}

/** Records what the ODVoice logger writes, from any thread, while [block] runs. */
internal fun logged(block: () -> Unit): List<LogRecord> = logging(block).second

/** The messages of the AUDIT lines in [records]. */
internal fun audits(records: List<LogRecord>): List<String> = records.filter { it.level == Audit }.map { it.message }

/** The messages of the INFO lines in [records]. */
internal fun infos(records: List<LogRecord>): List<String> = records.filter { it.level == Level.INFO }.map { it.message }

/** The messages of the WARNING lines in [records]. */
internal fun warnings(records: List<LogRecord>): List<String> = records.filter { it.level == Level.WARNING }.map { it.message }

/** The TIMING lines in [records], each at FINE and ending in its monotonic time, which is cut off here. */
internal fun timings(records: List<LogRecord>): List<String> =
    records.filter { it.message.startsWith("TIMING ") }.map {
        assertEquals(Level.FINE, it.level, it.message)
        assertNotNull(Regex("TIMING (.+) t=\\d+").matchEntire(it.message), it.message).groupValues[1]
    }
