// SPDX-License-Identifier: Apache-2.0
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
 * The tree of [voice]'s nets, in tree order: under each container, every net followed by the nets below it. [wanted]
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

// By path part, so "Units/1st/A" follows "Units/1st" before "Units/1st A" does.
private val TREE_ORDER =
    object : Comparator<NetRow> {
        override fun compare(
            a: NetRow,
            b: NetRow,
        ): Int {
            val x = a.path.split('/')
            val y = b.path.split('/')
            for (i in 0 until minOf(x.size, y.size)) {
                val c = x[i].compareTo(y[i])
                if (c != 0) return c
            }
            return x.size - y.size
        }
    }
