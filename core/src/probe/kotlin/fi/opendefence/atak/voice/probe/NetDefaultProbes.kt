package fi.opendefence.atak.voice.probe

import java.net.Authenticator
import java.net.ProxySelector

object AuthenticatorProbe {
    fun probe(authenticator: Authenticator) = Authenticator.setDefault(authenticator)
}

object ProxySelectorProbe {
    fun probe(selector: ProxySelector) = ProxySelector.setDefault(selector)
}
