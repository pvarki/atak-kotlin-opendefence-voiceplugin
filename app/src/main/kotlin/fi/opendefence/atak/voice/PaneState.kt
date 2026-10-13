// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.VoiceState

// What the pane shows for a state, kept pure for the JVM tests: the status dot, the PTT's face, the members and the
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
internal enum class Ready { VOICE_OFF, OFF, NOT_CONNECTED, NO_NET, LISTEN_ONLY, READY }

/** [voiceOn] false: the user turned voice off, which unbinds the service too, so it explains everything else. */
internal fun readyOf(
    plant: PlantLink,
    voice: VoiceState?,
    voiceOn: Boolean = true,
): Ready =
    when {
        !voiceOn -> Ready.VOICE_OFF
        plant != PlantLink.ATTACHED -> Ready.OFF
        voice?.link != Link.SYNCED -> Ready.NOT_CONNECTED
        voice.currentPath == null -> Ready.NO_NET
        !voice.canSpeak -> Ready.LISTEN_ONLY
        else -> Ready.READY
    }

/**
 * What the PTT shows: its label and background, and dark text on the light fill. Each state an operator acts on
 * looks different around a thumb, so no tone is needed to tell them apart: held but not yet on the air, on the air,
 * the last seconds before the cap, and denied.
 */
internal enum class PttFace(
    val label: Int,
    val background: Int,
    val darkText: Boolean = false,
) {
    VOICE_OFF(R.string.ptt_voice_off, R.drawable.od_ptt_bg),
    NO_AUDIO(R.string.ptt_no_audio, R.drawable.od_ptt_bg),
    NO_MIC(R.string.ptt_no_mic, R.drawable.od_ptt_bg),
    NOT_CONNECTED(R.string.ptt_not_connected, R.drawable.od_ptt_bg),
    JOIN_NET(R.string.ptt_join_net, R.drawable.od_ptt_bg),
    LISTEN_ONLY(R.string.ptt_listen_only, R.drawable.od_ptt_bg),
    READY(R.string.ptt_hold, R.drawable.od_ptt_bg),

    /** Held, and the microphone not live yet: speech before TRANSMITTING is not sent. */
    WAIT(R.string.ptt_wait, R.drawable.od_ptt_bg),
    TRANSMITTING(R.string.ptt_transmitting, R.drawable.od_button_tx_bg),
    TIME_LIMIT(R.string.ptt_time_limit, R.drawable.od_ptt_warn_bg, darkText = true),
    DENIED(R.string.ptt_denied, R.drawable.od_ptt_denied_bg),

    /** Still held after a denial or the cap: the input starts nothing until it is released. */
    RELEASE(R.string.ptt_release, R.drawable.od_ptt_denied_bg),
}

/**
 * The PTT's face for the service's PTT state [code], [ready], the service's last [fault], whether the on-screen PTT
 * is [held], and whether a denial came while it was ([deniedWhileHeld]). A live burst shows first; then why no press
 * can go out, which also names the cause of a denial; then the hold and the denial.
 */
internal fun pttFaceOf(
    code: Int,
    ready: Ready,
    fault: Int,
    held: Boolean,
    deniedWhileHeld: Boolean,
): PttFace =
    when {
        code == IVoiceListener.PTT_PERMIT || code == IVoiceListener.PTT_TALKING -> PttFace.TRANSMITTING
        code == IVoiceListener.PTT_TIMEOUT_WARNING -> PttFace.TIME_LIMIT
        ready == Ready.VOICE_OFF -> PttFace.VOICE_OFF
        ready == Ready.OFF -> PttFace.NO_AUDIO
        fault == IVoiceListener.FAULT_MIC_PERMISSION -> PttFace.NO_MIC
        ready == Ready.NOT_CONNECTED -> PttFace.NOT_CONNECTED
        ready == Ready.NO_NET -> PttFace.JOIN_NET
        ready == Ready.LISTEN_ONLY -> PttFace.LISTEN_ONLY
        held && deniedWhileHeld -> PttFace.RELEASE
        code == IVoiceListener.PTT_DENIED -> PttFace.DENIED
        held -> PttFace.WAIT
        else -> PttFace.READY
    }

/** Who is in the joined net, by Murmur name; nobody without a net. */
internal fun membersOf(voice: VoiceState?): List<String> = voice?.currentPath?.let { voice.members[it] }.orEmpty()

/** The nets the server reports us listening to, but the joined one, sorted. */
internal fun listenedOf(voice: VoiceState?): List<String> {
    val listening = voice?.listening.orEmpty()
    return listening.filter { it != voice?.currentPath }.sorted()
}

/** The scan's line in Settings: why nothing is found, or that the scan is still on. */
internal enum class ScanStatus { VOICE_OFF, BLUETOOTH_OFF, SCANNING, NONE_FOUND }

/**
 * The scan's line for [voiceOn], the service's last [fault], whether a scan is [scanning], whether one has
 * [scanned] since the pane was built, and how many devices it [found] besides the selected one. With voice off no
 * scan can run.
 */
internal fun scanStatusOf(
    fault: Int,
    scanning: Boolean,
    scanned: Boolean,
    found: Int,
    voiceOn: Boolean = true,
): ScanStatus? =
    when {
        !voiceOn -> ScanStatus.VOICE_OFF
        fault == IVoiceListener.FAULT_BLUETOOTH_OFF -> ScanStatus.BLUETOOTH_OFF
        scanning -> ScanStatus.SCANNING
        scanned && found == 0 -> ScanStatus.NONE_FOUND
        else -> null
    }

/** A join the user asked for and is not in yet (plan §11.6). */
internal enum class Join { JOINING, NO_ACCESS }

/**
 * The join to [wanted], the net the user last joined: none without a request or a link, or once in that net.
 * JOINING while the net's permission answer is not in yet, as after every (re)connect, or while Enter allows it and
 * the move is on its way; NO_ACCESS when the net is not listed (gone, or a Units net closed to the user) or its
 * answer refuses Enter, which also covers a join the core blocks after a refusal.
 */
internal fun joinOf(
    voice: VoiceState?,
    wanted: String?,
): Join? {
    if (wanted == null || voice?.link != Link.SYNCED || wanted == voice.currentPath) return null
    val net = voice.nets.firstOrNull { it.path == wanted } ?: return Join.NO_ACCESS
    return if (net.enter || !net.answered) Join.JOINING else Join.NO_ACCESS
}

/** Who is talking, by Murmur name: in the joined net, and in each listened net by its path. */
internal data class Talkers(
    val here: List<String>,
    val listened: Map<String, List<String>>,
)

/**
 * [VoiceState.talkers] split by where each talker is: a talker in a listened net shows with that net, never as if in
 * the joined one. One the member lists do not place yet shows with the joined net: speech is never hidden.
 */
internal fun talkersOf(voice: VoiceState?): Talkers {
    val talkers = voice?.talkers.orEmpty()
    if (talkers.isEmpty()) return Talkers(emptyList(), emptyMap())
    val here = membersOf(voice).toSet()
    val listened = listenedOf(voice)
    val inNet = ArrayList<String>()
    val elsewhere = LinkedHashMap<String, MutableList<String>>()
    for (name in talkers) {
        val net = if (name in here) null else listened.firstOrNull { name in voice?.members?.get(it).orEmpty() }
        if (net == null) inNet += name else elsewhere.getOrPut(net) { ArrayList() } += name
    }
    return Talkers(inNet, elsewhere)
}
