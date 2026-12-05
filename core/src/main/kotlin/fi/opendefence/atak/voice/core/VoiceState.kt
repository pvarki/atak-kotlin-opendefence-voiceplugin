package fi.opendefence.atak.voice.core

/** The voice link, as `VoiceClient` reports it (plan §11.4). TCP, TLS and authentication are phases of [CONNECTING]. */
enum class Link { CLOSED, CONNECTING, SYNCED, BACKOFF, REFUSED }

/**
 * A backoff schedule (plan §5.3, §11.2; the values are proposals, N15). The last delay repeats. [STOP] has no
 * timer: the next `connect()` (a network change, a host change or a plugin reload) retries, so no refusal is a
 * dead end.
 */
enum class Retry(
    private val scheduleMs: LongArray?,
) {
    SHORT(longArrayOf(1_000, 2_000, 4_000, 8_000, 10_000)),
    NORMAL(longArrayOf(1_000, 2_000, 4_000, 8_000, 15_000, 30_000, 60_000)),
    LONG(longArrayOf(30_000, 60_000, 120_000, 300_000)),
    STOP(null),
    ;

    /** The wait before retry number [attempt] (0 first), or null for [STOP]. */
    fun delayMs(attempt: Int): Long? = scheduleMs?.let { it[attempt.coerceIn(0, it.lastIndex)] }
}

/** Why the link is down: every failure becomes exactly one of these, each with one [Retry] tier (plan §5.3). */
enum class Refusal(
    val retry: Retry,
) {
    /** The chain, the host or the protocol failed; the AUDIT line names which. */
    TLS(Retry.STOP),

    /** No p12, no valid key, a refused CN, a blank device UID, no anchor, or Reject NoCertificate. */
    NO_IDENTITY(Retry.STOP),

    /** Reject WrongUserPW: revoked, voice disabled or a CN mismatch. Not final. */
    WRONG_USER_PW(Retry.LONG),

    /** UserRemove for our own session. */
    KICKED(Retry.LONG),

    /** Reject AuthenticatorFail: the server cannot check the certificate now. */
    AUTHENTICATOR_FAIL(Retry.SHORT),

    /** Reject WrongServerPW: the server's agent is down. */
    WRONG_SERVER_PW(Retry.NORMAL),

    /** Reject ServerFull. */
    SERVER_FULL(Retry.NORMAL),

    /** Any other Reject: None, WrongVersion, InvalidUsername, UsernameInUse. */
    OTHER_REJECT(Retry.NORMAL),

    /**
     * Nothing at the voice server's host: its name does not resolve, or the TCP connect fails (refused, unreachable or
     * timed out). The TAK server's deployment may have no voice service.
     */
    NO_SERVER(Retry.NORMAL),

    /** An I/O error, EOF, a timeout, an oversized frame or any other SSLException. */
    LINK_LOST(Retry.NORMAL),
}

/**
 * A net the user may see (plan §5.4): a channel addressed by its full path, such as `Teams/Red`. Never the root
 * or one of the four containers. [enter] is false while joining the path is blocked (a refused join, a ChannelFull
 * or a server move), and [listen] while listening there is (a Listen denial, a listener limit or a listener someone
 * else removed), each until the next flush (plan §11.6).
 */
data class Net(
    val path: String,
    val enter: Boolean,
    val listen: Boolean,
    /** A PermissionQuery answer for the net arrived this session; until then every permission above reads false. */
    val answered: Boolean = true,
    /** Listening here is blocked until the next flush, so [listen] is false whatever the answer (plan §11.6). */
    val listenBlocked: Boolean = false,
)

/** One immutable snapshot of the voice link (plan §2.5, §11.2). */
data class VoiceState(
    val link: Link = Link.CLOSED,
    /** The cause of the last failure; null once SYNCED. */
    val refusal: Refusal? = null,
    /** A kick or reject reason, cleaned; render it only as plain text. */
    val serverText: String? = null,
    /**
     * The net the session is in; null means the root, which means "no net". The server places the session at the sync
     * and may move it, so it need not be the net the user joined ([inWantedNet]).
     */
    val currentPath: String? = null,
    /** The nets we listen to, by full path, as Murmur reports them: not the ones we asked for. */
    val listening: Set<String> = emptySet(),
    /** Sorted by full path. */
    val nets: List<Net> = emptyList(),
    /** Murmur's names of the users in each net, by full path, sorted; a net nobody is in is absent. */
    val members: Map<String, List<String>> = emptyMap(),
    /** Murmur's names of the users now sending into a channel we hear. */
    val talkers: List<String> = emptyList(),
    /**
     * [currentPath] is the net the user last joined (`VoiceClient.join`), and no join of ours to another net is
     * unanswered. False in no net, before any join, and wherever else the server put the session: at the sync, by an
     * admin's move, or up to an ancestor when its net, or one above, was renamed or deleted. Talk there would reach
     * people the user never chose, so none goes out from the client's reading of the move until the session is back in
     * that net: by the client's standing join, or, once that net is lost ([lostNet]), only by the user's next join.
     * Talk written before that reading (about a round trip, plus the link's queue) still reaches the new net: voice
     * follows the session at the server.
     */
    val inWantedNet: Boolean = false,
    /**
     * The net the user last joined once the server took the session out of it (a move not ours: an admin's, or one with
     * no actor when its net or one above is renamed or deleted) or it went away (its channel removed, renamed or moved,
     * or no net there at the sync); null again at the user's next join. The client never joins it again by itself, so
     * nothing is sent until the user joins a net (P26), and root A forgets the stored net.
     */
    val lostNet: String? = null,
    /** SYNCED, [inWantedNet], Speak granted there, and not server-muted or deafened. */
    val canSpeak: Boolean = false,
)
