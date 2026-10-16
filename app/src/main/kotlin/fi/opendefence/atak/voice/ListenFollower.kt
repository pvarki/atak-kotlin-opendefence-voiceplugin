// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.Net
import fi.opendefence.atak.voice.core.VoiceState
import fi.opendefence.atak.voice.core.nets.desiredListens

/**
 * Root A's auto-follow (plan §5.4, §11.2): recomputes `desiredListens` from the newest synced tree and the user's
 * team and role, and asks the client to listen, or stop, for each net that entered or left the result. Guard needs
 * no case of its own: `desiredListens` returns it. A user's listen toggle overrides that for its net until the
 * plugin starts again: the overrides live in memory only, so ATAK's clear content still has only the stored net and
 * PTT device to remove (plan §11.7). Nothing is sent when nothing changed.
 *
 * [C] is the client: a new one starts with no listens asked, so the follower starts over for it. Only a SYNCED
 * state carries the tree, so a drop keeps the last one and asks for nothing. The client keeps its wanted listens
 * across drops itself, so a team or role change meanwhile goes to it at once. Every session starts with no
 * permission answers, so a net asked for stays asked while its answer is unknown: a reconnect sends nothing until
 * the answers say otherwise. Owned by `odvoice-core`; not thread-safe.
 */
internal class ListenFollower<C : Any>(
    private val listen: (client: C, path: String, on: Boolean) -> Unit,
) {
    private var client: C? = null
    private var nets: List<Net>? = null // the client's last synced tree; null before it synced
    private var profile = AtakProfile(null, null)
    private val overrides = HashMap<String, Boolean>() // the user's toggles, by path

    /** The nets asked of the current client. */
    var wanted: Set<String> = emptySet()
        private set

    /** A new state of [from]. */
    fun state(
        from: C,
        state: VoiceState,
    ) {
        if (from !== client) {
            client = from
            nets = null
            wanted = emptySet()
        }
        if (state.link == Link.SYNCED) nets = state.nets
        follow()
    }

    /** The user's team and role changed in ATAK, or were read on start. */
    fun profile(next: AtakProfile) {
        profile = next
        follow()
    }

    /** The user turned listening to [path] on or off: that wins over auto-follow there until the next start. */
    fun toggle(
        path: String,
        on: Boolean,
    ) {
        overrides[path] = on
        follow()
    }

    private fun follow() {
        val to = client ?: return
        val tree = nets ?: return
        val paths = tree.mapTo(HashSet()) { it.path }
        val unknown = tree.filter { !it.answered && it.path in wanted }.map { it.path }
        val next = (desiredListens(tree, profile.team, profile.role) + unknown).filterTo(HashSet()) { overrides[it] != false }
        // The core adds it once Listen allows; once asked, it stays asked while a new session's tree still lacks it.
        overrides.forEach { (path, on) -> if (on && (path in paths || path in wanted)) next += path }
        if (next == wanted) return
        val was = wanted
        wanted = next
        (was - next).sorted().forEach { listen(to, it, false) }
        (next - was).sorted().forEach { listen(to, it, true) }
    }
}
