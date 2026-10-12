// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.service

import fi.opendefence.atak.voice.audio.route.ScoLink

/**
 * Playback's hold on the shared SCO link (TrackSink's sco requests), on the audio thread. Every request to hold
 * is answered through [answer]: up at once when the link is CONNECTED already (another holder, transmit, brought
 * it up and publishes no change), otherwise the next CONNECTED (up), DISCONNECTED or SUSPENDED (down). CONNECTING
 * means not routed yet. While it holds, later changes keep coming, so a link lost under playback reaches the sink.
 */
internal class PlaybackSco(
    private val link: ScoLink,
    private val answer: (up: Boolean) -> Unit,
) {
    private var holding = false

    init {
        link.addStateListener { onState(it) }
    }

    fun request(on: Boolean) {
        if (holding) {
            holding = false // first: the release's own change is no answer
            link.release(this) // to hold again, ask afresh: a hold left from a link that went down never comes up
        }
        if (!on) return
        // Set before the acquire: a selection that fails inside it reports DISCONNECTED through onState.
        holding = true
        link.acquire(this)
        if (holding && link.state == ScoLink.State.CONNECTED) answer(true)
    }

    private fun onState(s: ScoLink.State) {
        if (!holding) return
        when (s) {
            ScoLink.State.CONNECTED -> answer(true)
            ScoLink.State.DISCONNECTED, ScoLink.State.SUSPENDED -> answer(false)
            ScoLink.State.CONNECTING -> Unit
        }
    }
}
