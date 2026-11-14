package fi.opendefence.atak.voice.audio.headset

import android.util.Log
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A headset's talk button as a PTT input, on a fake receiver. */
class HeadsetTalkTest {
    private var inCall = false
    private var armed = true
    private val receivers = mutableListOf<Int>() // the ids of the receivers open now
    private val log = mutableListOf<String>()

    private val talk =
        HeadsetTalk(
            inCall = { inCall },
            armed = { armed },
            open = { _, id ->
                receivers += id
                val close: () -> Unit = { receivers -= id }
                close
            },
            key = { log += if (it) "press" else "release" },
        )

    /** The open receiver's id, or null for none. */
    private fun receiver(): Int? {
        assertTrue(receivers.size <= 1, "one receiver at most")
        return receivers.singleOrNull()
    }

    private fun edge(down: Boolean) = talk.edge(checkNotNull(receiver()), down)

    /** The setting on and the button held. */
    private fun hold() {
        talk.setting(true)
        edge(down = true)
        assertEquals(listOf("press"), log)
    }

    @Test
    fun `only the talk event's two edges are edges`() {
        assertEquals(true, talkEdge(XEVENT, arrayOf<Any?>("TALK", 1)))
        assertEquals(false, talkEdge(XEVENT, arrayOf<Any?>("TALK", 0)))
        assertEquals(true, talkEdge(XEVENT, arrayOf<Any?>("TALK", "1")), "a number the platform left as text")
        assertNull(talkEdge(XEVENT, arrayOf<Any?>("TALK", 2)))
        assertNull(talkEdge(XEVENT, arrayOf<Any?>("TALK")))
        assertNull(talkEdge(XEVENT, arrayOf<Any?>("BATTERY", 1)))
        assertNull(talkEdge(XEVENT, arrayOf<Any?>(null, 1)))
        assertNull(talkEdge(XEVENT, null))
        assertNull(talkEdge("+ANDROID", arrayOf<Any?>("TALK", 1)))
        assertNull(talkEdge(null, arrayOf<Any?>("TALK", 1)))
    }

    @Test
    fun `a press, a repeated press and the release give exactly one press and one release`() {
        talk.setting(true)
        edge(down = true)
        edge(down = true)
        edge(down = false)
        edge(down = false)
        assertEquals(listOf("press", "release"), log)
    }

    @Test
    fun `the setting going off releases the press and removes the receiver`() {
        hold()
        talk.setting(false)
        assertEquals(listOf("press", "release"), log)
        assertNull(receiver())
    }

    @Test
    fun `a disarm releases the press and removes the receiver`() {
        hold()
        armed = false
        talk.evaluate()
        assertEquals(listOf("press", "release"), log)
        assertNull(receiver())
    }

    @Test
    fun `nothing exists before the arm or with the setting off`() {
        armed = false
        talk.setting(true)
        assertNull(receiver())
        armed = true
        talk.setting(false)
        assertNull(receiver())
        talk.evaluate()
        assertNull(receiver())
    }

    @Test
    fun `the arm adds the receiver once`() {
        armed = false
        talk.setting(true)
        armed = true
        talk.evaluate()
        talk.evaluate()
        assertEquals(1, receivers.size)
    }

    @Test
    fun `a closed receiver's late edges do nothing, and a new one starts unpressed`() {
        hold()
        val old = checkNotNull(receiver())
        talk.setting(false)
        talk.edge(old, down = true)
        talk.setting(true)
        talk.edge(old, down = true)
        talk.edge(old, down = false)
        assertEquals(listOf("press", "release"), log)
        edge(down = true)
        assertEquals(listOf("press", "release", "press"), log)
    }

    @Test
    fun `a press during a call is ignored, and a release still ends a held press`() {
        talk.setting(true)
        inCall = true
        edge(down = true)
        assertEquals(emptyList(), log)
        inCall = false
        edge(down = true)
        inCall = true
        edge(down = false)
        assertEquals(listOf("press", "release"), log)
    }

    @Test
    fun `a lost link releases a held press, and only the open receiver's counts`() {
        hold()
        Log.lines.clear()
        talk.linkLost(checkNotNull(receiver()) + 1)
        assertEquals(listOf("press"), log)
        talk.linkLost(checkNotNull(receiver()))
        assertEquals(listOf("press", "release"), log)
        talk.linkLost(checkNotNull(receiver()))
        assertEquals(listOf("press", "release"), log, "nothing held")
        val lines = listOf("headset talk link lost held=1", "headset talk link lost held=0")
        assertEquals(lines.map { "I/ODVoice: $it" }, Log.lines, "traced, the other receiver's not")
    }

    @Test
    fun `a release without a press does nothing`() {
        talk.setting(true)
        edge(down = false)
        assertEquals(emptyList(), log)
    }

    @Test
    fun `the receiver's adds, removes and edges are traced at INFO with numbers only`() {
        Log.lines.clear()
        talk.setting(true)
        edge(down = true)
        inCall = true
        edge(down = true)
        talk.setting(false)
        val lines =
            listOf(
                "headset talk add id=1",
                "headset talk down=1 taken=1",
                "headset talk down=1 taken=0",
                "headset talk remove id=1",
            )
        assertEquals(lines.map { "I/ODVoice: $it" }, Log.lines)
    }
}
