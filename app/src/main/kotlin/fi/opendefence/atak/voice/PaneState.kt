package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.Refusal
import fi.opendefence.atak.voice.core.VoiceState

// What the pane shows for a state, kept pure for the JVM tests.

/** The status dot: green once synced with the audio service attached, amber on the way, red when refused, grey off. */
internal enum class Dot { OK, BUSY, BAD, OFF }

/** The colour of [dot]. */
internal fun colorOf(dot: Dot): Int =
    when (dot) {
        Dot.OK -> R.color.ok
        Dot.BUSY -> R.color.warn_button
        Dot.BAD -> R.color.danger
        Dot.OFF -> R.color.muted
    }

// A member's avatar, as OD Matrix draws one: muted fills that keep light initials readable on the dark pane.
private val AVATARS = longArrayOf(0xFF2C4D55, 0xFF3C4130, 0xFF3A2D4A, 0xFF4A3A2A, 0xFF2D3F5C, 0xFF4A2D36)

/** The first two letters or digits of [callsign], upper-cased, as OD Matrix's avatars show them. */
internal fun initials(callsign: String): String = callsign.filter(Char::isLetterOrDigit).take(2).uppercase()

/** The avatar's fill for [key], steady across renders. */
internal fun avatarFill(key: String): Long = AVATARS[Math.floorMod(key.hashCode(), AVATARS.size)]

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

/** What Main's status line says about the voice link ([linkLineOf]). */
internal enum class LinkLine { CLOSED, CONNECTING, RECONNECTING, NO_SERVICE, SYNCED, REFUSED }

/**
 * The status line for the client's [state]. [known]: this device was synced with this voice server before. [online]: a
 * usable network exists. Dialling and a lost link read Reconnecting for a known server and Connecting otherwise; a
 * server that never answered reads No service, unless it is known or the device is offline. Every other refusal shows
 * its own text ([LinkLine.REFUSED]).
 */
internal fun linkLineOf(
    state: VoiceState,
    known: Boolean,
    online: Boolean,
): LinkLine {
    val retrying = state.refusal == null || state.refusal == Refusal.LINK_LOST || state.refusal == Refusal.NO_SERVER
    return when {
        state.link == Link.CLOSED -> LinkLine.CLOSED
        state.link == Link.SYNCED -> LinkLine.SYNCED
        state.link != Link.CONNECTING && !retrying -> LinkLine.REFUSED
        known -> LinkLine.RECONNECTING
        state.refusal == Refusal.NO_SERVER && online -> LinkLine.NO_SERVICE
        else -> LinkLine.CONNECTING
    }
}

/** Whether [now] is the change into SYNCED from [before] (null for no state yet): the one moment a sync is recorded. */
internal fun enteredSync(
    before: VoiceState?,
    now: VoiceState,
): Boolean = now.link == Link.SYNCED && before?.link != Link.SYNCED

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
 * The PTT's face at rest, which says whether a press can go out, and if not why (plan §11.6). The first cause wins:
 * voice off ([voiceOn] false: the user turned it off, which unbinds the service too, so it explains everything else),
 * no attached [plant], a missing microphone grant (the service's last [fault]), no link, no net the user joined (none,
 * or one the server put the session in, where nothing is sent until the user joins a net), then listen only.
 */
internal fun restingFaceOf(
    plant: PlantLink,
    voice: VoiceState?,
    fault: Int,
    voiceOn: Boolean = true,
): PttFace =
    when {
        !voiceOn -> PttFace.VOICE_OFF
        plant != PlantLink.ATTACHED -> PttFace.NO_AUDIO
        fault == IVoiceListener.FAULT_MIC_PERMISSION -> PttFace.NO_MIC
        voice?.link != Link.SYNCED -> PttFace.NOT_CONNECTED
        !voice.inWantedNet -> PttFace.JOIN_NET
        !voice.canSpeak -> PttFace.LISTEN_ONLY
        else -> PttFace.READY
    }

/**
 * The PTT's face for the service's PTT state [code], the face at [rest] ([restingFaceOf]), whether the on-screen PTT
 * is [held], and whether a denial came while it was ([deniedWhileHeld]). A live burst shows first; then why no press
 * can go out, which also names the cause of a denial; then the hold and the denial.
 */
internal fun pttFaceOf(
    code: Int,
    rest: PttFace,
    held: Boolean,
    deniedWhileHeld: Boolean,
): PttFace =
    when {
        code == IVoiceListener.PTT_PERMIT || code == IVoiceListener.PTT_TALKING -> PttFace.TRANSMITTING
        code == IVoiceListener.PTT_TIMEOUT_WARNING -> PttFace.TIME_LIMIT
        rest != PttFace.READY -> rest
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

/** VOX for the pane: the stored switch [on] and the service's [state]. */
internal data class VoxUi(
    val on: Boolean,
    val state: Int,
)

/** VOX's line below the PTT card: what VOX does now. */
internal enum class VoxLine {
    NO_HEADSET,
    ARMED,
    OPEN,
    PAUSED_HEADSET, // no pause: VOX waits for the headset's call
    PAUSED_MIC,
    PAUSED_USER,
    WAITING_NET,
    NOT_ARMED,
}

/**
 * VOX's line for [voiceOn], the service's [plant] link and [vox]: none while voice is off, the service is not attached
 * or VOX is off. The service's word, whatever is stored: VOX that runs always shows, however it was turned on, and a
 * state this pane has no line for yet shows as on.
 */
internal fun voxLineOf(
    voiceOn: Boolean,
    plant: PlantLink,
    vox: VoxUi,
): VoxLine? =
    when {
        !voiceOn || plant != PlantLink.ATTACHED -> null
        vox.state != IVoiceListener.VOX_OFF -> VOX_LINES[vox.state] ?: VoxLine.ARMED
        else -> null
    }

/** The Settings box: checked while VOX is wanted, or while the service says it runs, so a tap then turns it off. */
internal fun voxChecked(vox: VoxUi): Boolean = vox.on || vox.state != IVoiceListener.VOX_OFF

/** VOX sensitivity's Default, which restores the default position: enabled only while the stored [position] is not it. */
internal fun voxDefaultEnabled(position: Int): Boolean = position != IVoicePlant.VOX_SENSITIVITY_DEFAULT

private val VOX_LINES =
    mapOf(
        IVoiceListener.VOX_NO_HEADSET to VoxLine.NO_HEADSET,
        IVoiceListener.VOX_ARMED to VoxLine.ARMED,
        IVoiceListener.VOX_OPEN to VoxLine.OPEN,
        IVoiceListener.VOX_PAUSED_HEADSET to VoxLine.PAUSED_HEADSET,
        IVoiceListener.VOX_PAUSED_MIC to VoxLine.PAUSED_MIC,
        IVoiceListener.VOX_PAUSED_USER to VoxLine.PAUSED_USER,
        IVoiceListener.VOX_WAITING_NET to VoxLine.WAITING_NET,
        IVoiceListener.VOX_NOT_ARMED to VoxLine.NOT_ARMED,
    )

/**
 * A join the user asked for and is not in yet, the user's net the server took away (plan §11.6), or a net the session
 * is in that the user has not joined.
 */
internal enum class Join { JOINING, NO_ACCESS, LOST, NOT_JOINED }

/**
 * The join to [wanted], the net the user last joined: none without a link. LOST while the client reports the user's
 * net lost ([VoiceState.lostNet]: the server took the session out of it, or it went away), until the user joins a net;
 * else NOT_JOINED without a request while the session is in a net (the server placed it there, or a leave found the
 * root closed), none without a request elsewhere, and none once in that net. JOINING while the net's permission answer is not in yet, as after
 * every (re)connect, or while Enter allows it and the move is on its way; NO_ACCESS when the net is not listed (gone,
 * or a Units net closed to the user) or its answer refuses Enter, which also covers a join the core blocks after a
 * refusal.
 */
internal fun joinOf(
    voice: VoiceState?,
    wanted: String?,
): Join? {
    if (voice?.link != Link.SYNCED) return null
    if (voice.lostNet != null) return Join.LOST
    if (wanted == null) return if (voice.currentPath != null) Join.NOT_JOINED else null
    if (wanted == voice.currentPath) return null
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
    val here = membersOf(voice).toSet()
    val listened = listenedOf(voice)
    // By the listened net a talker is in; null for the joined net's members and anyone no listened net holds.
    val byNet =
        voice?.talkers.orEmpty().groupBy { name ->
            if (name in here) null else listened.firstOrNull { name in voice?.members?.get(it).orEmpty() }
        }
    return Talkers(byNet[null].orEmpty(), byNet.mapNotNull { (net, names) -> net?.let { it to names } }.toMap())
}
