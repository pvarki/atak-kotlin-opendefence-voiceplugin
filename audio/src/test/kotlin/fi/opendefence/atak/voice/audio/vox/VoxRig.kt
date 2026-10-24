// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
import android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
import android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
import android.media.AudioDeviceInfo.TYPE_USB_HEADSET
import android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.after
import fi.opendefence.atak.voice.audio.focus.AudioControllerImpl
import fi.opendefence.atak.voice.audio.focus.FakeAudio
import fi.opendefence.atak.voice.audio.route.Port
import fi.opendefence.atak.voice.audio.route.RouteSnapshot
import fi.opendefence.atak.voice.audio.route.SCO_COOLDOWN_MS
import fi.opendefence.atak.voice.audio.route.ScoRig
import java.io.File
import java.util.concurrent.TimeUnit.MILLISECONDS
import kotlin.io.path.createTempDirectory

/**
 * A real Vox on a manual clock, over a real ScoLink (ScoRig) and a controller on FakeAudio, with the devices, the arm,
 * can-talk and the keyguard as plain fields, a recording capture ([calls]: "arm", "start b", "stop", "release g",
 * "untag b"), the record's stops and the call mode's changes in the order they come ([order]: "stop", "mode on",
 * "mode off"), and its pause mark in a temp directory, which [restart] reads again as a new process would.
 *
 * VOX's id in the dispatcher records in [calls] too: "down vox b", which transmit takes ([takesPress]) with its capture
 * of b, "up vox" (in [order] as well), which stops transmit, whose capture then ends, and "forget vox". The record's
 * routed input ([recordInput]) is the last one it reported, [carries] says whether its frames carry the open's number,
 * and [busy] stands for D3's busy rule at the open. HELD_BACK reads the rule itself ([voxBusy]) as VoiceService has it,
 * other apps' players change through [others], and VOX's re-checks run on the clock. What VOX tells its run's summary
 * records in [sends]: "on air", "off air", "refused busy" and "refused locked on USB". For AUDIT lines: each change of
 * the switch records in [switches], each lift in [lifts] ("USER by press", "MIC by switch"), and the first open refused
 * as locked on USB after each lock counts in [lockedUsbOpens].
 */
internal class VoxRig(
    private val bluetooth: Boolean = true, // VOX_BLUETOOTH's production value aside: HeadsetRouteTest pins that
) {
    val scheduler = ManualScheduler()
    val sco = ScoRig(scheduler)
    val audio = FakeAudio()
    val controller =
        AudioControllerImpl(
            scheduler,
            audio.system,
            useSpeaker = { false },
            onSuspend = {},
            onFocusLost = {},
            onGiveBack = {},
            coolDownMs = { SCO_COOLDOWN_MS },
        )
    private val dir = createTempDirectory("vox").toFile()
    val mark = VoxPauseMark(File(dir, "vox-pause")).also { it.erase() } // as the plugin's first switch-off leaves it
    val voxBusy = VoxBusy { MILLISECONDS.toNanos(scheduler.now) }

    var inputs = listOf(MIC)
    var output: Port? = SPEAKER
    var scoClass: Int? = null
    var armed = true
    var canTalk = true
    var transmitting = false
    var locked = false
    var takesPress = true
    var recordInput: Port? = null
    var carries = true
    var busy = false

    val calls = mutableListOf<String>()
    val order = mutableListOf<String>()
    val sends = mutableListOf<String>()
    val switches = mutableListOf<Boolean>()
    val lifts = mutableListOf<String>()
    var generation = 0 // the last hold's
        private set
    val reports = mutableListOf<VoxState>()
    var lockedConnects = 0
        private set
    var lockedUsbOpens = 0
        private set

    var vox: Vox = newVox()
        private set

    private fun newVox(): Vox =
        Vox(
            audio = scheduler,
            scoLink = sco.link,
            mark = mark,
            devices = { RouteSnapshot(inputs, output, scoClass, null) },
            armed = { armed },
            canTalk = { canTalk },
            transmitting = { transmitting },
            locked = { locked },
            arm = {
                calls += "arm"
                ++generation
            },
            start = { calls += "start $it" },
            stop = {
                calls += "stop"
                order += "stop"
            },
            releaseHold = { calls += "release $it" },
            holdMode = { on ->
                order += if (on) "mode on" else "mode off"
                controller.holdMode(on)
            },
            report = { reports += it },
            lockedConnect = { lockedConnects++ },
            lockedUsbOpen = { lockedUsbOpens++ },
            switched = { switches += it },
            lifted = { pause, byPress -> lifts += "$pause by ${if (byPress) "press" else "switch"}" },
            press = { b ->
                calls += "down vox $b"
                if (takesPress) vox.capture(b) // transmit's start, within the dispatcher's down
                takesPress
            },
            release = {
                calls += "up vox"
                order += "up vox"
                vox.capture(null) // the dispatcher stops transmit, which ends its capture
            },
            forget = { calls += "forget vox" },
            untag = { calls += "untag $it" },
            tagged = { carries },
            routed = { recordInput },
            busy = { busy },
            othersBusy = { (voxBusy.whose() and BUSY_OTHERS) != 0 },
            onAir = { on -> sends += if (on) "on air" else "off air" },
            refusedBusy = { sends += "refused busy" },
            refusedLockedUsb = { sends += "refused locked on USB" },
            now = { scheduler.now },
            bluetooth = bluetooth,
        )

    /** The service starts again, a new process too: a new Vox over the same mark. */
    fun restart() {
        vox.shutdown()
        vox = newVox()
    }

    fun plugWired() = devices(listOf(MIC, WIRED_IN), WIRED_OUT, null)

    /** A USB headset joins the wired one, and the router plays on it. */
    fun plugUsb() = devices(listOf(MIC, WIRED_IN, USB_IN), USB_OUT, null)

    fun connectEarbuds(bluetoothClass: Int = HEADPHONES) = devices(listOf(MIC, EARBUDS_IN), EARBUDS_OUT, bluetoothClass)

    fun unplug() = devices(listOf(MIC), SPEAKER, null)

    private fun devices(
        inputs: List<Port>,
        output: Port,
        bluetoothClass: Int?,
    ) {
        this.inputs = inputs
        this.output = output
        scoClass = bluetoothClass
        vox.devicesChanged()
    }

    /** The playback callback: [playing] other apps' players are active now, and VOX's re-checks are posted. */
    fun others(playing: Int) = voxBusy.others(playing) { ms -> scheduler.after(ms) { vox.othersChanged() } }

    /** The record reports its input, with the last hold's generation. */
    fun routed(port: Port?) {
        recordInput = port
        vox.onRoute(port, generation)
    }

    /** A wired headset, the switch on, and the record's input checked: ARMED. */
    fun armWired() {
        plugWired()
        vox.setSwitch(true)
        routed(WIRED_IN)
    }

    fun removeDir() = dir.deleteRecursively()

    companion object {
        val MIC = Port(TYPE_BUILTIN_MIC, 1, "bottom")
        val SPEAKER = Port(TYPE_BUILTIN_SPEAKER, 2, "")
        val WIRED_IN = Port(TYPE_WIRED_HEADSET, 10, "")
        val WIRED_OUT = Port(TYPE_WIRED_HEADSET, 11, "")
        val USB_IN = Port(TYPE_USB_HEADSET, 20, "card=1;device=0")
        val USB_OUT = Port(TYPE_USB_HEADSET, 21, "card=1;device=0")
        val EARBUDS_IN = Port(TYPE_BLUETOOTH_SCO, 30, "AA:BB:CC:00:00:01")
        val EARBUDS_OUT = Port(TYPE_BLUETOOTH_SCO, 31, "AA:BB:CC:00:00:01")
        val OTHER_EARBUDS_IN = Port(TYPE_BLUETOOTH_SCO, 40, "AA:BB:CC:00:00:05")
        val OTHER_EARBUDS_OUT = Port(TYPE_BLUETOOTH_SCO, 41, "AA:BB:CC:00:00:05")
        const val HEADPHONES = 0x0418
        const val CAR_AUDIO = 0x0420
    }
}
