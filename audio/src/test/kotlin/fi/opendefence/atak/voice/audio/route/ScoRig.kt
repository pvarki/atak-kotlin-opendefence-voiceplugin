// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.route

import fi.opendefence.atak.voice.audio.ManualScheduler

/**
 * A real ScoLink on [clock] over a recording platform: [pinWorks] says whether the SCO device can be selected,
 * [routed] whether the platform routes to it now, [calls] holds each pin and unpin in order, and [watching] says
 * whether the link watches devices. An unpin clears the route, as clearCommunicationDevice does.
 */
internal class ScoRig(
    private val clock: ManualScheduler,
) {
    var pinWorks = true
    var routed = false
    val calls = mutableListOf<String>()

    // Before link: ScoLink calls watch() in its constructor.
    var watching = false
        private set

    val link =
        ScoLink(
            scheduler = clock,
            pin = {
                calls += "pin"
                pinWorks
            },
            pinned = { routed },
            unpin = {
                calls += "unpin"
                routed = false
            },
            watch = {
                watching = true
                val stop: () -> Unit = { watching = false }
                stop
            },
        )

    val pins: Int
        get() = calls.count { it == "pin" }

    /** SCO comes up: the platform routes to the selected device and the link's readiness poll sees it. */
    fun comeUp() {
        routed = true
        clock.advance(READINESS_MS)
    }

    companion object {
        /** ScoLink's readiness poll: one advance reaches the link's next check, and lands on it after an acquire. */
        const val READINESS_MS = 25L
    }
}
