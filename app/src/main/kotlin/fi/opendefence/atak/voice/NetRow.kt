package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.VoiceState

/**
 * One row of the pane's net tree (plan §5.4, §7 S10 commit 4): a container heading, or a net with what the user
 * can do there. [name] is the last part of [path]; the heading above and the indent ([depth]) tell `Teams/Red`
 * from a mission called Red.
 */
internal data class NetRow(
    /** A net's full path, or a container's name for a heading. */
    val path: String,
    val name: String,
    /** 0 for a container heading, 1 for the nets in it, and one more per level below. */
    val depth: Int,
    /** Enter there: the row offers a join. */
    val enter: Boolean = false,
    /**
     * The user joined this net and is in it. A net the server put the session in is not joined, so its join stays
     * offered: that is how the user may talk there.
     */
    val joined: Boolean = false,
    /** The row offers a listen toggle: Listen there, or a listener is asked for or reported. */
    val listenable: Boolean = false,
    /** The toggle's state: root A asks the client to listen here. */
    val listened: Boolean = false,
    /** The server reports our listener here. */
    val heard: Boolean = false,
    /**
     * Asked for, and the core reports listening here blocked until the next flush (plan §11.6): "No access". A net
     * whose permission answer has not arrived yet is not blocked.
     */
    val blocked: Boolean = false,
)

/**
 * The tree of [voice]'s nets, in tree order: the containers in [CONTAINERS] order, then any other by name; under each,
 * every net followed by the nets below it, by name. [wanted]
 * is what root A asks the client to listen to. A net shows if it offers a join or a listen toggle, or for context
 * above one that does; a container shows only above a net that shows. No state, or one without nets, gives no rows.
 */
internal fun netTree(
    voice: VoiceState?,
    wanted: Set<String>,
): List<NetRow> {
    val listening = voice?.listening.orEmpty()
    val synced = voice?.link == Link.SYNCED
    val own = voice?.takeIf { it.inWantedNet }?.currentPath // the net the user joined, if the session is in it
    val nets =
        voice
            ?.nets
            .orEmpty()
            .map { net ->
                val listened = net.path in wanted
                val heard = net.path in listening
                NetRow(
                    path = net.path,
                    name = net.path.substringAfterLast('/'),
                    depth = net.path.count { it == '/' },
                    enter = net.enter,
                    joined = net.path == own,
                    listenable = net.listen || listened || heard,
                    listened = listened,
                    heard = heard,
                    blocked = synced && listened && net.listenBlocked,
                )
            }
    val useful = nets.filter { it.enter || it.listenable }
    val rows = ArrayList<NetRow>()
    var container: String? = null
    for (row in nets.filter { n -> useful.any { it.path == n.path || it.path.startsWith(n.path + "/") } }.sortedWith(TREE_ORDER)) {
        val top = row.path.substringBefore('/')
        if (top != container) {
            container = top
            rows += NetRow(path = top, name = top, depth = 0)
        }
        rows += row
    }
    return rows
}

/** The server's containers in the order its own web client shows them; any other follows them. */
internal val CONTAINERS = listOf("Units", "Missions", "Teams", "Roles")

/** The containers whose many nets few users need: their headings fold, so Units, the user's own, stays in view. */
internal val FOLDABLE = setOf("Missions", "Teams", "Roles")

/**
 * [rows] ([netTree]) as shown: a [FOLDABLE] container that is not open shows its heading only. A container is open
 * by the user's last tap ([taps], by name), else while it holds the net the user joined. The user's own team and role
 * nets are listened to by default, so a listen alone leaves it folded: its heading names them ([activeIn]).
 */
internal fun foldRows(
    rows: List<NetRow>,
    taps: Map<String, Boolean>,
): List<NetRow> =
    rows.filter {
        it.depth == 0 || it.path.substringBefore('/') !in FOLDABLE ||
            isOpen(rows, it.path.substringBefore('/'), taps)
    }

/** Whether [container]'s nets show: see [foldRows]. */
internal fun isOpen(
    rows: List<NetRow>,
    container: String,
    taps: Map<String, Boolean>,
): Boolean = taps[container] ?: rows.any { it.joined && it.path.startsWith("$container/") }

/** The nets in [container] the user joined, listens to or hears: a folded heading names them. */
internal fun activeIn(
    rows: List<NetRow>,
    container: String,
): List<NetRow> = rows.filter { it.depth > 0 && it.path.startsWith("$container/") && (it.joined || it.listened || it.heard) }

// The containers in CONTAINERS order, then by path part, so "Units/1st/A" follows "Units/1st" before "Units/1st A"
// does.
private val TREE_ORDER =
    object : Comparator<NetRow> {
        override fun compare(
            a: NetRow,
            b: NetRow,
        ): Int {
            val x = a.path.split('/')
            val y = b.path.split('/')
            val rank = rankOf(x[0]).compareTo(rankOf(y[0]))
            if (rank != 0) return rank
            for (i in 0 until minOf(x.size, y.size)) {
                val c = x[i].compareTo(y[i])
                if (c != 0) return c
            }
            return x.size - y.size
        }
    }

private fun rankOf(container: String): Int = CONTAINERS.indexOf(container).takeIf { it >= 0 } ?: CONTAINERS.size
