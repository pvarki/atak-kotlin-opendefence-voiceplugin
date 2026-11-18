package fi.opendefence.atak.voice.probe

object SetPropertyProbe {
    fun probe(
        key: String,
        value: String,
    ): String? = System.setProperty(key, value)
}
