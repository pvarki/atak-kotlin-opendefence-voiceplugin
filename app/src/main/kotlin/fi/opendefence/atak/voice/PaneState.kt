// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.VoiceState

// What the pane shows for a state, kept pure for the JVM tests: the status dot, the PTT's label, the members and the
// listened nets.

/** The status dot: green once synced with the audio service attached, amber on the way, red when refused, grey off. */
internal enum class Dot { OK, BUSY, BAD, OFF }

/** The colour of [dot]. */
internal fun colorOf(dot: Dot): Int =
    when (dot) {
        Dot.OK -> R.color.od_ok
        Dot.BUSY -> R.color.od_warn
        Dot.BAD -> R.color.od_err
        Dot.OFF -> R.color.od_text_dim
    }

internal fun dotOf(
    voice: VoiceState?,
    plant: PlantLink,
): Dot =
    when {
        plant == PlantLink.UNTRUSTED || plant == PlantLink.REFUSED || voice?.link == Link.REFUSED -> Dot.BAD
        voice == null || voice.link == Link.CLOSED -> Dot.OFF
        voice.link == Link.SYNCED && plant == PlantLink.ATTACHED -> Dot.OK
        else -> Dot.BUSY
    }

/** Whether a press can go out, and if not why (plan §11.6): the PTT's resting label. */
internal enum class Ready { OFF, NOT_CONNECTED, NO_NET, LISTEN_ONLY, READY }

internal fun readyOf(
    plant: PlantLink,
    voice: VoiceState?,
): Ready =
    when {
        plant != PlantLink.ATTACHED -> Ready.OFF
        voice?.link != Link.SYNCED -> Ready.NOT_CONNECTED
        voice.currentPath == null -> Ready.NO_NET
        !voice.canSpeak -> Ready.LISTEN_ONLY
        else -> Ready.READY
    }

/**
 * The PTT's label: the service's PTT state while one is live, otherwise what [ready] says. A denial shows as such
 * only when nothing in [ready] explains it; otherwise the resting label names the cause (plan §11.6).
 */
internal fun pttLabel(
    code: Int,
    ready: Ready,
): Int =
    when {
        code == IVoiceListener.PTT_PERMIT || code == IVoiceListener.PTT_TALKING -> R.string.ptt_transmitting
        code == IVoiceListener.PTT_TIMEOUT_WARNING -> R.string.ptt_time_limit
        code == IVoiceListener.PTT_DENIED && ready == Ready.READY -> R.string.ptt_denied
        ready == Ready.NOT_CONNECTED -> R.string.ptt_not_connected
        ready == Ready.NO_NET -> R.string.ptt_join_net
        ready == Ready.LISTEN_ONLY -> R.string.ptt_listen_only
        else -> R.string.ptt_hold
    }

/** The PTT shows as transmitting from the permit to the release. */
internal fun transmitting(code: Int): Boolean =
    code == IVoiceListener.PTT_PERMIT || code == IVoiceListener.PTT_TALKING || code == IVoiceListener.PTT_TIMEOUT_WARNING

/** Who is in the joined net, by Murmur name; nobody without a net. */
internal fun membersOf(voice: VoiceState?): List<String> = voice?.currentPath?.let { voice.members[it] }.orEmpty()

/** The nets the server reports us listening to, but the joined one, sorted. */
internal fun listenedOf(voice: VoiceState?): List<String> {
    val listening = voice?.listening.orEmpty()
    return listening.filter { it != voice?.currentPath }.sorted()
}
