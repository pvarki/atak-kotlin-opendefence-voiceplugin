package fi.opendefence.atak.voice.audio.devices

import fi.opendefence.atak.voice.audio.gatt.GattPttConfig
import java.util.UUID

/**
 * Aina PTT Smart Button (ASB): three buttons whose state is a bitmask in the first byte of the notify characteristic
 * 127FBEEF in the service 127FACE1, both read from a unit: green 0x01, red 0x02, yellow 0x04, and 0x80 toggling while
 * a button is held. Only green is the PTT. It advertises as "ASB" and the last six digits of its address.
 *
 * It asks for encryption on connect, so Android offers its own pairing prompt on the first link (Just Works) and
 * keeps the bond; the reader itself never bonds. A refused prompt ends the link, and the reader retries. A bonded
 * unit keeps advertising and reconnects without a new prompt.
 */
internal val AINA =
    GattPttConfig(
        namePrefix = "ASB",
        service = UUID.fromString("127face1-cb21-11e5-93d0-0002a5d5c51b"),
        characteristic = UUID.fromString("127fbeef-cb21-11e5-93d0-0002a5d5c51b"),
        pttMask = 0x01,
    )
