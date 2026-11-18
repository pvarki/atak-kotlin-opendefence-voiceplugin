package fi.opendefence.atak.voice.probe

import java.security.Provider
import java.security.Security

object InsertProviderProbe {
    fun probe(provider: Provider): Int = Security.insertProviderAt(provider, 1)
}
