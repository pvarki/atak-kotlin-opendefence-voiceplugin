package fi.opendefence.atak.voice

import android.content.Context
import fi.opendefence.atak.voice.core.VoiceHost

/** A TAK server ATAK has configured: its host and port, its name in ATAK, and whether ATAK is connected to it now. */
internal data class AtakServer(
    val server: TakServer,
    val name: String,
    val connected: Boolean,
)

/** Which TAK server's voice the plugin uses now ([pickServer]). */
internal sealed interface Pick {
    /** Dial this server's voice. */
    data class Use(
        val server: AtakServer,
    ) : Pick

    /** ATAK is connected to no TAK server: "Connect ATAK to the TAK server first". */
    data object NoServer : Pick

    /** ATAK is connected, but to no Deploy App TAK server: "No service in connected TAK server". */
    data object NoVoice : Pick
}

/** The configured Deploy App TAK servers, `tak.<domain>`: only they can have voice. */
internal fun deployServers(configured: List<AtakServer>): List<AtakServer> = configured.filter { VoiceHost.of(it.server.host) != null }

/** What the question offers: the Deploy App servers ATAK is connected to now. */
internal fun offeredServers(configured: List<AtakServer>): List<AtakServer> = deployServers(configured).filter { it.connected }

/**
 * Which TAK server voice uses: the user's [chosen] one while ATAK is connected to it, else the first Deploy App TAK
 * server ATAK is connected to. With none connected the client goes, and the next outputs change brings one back.
 */
internal fun pickServer(
    configured: List<AtakServer>,
    chosen: TakServer?,
): Pick {
    val connected = offeredServers(configured)
    return when {
        connected.isNotEmpty() -> Pick.Use(connected.firstOrNull { chosen != null && sameServer(it.server, chosen) } ?: connected.first())
        configured.any { it.connected } -> Pick.NoVoice
        else -> Pick.NoServer
    }
}

/** Whether there is a choice: two or more Deploy App servers connected. The question and Settings' Change need it. */
internal fun serverChoosable(configured: List<AtakServer>): Boolean = offeredServers(configured).size >= 2

/** The key ODVoice knows a TAK server by: its host in lower case, and its port. */
internal fun serverKey(server: TakServer): String = "${server.host.lowercase()}:${server.port}"

/** Whether [a] and [b] are one TAK server: the same [serverKey]. */
internal fun sameServer(
    a: TakServer,
    b: TakServer,
): Boolean = serverKey(a) == serverKey(b)

/**
 * The Deploy App servers in ATAK's [configured] ones that [known] lacks, by [serverKey], while [known] holds some: new
 * TAK server connections were imported. The first servers a device shows ODVoice are no import.
 */
internal fun importedKeys(
    known: Set<String>,
    configured: List<AtakServer>,
): Set<String> = if (known.isEmpty()) emptySet() else deployServers(configured).mapTo(HashSet()) { serverKey(it.server) } - known

/**
 * Whether the question shows by itself now: an imported server the user has not answered about ([askFor]) is connected,
 * and so is another Deploy App server, so there is a choice.
 */
internal fun askNow(
    askFor: Set<String>,
    configured: List<AtakServer>,
): Boolean = serverChoosable(configured) && offeredServers(configured).any { serverKey(it.server) in askFor }

/** A server as the dialog and Settings name it: its name in ATAK and its host, or the host alone when they match. */
internal fun serverLabel(
    context: Context,
    s: AtakServer,
): String = if (s.name == s.server.host) s.name else context.getString(R.string.server_label, s.name, s.server.host)
