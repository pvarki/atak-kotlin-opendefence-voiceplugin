package fi.opendefence.atak.voice.probe

import sun.misc.Unsafe

object UnsafeProbe {
    fun probe(unsafe: Unsafe): Int = unsafe.addressSize()
}
