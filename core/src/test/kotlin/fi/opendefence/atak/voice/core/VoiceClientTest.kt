// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core

import fi.opendefence.atak.voice.core.session.Event
import fi.opendefence.atak.voice.core.session.MumbleSession
import fi.opendefence.atak.voice.core.tls.Dial
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleVoicePacket
import java.io.IOException
import java.security.GeneralSecurityException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The link state machine of plan §11.4 and the hand-off rules of §11.3, on a ManualScheduler. */
class VoiceClientTest {
    private val rig = ClientRig()

    @AfterTest
    fun close() = rig.close()

    private fun parsed(
        session: Int,
        opus: ByteArray,
        last: Boolean = false,
        context: Int = 0,
    ) = MumbleVoicePacket.parse(voicePacket(session, 1, opus, last, context))!!

    /** Fails unless the next redial comes exactly [ms] after now. */
    private fun assertRedialAfter(ms: Long) {
        val gen = rig.client.generation
        rig.scheduler.advance(ms - 1)
        assertEquals(gen, rig.client.generation, "redialled before $ms ms")
        assertEquals(Link.BACKOFF, rig.state.link)
        rig.scheduler.advance(1)
        assertEquals(gen + 1, rig.client.generation, "no redial at $ms ms")
        assertEquals(Link.CONNECTING, rig.state.link)
    }

    @Test
    fun `the CPU stays awake from a dial through the session, renewed at each Ping, and may sleep once closed`() {
        rig.connect()
        assertEquals(listOf(VoiceClient.DIAL_AWAKE_MS), rig.awakes, "for the dial")
        rig.event(Event.Secured)
        val handshake = MumbleSession.READ_TIMEOUT_MS + VoiceClient.AWAKE_SLACK_MS
        assertEquals(handshake, rig.awakes.last(), "for the handshake's bound on the wait for ServerSync")
        rig.scheduler.advance(MumbleSession.PING_MS)
        val held = MumbleSession.PING_MS + VoiceClient.AWAKE_SLACK_MS
        assertEquals(held, rig.awakes.last(), "a Ping renews, before the sync too")
        rig.sync()
        rig.scheduler.advance(MumbleSession.PING_MS)
        assertEquals(listOf(VoiceClient.DIAL_AWAKE_MS, handshake, held, held, held), rig.awakes, "at the sync and each Ping")
        rig.disconnect()
        assertEquals(0L, rig.awakes.last(), "asleep once closed")
    }

    @Test
    fun `backoffs that retry soon keep the CPU awake with a network, for AWAKE_ATTEMPTS tries`() {
        rig.connect()
        val delays = listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 60_000L)
        for ((i, ms) in delays.withIndex()) {
            rig.event(Event.Ended(Refusal.LINK_LOST, null))
            val expected = if (i < VoiceClient.AWAKE_ATTEMPTS) ms + VoiceClient.DIAL_AWAKE_MS else 0L
            assertEquals(expected, rig.awakes.last(), "backoff ${i + 1}")
            rig.scheduler.advance(ms)
            assertEquals(VoiceClient.DIAL_AWAKE_MS, rig.awakes.last(), "its redial holds before the dial")
        }
    }

    @Test
    fun `no network, a LONG backoff and a refusal let the CPU sleep`() {
        rig.connect()
        rig.online = false
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        assertEquals(0L, rig.awakes.last(), "no network to redial over")
        rig.online = true
        rig.scheduler.advance(1_000)
        rig.event(Event.Ended(Refusal.WRONG_USER_PW, null))
        assertEquals(0L, rig.awakes.last(), "a LONG backoff sleeps")
        rig.scheduler.advance(30_000)
        rig.event(Event.Ended(Refusal.TLS, null))
        assertEquals(0L, rig.awakes.last(), "refused: nothing to wake for")
    }

    @Test
    fun `power saving pings every PING_SAVING_MS with the read timeout to match, both read at each dial`() {
        rig.powerSaving = true
        rig.connect()
        assertEquals(MumbleSession.readTimeoutMs(MumbleSession.PING_SAVING_MS), rig.client.sessionReadTimeoutMs)
        rig.event(Event.Secured)
        rig.sync()
        val saving = MumbleSession.PING_SAVING_MS + VoiceClient.AWAKE_SLACK_MS
        assertEquals(saving, rig.awakes.last())
        val before = rig.awakes.size
        rig.scheduler.advance(MumbleSession.PING_SAVING_MS - 1)
        assertEquals(before, rig.awakes.size, "no Ping before PING_SAVING_MS")
        rig.scheduler.advance(1)
        assertEquals(saving, rig.awakes.last())
        assertEquals(before + 1, rig.awakes.size)
        rig.powerSaving = false
        rig.connect()
        assertEquals(MumbleSession.READ_TIMEOUT_MS, rig.client.sessionReadTimeoutMs, "the redial read it again")
        assertEquals(MumbleSession.READ_TIMEOUT_MS, MumbleSession.readTimeoutMs(MumbleSession.PING_MS))
        assertTrue(MumbleSession.readTimeoutMs(MumbleSession.PING_SAVING_MS) > 2 * MumbleSession.PING_SAVING_MS)
        assertTrue(30_000 - MumbleSession.PING_SAVING_MS >= 10_000, "10 s inside Murmur's 30 s timeout")
    }

    @Test
    fun `connect dials, publishes CONNECTING and opens a new generation`() {
        assertEquals(0, rig.client.generation)
        rig.connect()
        assertEquals(1, rig.client.generation)
        assertEquals(1, rig.dials)
        assertEquals(listOf(VoiceState(link = Link.CONNECTING)), rig.states)
    }

    @Test
    fun `sync publishes SYNCED with the nets, clears the refusal and resets the attempts`() {
        rig.connect()
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        assertRedialAfter(1_000)
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        assertRedialAfter(2_000)
        assertEquals(Refusal.LINK_LOST, rig.state.refusal, "kept while connecting")
        rig.sync()
        assertEquals(Link.SYNCED, rig.state.link)
        assertNull(rig.state.refusal)
        assertEquals(listOf("Missions/Guard", "Missions/Red", "Teams/Red"), rig.state.nets.map { it.path })
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        assertRedialAfter(1_000)
    }

    @Test
    fun `every refusal gets its tier's first delay, or no timer for STOP`() {
        for (r in Refusal.entries) {
            ClientRig().use { rig ->
                rig.connect()
                rig.event(Event.Ended(r, "text"))
                assertEquals(r, rig.state.refusal)
                assertEquals("text", rig.state.serverText)
                val first = r.retry.delayMs(0)
                if (first == null) {
                    assertEquals(Link.REFUSED, rig.state.link, "$r")
                    assertEquals(0, rig.scheduler.pending, "$r has a timer")
                } else {
                    assertEquals(Link.BACKOFF, rig.state.link, "$r")
                    val gen = rig.client.generation
                    rig.scheduler.advance(first - 1)
                    assertEquals(gen, rig.client.generation, "$r")
                    rig.scheduler.advance(1)
                    assertEquals(gen + 1, rig.client.generation, "$r")
                }
            }
        }
    }

    @Test
    fun `the attempts walk the schedule and restart when the tier changes`() {
        rig.connect()
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        assertRedialAfter(1_000)
        rig.event(Event.Ended(Refusal.SERVER_FULL, null)) // NORMAL too: the count goes on
        assertRedialAfter(2_000)
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        assertRedialAfter(4_000)
        rig.event(Event.Ended(Refusal.AUTHENTICATOR_FAIL, null)) // SHORT: a new tier starts over
        assertRedialAfter(1_000)
        rig.event(Event.Ended(Refusal.AUTHENTICATOR_FAIL, null))
        assertRedialAfter(2_000)
        rig.event(Event.Ended(Refusal.LINK_LOST, null)) // back to NORMAL: over again
        assertRedialAfter(1_000)
    }

    @Test
    fun `connect in a LONG backoff keeps the timer`() {
        rig.connect()
        rig.event(Event.Ended(Refusal.WRONG_USER_PW, "revoked"))
        val gen = rig.client.generation
        rig.scheduler.advance(10_000)
        rig.connect()
        assertEquals(gen, rig.client.generation, "connect() redialled during a LONG backoff")
        assertEquals(Link.BACKOFF, rig.state.link)
        rig.scheduler.advance(19_999)
        assertEquals(gen, rig.client.generation)
        rig.scheduler.advance(1)
        assertEquals(gen + 1, rig.client.generation)
    }

    @Test
    fun `connect while the LONG timer's redial is connecting redials, though the refusal stays until sync`() {
        for (r in listOf(Refusal.WRONG_USER_PW, Refusal.KICKED)) {
            ClientRig().use { rig ->
                rig.connect()
                rig.event(Event.Ended(r, null))
                rig.scheduler.advance(r.retry.delayMs(0)!!)
                assertEquals(Link.CONNECTING, rig.state.link, "$r")
                assertEquals(r, rig.state.refusal, "$r")
                val gen = rig.client.generation
                rig.connect() // the network changed
                assertEquals(gen + 1, rig.client.generation, "$r: connect() ignored during the redial")
                assertEquals(Link.CONNECTING, rig.state.link, "$r")
            }
        }
    }

    @Test
    fun `connect in another backoff redials at once and drops the old timer`() {
        rig.connect()
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        rig.connect()
        assertEquals(2, rig.client.generation)
        assertEquals(Link.CONNECTING, rig.state.link)
        rig.scheduler.advance(60_000)
        assertEquals(2, rig.client.generation, "the old timer fired")
    }

    @Test
    fun `connect while refused, connecting or synced redials`() {
        rig.connect()
        rig.event(Event.Ended(Refusal.TLS, null))
        assertEquals(Link.REFUSED, rig.state.link)
        rig.connect()
        assertEquals(2, rig.client.generation)
        rig.connect()
        assertEquals(3, rig.client.generation, "connecting")
        rig.sync()
        rig.connect()
        assertEquals(4, rig.client.generation, "synced")
        assertEquals(Link.CONNECTING, rig.state.link)
    }

    @Test
    fun `a throwing dial is NO_IDENTITY with no timer, and the next connect dials again`() {
        rig.dial = { throw GeneralSecurityException("no client key valid now") }
        val records = logged { rig.connect() }
        assertEquals(VoiceState(link = Link.REFUSED, refusal = Refusal.NO_IDENTITY), rig.state)
        assertEquals(0, rig.scheduler.pending)
        assertEquals(emptyList(), audits(records))
        rig.connect()
        assertEquals(2, rig.dials)
    }

    @Test
    fun `a throwing socket factory (empty anchors) is NO_IDENTITY with no timer`() {
        rig.dial = { Dial(rig.ca.client("Alpha"), emptySet(), USERNAME) }
        val records = logged { rig.connect() }
        assertEquals(Link.REFUSED, rig.state.link)
        assertEquals(Refusal.NO_IDENTITY, rig.state.refusal)
        assertEquals(0, rig.scheduler.pending)
        assertEquals(listOf("tls_rejected reason=no_anchor"), audits(records))
    }

    @Test
    fun `events from an older generation are dropped`() {
        rig.connect()
        val old = rig.client.generation
        rig.connect()
        rig.client.onEvent(old, Event.Synced(SELF))
        rig.client.onEvent(old, Event.Ended(Refusal.KICKED, "late"))
        rig.pump()
        assertEquals(Link.CONNECTING, rig.state.link)
        assertNull(rig.state.refusal)
        rig.event(Event.Synced(SELF))
        assertEquals(Link.SYNCED, rig.state.link)
    }

    @Test
    fun `canSpeak goes false first on every drop`() {
        val drops: List<Pair<String, (ClientRig) -> Unit>> =
            listOf(
                "lost" to { it.event(Event.Ended(Refusal.LINK_LOST, null)) },
                "kicked" to { it.event(Event.Ended(Refusal.KICKED, "bye")) },
                "refused" to { it.event(Event.Ended(Refusal.TLS, null)) },
                "connect" to { it.connect() },
                "disconnect" to { it.disconnect() },
            )
        for ((name, drop) in drops) {
            ClientRig().use { rig ->
                rig.connect()
                rig.speaking()
                val before = rig.states.size
                drop(rig)
                val after = rig.states.drop(before)
                assertTrue(after.size >= 2, "$name: $after")
                assertEquals(rig.states[before - 1].copy(canSpeak = false), after.first(), name)
                assertTrue(after.none { it.canSpeak }, name)
                assertTrue(after.last().link != Link.SYNCED, name)
            }
        }
    }

    @Test
    fun `a redial starts from an empty tree, so removed channels and old users are gone`() {
        rig.connect()
        rig.sync()
        rig.message(user(8, "Bravo---b1VS1", channel = 12))
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        rig.connect()
        rig.sync(without = 14) // Missions/Guard was deleted while we were away
        assertEquals(listOf("Missions/Red", "Teams/Red"), rig.state.nets.map { it.path })
        rig.event(Event.Voice(parsed(8, byteArrayOf(1)))) // Murmur reuses session ids
        assertEquals(emptyList(), rig.state.talkers, "a name from the old session")
    }

    @Test
    fun `a move out of the net drops canSpeak while the link stays up`() {
        rig.connect()
        rig.speaking()
        rig.message(user(SELF, channel = 0))
        assertFalse(rig.state.canSpeak)
        assertNull(rig.state.currentPath)
        assertEquals(Link.SYNCED, rig.state.link)
    }

    @Test
    fun `disconnect publishes CLOSED, and then nothing runs`() {
        rig.connect()
        rig.sync()
        rig.disconnect()
        assertEquals(VoiceState(), rig.state)
        val count = rig.states.size
        val gen = rig.client.generation
        rig.client.onEvent(gen, Event.Synced(SELF))
        rig.client.onEvent(gen, Event.Voice(parsed(9, byteArrayOf(1))))
        rig.client.connect()
        rig.client.join("Teams/Red")
        rig.client.sendVoice(byteArrayOf(1), false)
        rig.scheduler.advance(600_000)
        rig.disconnect()
        assertEquals(count, rig.states.size)
        assertEquals(emptyList(), rig.voices)
        assertEquals(1, rig.dials)
    }

    @Test
    fun `disconnect during the handshake closes the session, and no end arrives`() {
        rig.connect() // the silent server never finishes the handshake
        rig.disconnect()
        assertEquals(listOf(Link.CONNECTING, Link.CLOSED), rig.states.map { it.link })
        Thread.sleep(100)
        rig.pump()
        assertEquals(0, rig.scheduler.pending)
        assertEquals(2, rig.states.size)
    }

    @Test
    fun `disconnect from a state callback runs inline, and the rest of the handler is dropped`() {
        rig.connect()
        rig.client.onState = { s ->
            rig.states += s
            if (s.link == Link.SYNCED) rig.client.disconnect()
        }
        rig.sync()
        assertEquals(listOf(Link.CONNECTING, Link.SYNCED, Link.CLOSED), rig.states.map { it.link })
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        rig.scheduler.advance(600_000)
        assertEquals(3, rig.states.size)
        assertEquals(1, rig.dials)
    }

    @Test
    fun `disconnect from the canSpeak drop schedules no retry`() {
        rig.connect()
        rig.speaking()
        rig.client.onState = { s ->
            rig.states += s
            if (!s.canSpeak) rig.client.disconnect()
        }
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        assertEquals(Link.CLOSED, rig.state.link)
        assertTrue(rig.states.none { it.link == Link.BACKOFF })
        assertEquals(0, rig.scheduler.pending)
    }

    @Test
    fun `a disconnect that cannot drain returns after DRAIN_MS, and the late CLOSED is never published`() {
        rig.connect()
        val started = System.nanoTime()
        rig.client.disconnect() // nothing pumps the scheduler meanwhile
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(ms >= VoiceClient.DRAIN_MS - 50, "returned after $ms ms")
        rig.pump()
        assertEquals(listOf(Link.CONNECTING), rig.states.map { it.link })
    }

    @Test
    fun `a disconnect after the scheduler shut down returns at once`() {
        rig.connect()
        rig.scheduler.shutdownNow()
        val started = System.nanoTime()
        rig.client.disconnect()
        assertTrue((System.nanoTime() - started) / 1_000_000 < VoiceClient.DRAIN_MS / 2)
        assertFalse(rig.client.onEvent(1, Event.Synced(SELF)), "a session posting after shutdown is refused")
    }

    @Test
    fun `an empty packet that is no terminator is a key-up from our net or a listener, never a frame`() {
        val keyUp = byteArrayOf()
        rig.connect()
        rig.sync()
        rig.message(user(8, "Bravo---b1VS1", channel = 12))
        rig.event(Event.Voice(parsed(8, keyUp)))
        rig.event(Event.Voice(parsed(8, keyUp, context = MumbleVoicePacket.CONTEXT_LISTEN)))
        rig.event(Event.Voice(parsed(8, keyUp, context = 1))) // a shout
        rig.event(Event.Voice(parsed(8, keyUp, context = 2))) // a whisper
        assertEquals(listOf(8, 8), rig.keyUps)
        assertEquals(emptyList(), rig.voices)
        assertEquals(emptyList(), rig.state.talkers)
        rig.event(Event.Voice(parsed(8, byteArrayOf(0x4B)))) // a one-byte Opus packet (DTX) is a frame
        assertEquals(listOf(listOf<Byte>(0x4B)), rig.voices.map { it.second })
        assertEquals(2, rig.keyUps.size)
    }

    @Test
    fun `incoming voice reaches onVoice and the talker list until the TTL or the terminator`() {
        rig.connect()
        rig.sync()
        rig.message(user(8, "Bravo---b1VS1", channel = 12))
        rig.message(user(9, "Charlie---c1VS1", channel = 12))
        rig.event(Event.Voice(parsed(8, byteArrayOf(1, 2))))
        assertEquals(listOf(Triple(8, listOf<Byte>(1, 2), false)), rig.voices)
        assertEquals(listOf("Bravo---b1VS1"), rig.state.talkers)
        rig.scheduler.advance(VoiceClient.TALKER_TTL_MS - 100)
        rig.event(Event.Voice(parsed(8, byteArrayOf(3, 0))))
        rig.event(Event.Voice(parsed(9, byteArrayOf(4, 0))))
        assertEquals(listOf("Bravo---b1VS1", "Charlie---c1VS1"), rig.state.talkers)
        rig.scheduler.advance(VoiceClient.TALKER_TTL_MS - 1)
        assertEquals(2, rig.state.talkers.size, "the TTL restarts with each frame")
        rig.scheduler.advance(1)
        assertEquals(emptyList(), rig.state.talkers)
        rig.event(Event.Voice(parsed(8, byteArrayOf(5, 0))))
        rig.event(Event.Voice(parsed(8, byteArrayOf(), last = true)))
        assertEquals(emptyList(), rig.state.talkers)
        assertEquals(Triple(8, emptyList<Byte>(), true), rig.voices.last())
    }

    @Test
    fun `a talker's TTL ends with its session, so a reused session id keeps its own`() {
        val half = VoiceClient.TALKER_TTL_MS / 2
        rig.connect()
        rig.sync()
        rig.message(user(8, "Bravo---b1VS1", channel = 12))
        rig.event(Event.Voice(parsed(8, byteArrayOf(1, 0)))) // its TTL ends at TALKER_TTL_MS
        rig.scheduler.advance(half)
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        rig.connect()
        rig.sync()
        rig.message(user(8, "Charlie---c1VS1", channel = 12)) // Murmur reuses session ids
        rig.event(Event.Voice(parsed(8, byteArrayOf(2, 0))))
        rig.scheduler.advance(half)
        assertEquals(listOf("Charlie---c1VS1"), rig.state.talkers, "the old session's TTL cut the new talker short")
        rig.scheduler.advance(VoiceClient.TALKER_TTL_MS - half - 1)
        assertEquals(listOf("Charlie---c1VS1"), rig.state.talkers)
        rig.scheduler.advance(1)
        assertEquals(emptyList(), rig.state.talkers)
    }

    @Test
    fun `voice before sync is dropped`() {
        rig.connect()
        rig.event(Event.Voice(parsed(8, byteArrayOf(1))))
        assertEquals(emptyList(), rig.voices)
    }

    @Test
    fun `a throwing callback is logged and the client goes on`() {
        rig.client.onState = { throw IllegalStateException("UI bug") }
        val records = logged { rig.connect() }
        assertTrue(warnings(records).any { "IllegalStateException" in it })
        rig.client.onState = { rig.states += it }
        rig.sync()
        assertEquals(Link.SYNCED, rig.state.link)
    }

    @Test
    fun `a callback throwing a checked exception on the canSpeak drop still ends the session and retries`() {
        rig.connect()
        rig.event(Event.Secured) // starts the ping; the silent server never sees it
        rig.speaking()
        rig.client.onState = { s ->
            rig.states += s
            if (!s.canSpeak) throw IOException("binder died")
        }
        val records = logged { rig.event(Event.Ended(Refusal.LINK_LOST, null)) }
        assertTrue(warnings(records).any { "IOException" in it }, "${warnings(records)}")
        assertEquals(Link.BACKOFF, rig.state.link)
        assertEquals(1, rig.scheduler.pending, "only the redial timer: the ping ended with the session")
        assertRedialAfter(1_000)
    }

    @Test
    fun `channel and permission messages before sync are published with it`() {
        rig.connect()
        rig.message(channel(3, 0, "Teams"))
        rig.message(channel(12, 3, "Red"))
        assertEquals(1, rig.states.size)
        rig.event(Event.Synced(SELF))
        assertEquals(listOf("Teams/Red"), rig.state.nets.map { it.path })
        rig.message(denied(Mumble.PermissionDenied.DenyType.Text))
        assertEquals(Link.SYNCED, rig.state.link)
    }
}
