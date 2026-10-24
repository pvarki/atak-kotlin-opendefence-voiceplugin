// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.tx.TONE_TAIL_MS
import fi.opendefence.atak.voice.audio.tx.TONE_TAIL_SCO_MS
import java.util.concurrent.TimeUnit.MILLISECONDS

/** A frame's length in ns: a read's first sample lies this far before the read. */
private val FRAME_NS = MILLISECONDS.toNanos(FRAME_MS.toLong())

/** [VoxBusy.whose]'s flags: audio of ours may play, and another app's may. */
internal const val BUSY_OURS = 1
internal const val BUSY_OTHERS = 2

/**
 * D3's busy rule as amended (VOICE-ROADMAP §1.3, M6c): while audio plays that the microphone may hear, VOX's gate
 * decides no onset and its floor learns nothing (VoxGate), so neither the net's voice, our tones nor another app's sound
 * opens VOX, and a floor the echo canceller pulled down under the playback does not open it on the room's own noise
 * afterwards. Our audio is busy until what the track held after its last audible write has played, plus transmit's tone
 * tail, [TONE_TAIL_MS] or [TONE_TAIL_SCO_MS] over SCO, which stand for the same thing: audio that left the track can still
 * reach the microphone. Only audible writes count ([heard], from the writer), never the warm track's silence. Another
 * app's active player keeps VOX busy while it plays and [TONE_TAIL_SCO_MS] after the last one stops ([others], from the
 * playback callback), whatever the route: its audio may be on SCO, and its buffer drains after its stop. A frame is
 * busy when its first sample, a frame before its read, lies before either deadline, or while another app plays.
 * [whose] tells the two apart, so an armed run's summary counts the frames VOX sent over each (VoxDetector), and only
 * other apps' audio shows VOX held back (Vox).
 *
 * Lock-free, on [now]'s clock (System.nanoTime, which the capture thread reads too): each field has one writer, and
 * [whose] reads only volatile fields, from any thread. The count of other players is never logged.
 */
internal class VoxBusy(
    private val now: () -> Long = System::nanoTime,
) {
    @Volatile private var oursUntil = Long.MIN_VALUE // odvoice-out's: the later deadline wins

    @Volatile private var othersUntil = Long.MIN_VALUE // odvoice-play's, written ahead of the count

    @Volatile private var othersPlaying = 0 // odvoice-play's

    /** The writer put a speaker's audio or a tone into the attached track, which now holds [pendingMs] unplayed. */
    fun heard(
        pendingMs: Long,
        overSco: Boolean,
    ) {
        val until = now() + MILLISECONDS.toNanos(pendingMs + if (overSco) TONE_TAIL_SCO_MS else TONE_TAIL_MS)
        if (until > oursUntil) oursUntil = until
    }

    /**
     * The playback callback: [playing] other apps' players are active now. Each change of their count has VOX's report
     * checked again ([recheck], in ms from now): at once, and once the last one stopped, again when a frame read then
     * starts past their tail, so VOX shows itself held back exactly as long as they hold it back (Vox).
     */
    fun others(
        playing: Int,
        recheck: (afterMs: Long) -> Unit,
    ) {
        if (playing == othersPlaying) return
        if (playing == 0) othersUntil = now() + MILLISECONDS.toNanos(TONE_TAIL_SCO_MS)
        othersPlaying = playing
        recheck(0)
        if (playing == 0) recheck(TONE_TAIL_SCO_MS + FRAME_MS)
    }

    /**
     * Whose audio may play in a frame read at [at]: [BUSY_OURS], [BUSY_OTHERS], both, or 0 for none. The count is read
     * ahead of the deadline that [others] writes before it.
     */
    fun whose(at: Long = now()): Int {
        val others = othersPlaying > 0 || at - FRAME_NS < othersUntil
        val ours = at - FRAME_NS < oursUntil
        return (if (ours) BUSY_OURS else 0) or (if (others) BUSY_OTHERS else 0)
    }

    /** Whether a frame read at [at] may hold audio that plays, ours or another app's. */
    fun busy(at: Long = now()): Boolean = whose(at) != 0
}

/**
 * Other apps' active players among [usages], the usages of every active player the platform lists: one fewer when
 * [ours], our open track's usage (0 for none), is among them. Usage is all a non-system app is told of each player
 * (AOSP's anonymized playback configurations carry no uid or session), so another app's player with our track's usage
 * hides behind ours while both play.
 */
internal fun othersAmong(
    usages: List<Int>,
    ours: Int,
): Int = usages.size - if (ours != 0 && ours in usages) 1 else 0
