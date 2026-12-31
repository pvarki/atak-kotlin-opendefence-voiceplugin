package fi.opendefence.atak.voice.devices

/**
 * The hold keys ([HoldKey]) share one input, INPUT_KEY: the first key that goes down presses it, and the last one
 * up releases it, so letting go of one key never ends a press that another key still holds (the Samsung Active Key
 * and volume up). Each [HoldKey] reports its own downs and ups in pairs, which keeps the count exact. Main thread.
 */
internal class KeyHolds(
    private val onPtt: (down: Boolean) -> Unit,
) {
    private var held = 0

    /** One key's edge, as its [HoldKey] reports it. */
    fun key(down: Boolean) {
        if (down) {
            if (held++ == 0) onPtt(true)
        } else if (held > 0 && --held == 0) {
            onPtt(false)
        }
    }
}
