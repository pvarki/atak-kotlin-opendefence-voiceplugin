package fi.opendefence.atak.voice.core

/**
 * Where the voice server is for a Deploy App TAK server: Murmur has a name of its own, mumble.<domain>, beside TAK's
 * tak.<domain>, so it never holds a key that TAK clients would take for TAK's. There is no fallback to the TAK host.
 */
object VoiceHost {
    private const val TAK = "tak."
    private const val VOICE = "mumble."

    /** mumble.<domain> for the TAK host tak.<domain>, or null for any other TAK host. */
    fun of(takHost: String): String? {
        val host = takHost.trimEnd('.').lowercase()
        val domain = host.removePrefix(TAK)
        return if (domain != host && domain.isNotEmpty()) VOICE + domain else null
    }
}
