package fi.opendefence.atak.voice.core.nets

import com.google.protobuf.MessageLite
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.Net
import fi.opendefence.atak.voice.core.VoiceState
import fi.opendefence.atak.voice.core.wire.Mumble

/**
 * Murmur's channel tree, its users and our permissions, as one session sees them. Coded
 * against the voice server's tree at the OpenDefence platform's `mumble/src/mumblermapi/channels.py` on
 * `feat/voice-murmur`: `Units/`, `Missions/` (with `Guard`), `Teams/` and `Roles/` under the root.
 *
 * - A net is addressed by its full path, such as `Teams/Red`, so the same name in two branches is two nets.
 * - The root and its direct children, the containers, are never nets: the root means "no net".
 * - A temporary channel, and any below it, has no path, so it is never a net: Murmur's root ACL lets any enrolled user
 *   make one and the OpenDefence platform makes none, so one could take the path of a net that went away. The
 *   session in one is in no net.
 * - Membership comes only from PermissionQuery replies. A join the server refused, or a net it moved us out of,
 *   blocks joining that path until the next flush; a listener it refused or stopped blocks listening there. So
 *   the client never fights the agent (the OpenDefence platform's `agent.py`, `enforce.py`), which only ever removes
 *   a listener, never adds one, and a refused join never costs a listener.
 * - A flush makes every answer stale rather than forgetting it. Murmur flushes this client on every ACL change
 *   anywhere on the server and on each of our own moves, so a stale answer still lists the net and keeps Speak,
 *   and only a fresh answer allows a join or a listen.
 *
 * Owned by the core thread; not thread-safe.
 */
internal class Nets {
    private class Channel(
        var parent: Int? = null,
        var name: String? = null,
        var temporary: Boolean = false,
    )

    private class User(
        var name: String? = null,
        var channel: Int? = null,
        var mute: Boolean = false,
        var deaf: Boolean = false,
        val listening: MutableSet<Int> = HashSet(),
    )

    private val channels = HashMap<Int, Channel>()
    private val users = HashMap<Int, User>()
    private val permissions = HashMap<Int, Int>()
    private val fresh = HashSet<Int>() // channels answered since the last flush
    private val joinBlocked = HashSet<String>()
    private val listenBlocked = HashSet<String>()

    /**
     * Applies one server message and returns the channels to query: every channel after a flush, the id of a
     * channel a ChannelState names for the first time, and none otherwise. [self] is our session, or 0 before
     * ServerSync. A flush runs [flush] first, so the answer the flush itself carries counts as fresh.
     */
    fun apply(
        body: MessageLite,
        self: Int,
    ): List<Int> {
        when (body) {
            is Mumble.ChannelState -> return channelState(body)
            is Mumble.PermissionQuery -> return permission(body)
            is Mumble.ChannelRemove -> channelRemove(body)
            is Mumble.UserState -> userState(body, self)
            is Mumble.UserRemove -> users.remove(body.session)
        }
        return emptyList()
    }

    private fun channelState(c: Mumble.ChannelState): List<Int> {
        if (!c.hasChannelId()) return emptyList()
        val known = c.channelId in channels
        val channel = channels.getOrPut(c.channelId) { Channel() }
        if (c.hasParent()) channel.parent = c.parent
        if (c.hasName()) channel.name = c.name
        if (c.hasTemporary()) channel.temporary = c.temporary
        return if (known) emptyList() else listOf(c.channelId)
    }

    private fun channelRemove(r: Mumble.ChannelRemove) {
        permissions.remove(r.channelId)
        fresh.remove(r.channelId)
        channels.remove(r.channelId)
        users.values.forEach { it.listening.remove(r.channelId) }
    }

    private fun userState(
        u: Mumble.UserState,
        self: Int,
    ) {
        if (!u.hasSession()) return
        val user = users.getOrPut(u.session) { User() }
        if (u.hasName()) user.name = u.name
        // Server mute and deaf: Murmur drops the voice of a muted user whatever the ACL says.
        if (u.hasMute()) user.mute = u.mute
        if (u.hasDeaf()) user.deaf = u.deaf
        // Murmur names no actor when it acts on the agent's behalf, and our own session when it carries out our
        // request; before ServerSync, [self] is still unknown.
        val mine = self != 0 && u.session == self
        val byUs = mine && u.hasActor() && u.actor == self
        val byOther = mine && !byUs
        if (u.hasChannelId()) {
            val left = user.channel
            user.channel = u.channelId
            if (byOther && left != null && left != u.channelId) pathOf(left)?.let { joinBlocked += it }
        }
        // Murmur echoes our request whole, so an add it refused with a PermissionDenied just before is still in
        // it. We never ask to listen where listening is blocked, nor with a join, whose flush would lift the block
        // before the echo, so such an add in our own echo is a refused one.
        u.listeningChannelAddList.filterTo(user.listening) { id -> id in channels && !(byUs && pathOf(id) in listenBlocked) }
        for (id in u.listeningChannelRemoveList) {
            if (user.listening.remove(id) && byOther) pathOf(id)?.let { listenBlocked += it }
        }
    }

    private fun permission(q: Mumble.PermissionQuery): List<Int> {
        val all = if (q.flush) flush() else emptyList()
        if (q.hasChannelId() && q.hasPermissions()) {
            permissions[q.channelId] = q.permissions
            fresh += q.channelId
        }
        return all
    }

    /**
     * Makes every answer stale and drops every block; returns every channel id, to query again. A stale answer
     * still lists its net and keeps Speak, but allows no join or listen until the fresh one arrives.
     */
    fun flush(): List<Int> {
        fresh.clear()
        joinBlocked.clear()
        listenBlocked.clear()
        return channels.keys.sorted()
    }

    /** The id of the net at [path]; null for the root, a container or an unknown path. */
    fun idOf(path: String): Int? = channels.keys.firstOrNull { pathOf(it) == path && isNet(path) }

    /**
     * The full path of channel [id]; null for the root, an unknown channel, a name that cannot be a path, or a temporary
     * channel or one below it.
     */
    fun pathOf(id: Int): String? {
        val names = ArrayDeque<String>()
        var at = id
        while (at != ROOT) {
            val channel = channels[at] ?: return null
            val name = channel.name ?: return null
            if (channel.temporary) return null // a user's own, never a net
            if (name.isEmpty() || '/' in name || names.size == MAX_DEPTH) return null // unaddressable, or a loop
            names.addFirst(name)
            at = channel.parent ?: return null
        }
        return names.joinToString("/").ifEmpty { null }
    }

    /** The full path of channel [id] if it is a net; null for the root, a container or an unknown channel. */
    fun netOf(id: Int): String? = pathOf(id)?.takeIf(::isNet)

    /** Enter there in a fresh answer, and joining there not blocked. */
    fun canJoin(path: String): Boolean = path !in joinBlocked && granted(path, ENTER)

    /** Enter in the root in a fresh answer: a leave may move the session there. */
    fun canEnterRoot(): Boolean = ROOT in fresh && has(ROOT, ENTER)

    /** Listen there in a fresh answer, and listening there not blocked. */
    fun canListen(path: String): Boolean = path !in listenBlocked && granted(path, LISTEN)

    private fun granted(
        path: String,
        bit: Int,
    ): Boolean = idOf(path)?.let { it in fresh && has(it, bit) } == true

    private fun has(
        id: Int,
        bit: Int,
    ): Boolean = (permissions[id] ?: 0) and bit != 0

    /** Blocks joining [path] until the next flush: after an Enter PermissionDenied or a ChannelFull. */
    fun blockJoin(path: String) {
        joinBlocked += path
    }

    /** Blocks listening to [path] until the next flush: after a Listen PermissionDenied or a listener limit. */
    fun blockListen(path: String) {
        listenBlocked += path
    }

    /** Murmur's name for [session], if a UserState gave one. */
    fun nameOf(session: Int): String? = users[session]?.name

    /** The channel [session] is in, if a UserState named one. */
    fun channelOf(session: Int): Int? = users[session]?.channel

    /** The net [self] is in; null in the root, a container or an unknown channel. */
    fun currentPath(self: Int): String? = channelOf(self)?.let(::netOf)

    /** The nets [self] listens to, as the server reports them in UserState; never the root or a container. */
    fun listening(self: Int): Set<String> = users[self]?.listening.orEmpty().mapNotNullTo(HashSet(), ::netOf)

    /** Every channel [self] listens to, as the server reports them in UserState: the root and containers too. */
    fun listeningIds(self: Int): Set<Int> = users[self]?.listening?.toSet().orEmpty()

    /**
     * [s] with the tree filled in: our net, the nets we listen to, who is in each net, the nets sorted by path, whether
     * our net is [wanted], the one the user last joined (null while a join of ours elsewhere is unanswered), and
     * `canSpeak` (SYNCED, in [wanted], Speak there, and not server-muted or deafened). A `Units/` net is listed only if
     * it, or a net below it, has the Enter permission, so ancestors stay for context, as in the browser (the
     * OpenDefence platform's `mumble/ui/src/voice/nets.ts`).
     *
     * This is the one place that decides where we may talk. Only the net counts, never who moved us there: the actor
     * is the server's word, and our own move carries out a join the user may have replaced since.
     */
    fun into(
        s: VoiceState,
        self: Int,
        wanted: String?,
    ): VoiceState {
        val all = channels.keys.mapNotNull { id -> netOf(id)?.let { id to it } }
        val enterable = all.filter { (id, _) -> has(id, ENTER) }.map { (_, path) -> path }
        val nets =
            all
                .filter { (_, path) -> !path.startsWith(UNITS) || enterable.any { it == path || it.startsWith("$path/") } }
                .map { (id, path) ->
                    val enter = path !in joinBlocked && has(id, ENTER)
                    val blocked = path in listenBlocked
                    Net(path, enter, !blocked && has(id, LISTEN), id in permissions, blocked)
                }.sortedBy { it.path }
        val members =
            users.values
                .mapNotNull { u -> u.name?.let { name -> u.channel?.let(::netOf)?.let { it to name } } }
                .groupBy({ it.first }, { it.second })
                .mapValues { (_, names) -> names.sorted() }
        val current = currentPath(self)
        val chosen = current?.takeIf { it == wanted } // our net, if the user joined it
        val me = users[self]
        val speak = chosen != null && idOf(chosen)?.let { has(it, SPEAK) } == true && me?.mute != true && me?.deaf != true
        return s.copy(
            currentPath = current,
            listening = listening(self),
            members = members,
            nets = nets,
            inWantedNet = chosen != null,
            canSpeak = s.link == Link.SYNCED && speak,
        )
    }

    private fun isNet(path: String): Boolean = '/' in path // depth 2 or more: not the root or a container

    companion object {
        const val ROOT = 0
        private const val UNITS = "Units/"
        private const val MAX_DEPTH = 32 // a loop in a broken tree ends here

        // Mumble's permission bits, as the agent writes them (the OpenDefence platform's enforce.py).
        const val ENTER = 0x04
        const val SPEAK = 0x08
        const val LISTEN = 0x800
    }
}

/**
 * The nets to follow by listening: root A recomputes this on every state and calls
 * `VoiceClient.listen` for the difference. It never joins anything, so transmitting anywhere takes a deliberate
 * join (a safe default).
 *
 * - `Missions/Guard` whenever the tree has it, so root A needs no Guard special case;
 * - every other `Missions/<name>` with Enter or Listen: the server admits a TAK mission's subscribers, and grants
 *   the two together (the OpenDefence platform's `enforce.py`), so a refused join, which clears `enter` alone, keeps
 *   the net;
 * - `Teams/<team>` and `Roles/<role>` from the ATAK preferences, when given and the net exists. Their values are
 *   the server's channel names one to one (the OpenDefence platform's `channels.py`: 14 colours, 8 roles), matched
 *   exactly.
 *
 * Pure: the core still adds a listener only where Listen is granted.
 */
fun desiredListens(
    nets: List<Net>,
    team: String?,
    role: String?,
): Set<String> {
    val paths = nets.mapTo(HashSet()) { it.path }
    val desired = LinkedHashSet<String>()
    if (GUARD in paths) desired += GUARD
    nets.filter { (it.enter || it.listen) && isChild(MISSIONS, it.path) }.mapTo(desired) { it.path }
    for ((container, name) in listOf(TEAMS to team, ROLES to role)) {
        val path = container + (name ?: continue)
        if (isChild(container, path) && path in paths) desired += path
    }
    return desired
}

// True if [path] names a channel directly under [container]: never the container itself, nor a deeper channel.
private fun isChild(
    container: String,
    path: String,
): Boolean = path.startsWith(container) && path.length > container.length && '/' !in path.substring(container.length)

private const val MISSIONS = "Missions/"
private const val TEAMS = "Teams/"
private const val ROLES = "Roles/"
private const val GUARD = "${MISSIONS}Guard"
