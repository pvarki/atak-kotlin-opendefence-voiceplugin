package fi.opendefence.atak.voice.audio.gatt

import android.util.Log
import fi.opendefence.atak.voice.audio.ManualScheduler
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val ADDRESS = "12:34:56:78:9A:BC"
private val CONFIG =
    GattPttConfig(
        "Btn-",
        UUID.fromString("0000aaa0-0000-1000-8000-00805f9b34fb"),
        UUID.fromString("0000aaa1-0000-1000-8000-00805f9b34fb"),
        0x01,
    )

/** One connection of [FakePort]: when it was made, and whether it waits with autoConnect. */
private class Conn(
    val at: Long,
    val auto: Boolean,
)

/** The platform as the link sees it: each call recorded, each answer set by the test. */
private class FakePort(
    private val scheduler: ManualScheduler,
) : GattPort<Conn> {
    var on = true
    var refuse = false
    var discoverStarts = true
    var offers: GattPttConfig? = CONFIG
    var subscribeStarts = true
    val connects = mutableListOf<Conn>()
    val discovers = mutableListOf<Conn>()
    val subscribes = mutableListOf<GattPttConfig>()
    val closes = mutableListOf<Conn>()

    override fun isOn() = on

    override fun connect(autoConnect: Boolean) = if (refuse) null else Conn(scheduler.now, autoConnect).also { connects += it }

    override fun discover(connection: Conn) = discoverStarts.also { discovers += connection }

    override fun find(
        connection: Conn,
        configs: List<GattPttConfig>,
    ) = offers?.takeIf { it in configs }

    override fun subscribe(
        connection: Conn,
        config: GattPttConfig,
    ) = subscribeStarts.also { if (it) subscribes += config }

    override fun close(connection: Conn) {
        closes += connection
    }
}

/**
 * The reader's link on the manual clock: up only once the device confirmed the subscription,
 * reported down once per loss, the reconnect backoff, Bluetooth off and on, and nothing from an older connection or
 * after the close.
 */
class GattPttLinkTest {
    private val scheduler = ManualScheduler()
    private val port = FakePort(scheduler)
    private val edges = mutableListOf<Boolean>()
    private val links = mutableListOf<Boolean>()
    private var offs = 0
    private val link = GattPttLink(port, listOf(CONFIG), ADDRESS, scheduler, { edges += it }, { links += it }, { offs++ })

    @BeforeTest
    fun clearLog() = Log.lines.clear()

    private fun value(v: Int) = byteArrayOf(v.toByte())

    /** The newest connection comes up, finds the config and has its CCCD write confirmed. */
    private fun upNewest(): Conn {
        val c = port.connects.last()
        link.connected(c)
        link.discovered(c, true)
        link.subscribed(c, true)
        return c
    }

    private fun up(): Conn {
        link.open()
        return upNewest()
    }

    /** The newest connection fails at once; returns the delay to the next connection and whether it waits. */
    private fun failAndWait(): Pair<Long, Boolean> {
        val before = port.connects.size
        val failedAt = scheduler.now
        link.disconnected(port.connects.last())
        advanceUntil { port.connects.size > before }
        return port.connects.last().at - failedAt to port.connects.last().auto
    }

    /** Advances the clock a second at a time until [done], failing after [limitMs] rather than hanging. */
    private fun advanceUntil(
        limitMs: Long = 600_000,
        done: () -> Boolean,
    ) {
        val end = scheduler.now + limitMs
        while (!done()) {
            assertTrue(scheduler.now < end, "nothing happened within $limitMs ms")
            scheduler.advance(1_000)
        }
    }

    @Test
    fun `the link is up, and notifications are edges, only once the device confirmed the subscription`() {
        link.open()
        val c = port.connects.single()
        assertEquals(false, c.auto, "the first connect is direct")
        link.connected(c)
        assertEquals(listOf(c), port.discovers)
        link.discovered(c, true)
        assertEquals(listOf(CONFIG), port.subscribes)
        link.notified(c, value(1))
        assertEquals(emptyList(), links, "connected before the CCCD write was confirmed")
        assertEquals(emptyList(), edges)
        link.subscribed(c, true)
        assertEquals(listOf(true), links)
        link.subscribed(c, true) // a repeated answer
        assertEquals(listOf(true), links)
        link.notified(c, value(1))
        link.notified(c, value(1))
        link.notified(c, value(0))
        assertEquals(listOf(true, false), edges, "an edge only on a change of the masked bit")
        assertTrue(Log.lines.none { ADDRESS in it }, "a full address in the log")
        assertTrue(Log.lines.any { "12:XX:XX:XX:XX:BC" in it })
    }

    @Test
    fun `direct reconnects back off 2, 4, 8 and 16 s, then wait with autoConnect`() {
        link.open()
        assertEquals(
            listOf(2_000L to false, 4_000L to false, 8_000L to false, 16_000L to false, 5_000L to true, 5_000L to true),
            List(6) { failAndWait() },
        )
        assertEquals(5, Log.lines.count { it.endsWith(": connecting") }, "every direct connect is logged")
        assertEquals(1, Log.lines.count { it.endsWith(": waiting for the device (autoConnect)") }, "the first wait only")
    }

    @Test
    fun `a loss after a link reports it down once and reconnects with autoConnect at once, with nothing scheduled`() {
        link.open()
        repeat(3) { failAndWait() } // the backoff has grown
        val c = upNewest()
        Log.lines.clear()
        link.disconnected(c)
        link.disconnected(c)
        assertEquals(listOf(true, false), links)
        assertEquals(listOf(c), port.closes.takeLast(1))
        assertEquals(5, port.connects.size, "reconnected at once")
        assertEquals(true, port.connects.last().auto, "the platform holds the connection, not an app timer")
        assertEquals(0, scheduler.queued, "an app timer")
        assertEquals(listOf("I/ODVoice: PTT device 12:XX:XX:XX:XX:BC: waiting for the device (autoConnect)"), Log.lines)
        link.notified(c, value(1))
        assertEquals(emptyList(), edges, "the lost connection's notification")
        upNewest()
        assertEquals(listOf(true, false, true), links)
    }

    @Test
    fun `a connection that is not subscribed within the setup timeout is lost and retried`() {
        link.open()
        val c = port.connects.single()
        link.connected(c) // discovery started, never answered
        scheduler.advance(SETUP_TIMEOUT_MS - 1)
        assertEquals(emptyList(), port.closes, "dropped before the timeout")
        scheduler.advance(1)
        assertEquals(listOf(c), port.closes)
        assertEquals(emptyList(), links, "a link that was never up reported")
        assertTrue(Log.lines.any { "not subscribed within 15 s" in it })
        assertTrue(Log.lines.none { ADDRESS in it }, "a full address in the log")
        advanceUntil { port.connects.size > 1 }
        assertEquals(false, port.connects.last().auto, "retried directly, on the backoff")
        val d = port.connects.last()
        link.connected(d)
        link.discovered(d, true) // the CCCD write never answered
        scheduler.advance(SETUP_TIMEOUT_MS)
        assertEquals(listOf(c, d), port.closes)
    }

    @Test
    fun `the setup timeout ends with the subscription, a loss and the close`() {
        up()
        assertEquals(0, scheduler.queued, "a timer left after the subscription")
        scheduler.advance(SETUP_TIMEOUT_MS)
        assertEquals(listOf(true), links, "the timeout dropped a link that was up")

        val other = GattPttLink(port, listOf(CONFIG), ADDRESS, scheduler, {}, { links += it }, {})
        other.open()
        val c = port.connects.last()
        other.connected(c)
        other.connected(c) // a repeated callback arms no second timer
        assertEquals(1, scheduler.queued)
        other.close()
        assertEquals(0, scheduler.queued, "a timer left after the close")
    }

    @Test
    fun `a failed reconnect after a loss waits again with autoConnect`() {
        link.disconnected(up())
        assertEquals(5_000L to true, failAndWait())
        assertEquals(5_000L to true, failAndWait())
    }

    @Test
    fun `a refused CCCD write is a loss that keeps the backoff growing`() {
        link.open()
        val delays =
            List(3) {
                val c = port.connects.last()
                link.connected(c)
                link.discovered(c, true)
                link.subscribed(c, false)
                assertEquals(c, port.closes.last())
                val failedAt = scheduler.now
                advanceUntil { port.connects.last() !== c }
                port.connects.last().at - failedAt
            }
        assertEquals(listOf(2_000L, 4_000L, 8_000L), delays, "a link that never subscribes still backs off")
        assertEquals(emptyList(), links, "never connected")
    }

    @Test
    fun `a discovery that fails or cannot start, and a subscribe that cannot start, are losses`() {
        link.open()
        port.discoverStarts = false
        link.connected(port.connects.last())
        assertEquals(1, port.closes.size)
        scheduler.advance(2_000)
        port.discoverStarts = true
        link.connected(port.connects.last())
        link.discovered(port.connects.last(), false)
        assertEquals(2, port.closes.size)
        scheduler.advance(4_000)
        port.subscribeStarts = false
        link.connected(port.connects.last())
        link.discovered(port.connects.last(), true)
        assertEquals(3, port.closes.size)
        assertEquals(emptyList(), links)
    }

    @Test
    fun `a device that offers no known characteristic is closed and never retried`() {
        port.offers = null
        link.open()
        val c = port.connects.single()
        link.connected(c)
        link.discovered(c, true)
        assertEquals(listOf(c), port.closes)
        scheduler.advance(600_000)
        link.bluetooth(false)
        link.bluetooth(true)
        assertEquals(1, port.connects.size, "retried")
        assertEquals(emptyList(), links)
        assertEquals(0, offs)
    }

    @Test
    fun `a refused connect retries`() {
        port.refuse = true
        link.open()
        scheduler.advance(2_000)
        port.refuse = false
        scheduler.advance(4_000)
        assertEquals(1, port.connects.size)
    }

    @Test
    fun `nothing is reported after the close`() {
        val c = up()
        link.close()
        assertEquals(listOf(c), port.closes)
        link.notified(c, value(1))
        link.disconnected(c)
        link.bluetooth(false)
        link.bluetooth(true)
        scheduler.advance(600_000)
        assertEquals(listOf(true), links, "the close reports nothing; the caller closed it")
        assertEquals(emptyList(), edges)
        assertEquals(0, offs)
        assertEquals(1, port.connects.size)
    }

    @Test
    fun `a close during a retry wait cancels the retry`() {
        link.open()
        link.disconnected(port.connects.single())
        link.close()
        scheduler.advance(600_000)
        assertEquals(1, port.connects.size)
    }

    @Test
    fun `a callback of an older connection does nothing`() {
        val old = up()
        link.disconnected(old)
        scheduler.advance(2_000)
        val discovers = port.discovers.size
        link.connected(old)
        link.discovered(old, true)
        link.subscribed(old, true)
        link.notified(old, value(1))
        link.disconnected(old)
        assertEquals(discovers, port.discovers.size)
        assertEquals(listOf(true, false), links)
        assertEquals(emptyList(), edges)
        assertEquals(1, port.closes.size, "the old connection's loss closed the new one")
    }

    @Test
    fun `Bluetooth off while linked reports the link down and the fault once, and on reconnects at once`() {
        val c = up()
        link.notified(c, value(1))
        link.bluetooth(false) // turning off
        link.bluetooth(false) // off
        assertEquals(listOf(c), port.closes, "the platform dropped the client: the connection goes")
        assertEquals(listOf(true, false), links, "the hold's link is reported down")
        assertEquals(1, offs)
        port.on = false
        scheduler.advance(60_000)
        assertEquals(1, port.connects.size, "a connect while off")
        assertEquals(1, offs, "reported once per loss")
        port.on = true
        link.bluetooth(true)
        assertEquals(2, port.connects.size, "on reconnects at once")
        assertEquals(false, port.connects.last().auto)
        upNewest()
        assertEquals(listOf(true, false, true), links)
        link.bluetooth(false)
        assertEquals(2, offs, "a new loss reports again")
    }

    @Test
    fun `Bluetooth off during the autoConnect wait closes the pending connection, and on starts the backoff over`() {
        link.open()
        repeat(5) { failAndWait() }
        val waiting = port.connects.last()
        assertTrue(waiting.auto)
        link.bluetooth(false)
        assertEquals(waiting, port.closes.last())
        link.bluetooth(true)
        assertEquals(false, port.connects.last().auto)
        assertEquals(2_000L to false, failAndWait())
    }

    @Test
    fun `an on with no off before it keeps the connection`() {
        val c = up()
        link.bluetooth(true)
        assertEquals(listOf(c), port.connects)
        assertEquals(emptyList(), port.closes)
    }

    @Test
    fun `Bluetooth found off at the open is reported once, and the reader polls until it is on`() {
        port.on = false
        link.open()
        assertEquals(1, offs)
        scheduler.advance(2_000)
        assertEquals(1, offs)
        assertEquals(emptyList(), port.connects)
        port.on = true
        scheduler.advance(4_000)
        assertEquals(1, port.connects.size)
    }
}
