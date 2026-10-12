// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.route

import android.media.AudioDeviceInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** When AudioRouter tells its listeners: at once, after transmit, or on BECOMING_NOISY. */
class AudioRouterTest {
    private var outputs = listOf(Device(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
    private var watching = 0
    private var tx = false
    private val changes = mutableListOf<Unit>()

    private val router =
        AudioRouter(
            outputs = { outputs },
            watch = {
                watching++
                val stop: () -> Unit = { watching-- }
                stop
            },
        ).also { it.txActive = { tx } }

    private val listener = AudioRouter.RouteListener { changes += Unit }

    @Test
    fun `nothing fans out before start or after stop`() {
        router.onDevicesChanged()
        router.onBecomingNoisy()
        assertTrue(changes.isEmpty())
        router.start(listener)
        router.start(listener)
        assertEquals(1, watching, "one set of platform callbacks")
        router.stop()
        assertEquals(0, watching)
        router.onDevicesChanged()
        assertTrue(changes.isEmpty())
    }

    @Test
    fun `a device change while idle fans out at once`() {
        router.start(listener)
        router.onDevicesChanged()
        assertEquals(1, changes.size)
        router.flushPendingRouteChange()
        assertEquals(1, changes.size, "nothing was waiting")
    }

    @Test
    fun `a hot-attach during transmit waits until transmit ends`() {
        router.start(listener)
        tx = true
        router.onDevicesChanged()
        router.onDevicesChanged()
        assertTrue(changes.isEmpty())
        tx = false
        router.flushPendingRouteChange()
        assertEquals(1, changes.size)
        router.flushPendingRouteChange()
        assertEquals(1, changes.size)
    }

    @Test
    fun `a route going quiet re-routes at once, even during transmit, and clears the wait`() {
        router.start(listener)
        tx = true
        router.onDevicesChanged()
        router.onBecomingNoisy()
        assertEquals(1, changes.size)
        tx = false
        router.flushPendingRouteChange()
        assertEquals(1, changes.size)
    }

    @Test
    fun `the preferred device follows the outputs`() {
        // Production wraps AudioDeviceInfo, which the JVM cannot build; a missing device reads as null.
        outputs = emptyList()
        assertEquals(null, router.preferredDevice())
    }
}
