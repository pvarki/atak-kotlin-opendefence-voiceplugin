package fi.opendefence.atak.voice.probe

// The scanner's check of exceptions: the same call as SetPropertyProbe, which must stay refused, passes here only
// because src/probe/class-scan-exceptions.txt names this exact class and rule.
object ExemptedProbe {
    fun probe(
        key: String,
        value: String,
    ): String? = System.setProperty(key, value)
}
