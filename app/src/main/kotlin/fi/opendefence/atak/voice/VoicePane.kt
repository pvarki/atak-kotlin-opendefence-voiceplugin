// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.atak.plugins.impl.PluginLayoutInflater
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.redactedAddress
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.VoiceState

/**
 * The plugin's pane (plan §7 S9 commit 6, S10 commit 4, §11.6): the voice status, the audio service's state and
 * faults, the current talkers, the PTT state, the on-screen PTT, and the net tree ([netTree]): each net with a
 * join where Enter allows it and a listen toggle where it is listenable. "Allow microphone" shows on
 * FAULT_MIC_PERMISSION and starts the service's permission activity. A net the user joined or asked to listen to
 * that the server blocks shows as "No access to <path>". [listen] reports a toggle; root A keeps the toggles in
 * memory only.
 *
 * The PTT device picker (plan §7 S11 commit 3): the selected device and its link, "Scan for PTT devices" ([scanPtt])
 * and the devices found, each with a "Use" ([pickPtt] with its address), and "Forget the PTT device" ([pickPtt]
 * with null). Names come from the devices' own advertising and show as plain text; addresses show redacted. The
 * "PTT tones" toggle reports through [tones].
 *
 * Main thread only. Every text goes through TextView.setText(String): plain text, never HTML (P7); server text
 * arrives cleaned by the core. [ptt] gets true on the press and false on the release, once each. Only lifting the
 * finger releases it: the PTT sits outside the pane's ScrollView, and on the press it asks every ancestor, ATAK's
 * pane container too, not to take the gesture over. A pane that closes or hides during a press releases it
 * ([release]).
 */
internal class VoicePane(
    private val context: Context,
    private val join: (path: String) -> Unit,
    private val listen: (path: String, on: Boolean) -> Unit,
    private val ptt: (down: Boolean) -> Unit,
    askPermission: () -> Unit,
    private val pickPtt: (address: String?) -> Unit,
    scanPtt: () -> Unit,
    tones: (on: Boolean) -> Unit,
) {
    val view: View = PluginLayoutInflater.inflate(context, R.layout.pane, null)
    private val status: TextView = view.findViewById(R.id.voice_status)
    private val audio: TextView = view.findViewById(R.id.audio_status)
    private val allowMic: Button = view.findViewById(R.id.allow_microphone)
    private val talker: TextView = view.findViewById(R.id.talker)
    private val pttState: TextView = view.findViewById(R.id.ptt_state)
    private val pttButton = PttButton(context)
    private val netReason: TextView = view.findViewById(R.id.net_reason)
    private val nets: LinearLayout = view.findViewById(R.id.nets)
    private val pttDevice: TextView = view.findViewById(R.id.ptt_device)
    private val pttForget: Button = view.findViewById(R.id.ptt_forget)
    private val pttDevices: LinearLayout = view.findViewById(R.id.ptt_devices)
    private val pttTones: CheckBox = view.findViewById(R.id.ptt_tones)
    private var shownRows: List<NetRow>? = null
    private var shownDevices: Pair<String?, List<PttDevice>>? = null
    private var pressed = false

    init {
        pttButton.setText(context.getString(R.string.ptt))
        pttButton.minHeight = (PTT_MIN_HEIGHT_DP * context.resources.displayMetrics.density).toInt()
        view.findViewById<FrameLayout>(R.id.ptt_slot).addView(
            pttButton,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        allowMic.setOnClickListener(
            object : View.OnClickListener {
                override fun onClick(v: View) = guarded("allow microphone") { askPermission() }
            },
        )
        view.findViewById<Button>(R.id.ptt_scan).setOnClickListener(
            object : View.OnClickListener {
                override fun onClick(v: View) = guarded("ptt scan") { scanPtt() }
            },
        )
        pttForget.setOnClickListener(
            object : View.OnClickListener {
                override fun onClick(v: View) = guarded("ptt forget") { pickPtt(null) }
            },
        )
        pttTones.setOnClickListener(
            object : View.OnClickListener {
                override fun onClick(v: View) = guarded("ptt tones") { tones(pttTones.isChecked) }
            },
        )
        pttButton.setOnTouchListener(
            object : View.OnTouchListener {
                override fun onTouch(
                    v: View,
                    event: MotionEvent,
                ): Boolean {
                    guarded("ptt") {
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                v.parent?.requestDisallowInterceptTouchEvent(true) // a drift is no scroll
                                press()
                            }

                            MotionEvent.ACTION_UP -> {
                                release()
                                v.performClick()
                            }

                            MotionEvent.ACTION_CANCEL -> {
                                release()
                            }
                        }
                    }
                    return true
                }
            },
        )
    }

    /** Ends a press in progress: the pane closed or hid, or the plugin stops. */
    fun release() {
        if (!pressed) return
        pressed = false
        ptt(false)
    }

    private fun press() {
        if (pressed) return
        pressed = true
        ptt(true)
    }

    /**
     * [voiceStatus] is the link line root A built; [voice] the client's last snapshot (null without a client),
     * [plant] the service's state, [pttCode] its last PTT state, [fault] its last fault (0 for none), [wanted]
     * the net the user last joined (null for none), [listens] the nets root A asks the client to listen to,
     * [devices] the picker's list, led by the selected PTT device [selected] (null for none), and [tonesOn] the
     * stored tone setting.
     */
    fun render(
        voiceStatus: String,
        voice: VoiceState?,
        plant: PlantLink,
        pttCode: Int,
        fault: Int,
        wanted: String?,
        listens: Set<String>,
        selected: String?,
        devices: List<PttDevice>,
        tonesOn: Boolean,
    ) {
        status.setText(voiceStatus)
        pttTones.isChecked = tonesOn
        audio.setText(audioText(plant, fault))
        allowMic.visibility = if (plant == PlantLink.ATTACHED && fault == IVoiceListener.FAULT_MIC_PERMISSION) View.VISIBLE else View.GONE
        talker.setText(
            voice
                ?.talkers
                ?.takeIf { it.isNotEmpty() }
                ?.let { context.getString(R.string.talking, it.joinToString(", ")) }
                .orEmpty(),
        )
        pttState.setText(pttText(pttCode, voice))
        pttButton.isEnabled = plant == PlantLink.ATTACHED
        if (plant != PlantLink.ATTACHED) release()
        netReason.setText(noAccess(voice, wanted)?.let { context.getString(R.string.net_no_access, it) }.orEmpty())
        renderNets(netTree(voice, listens))
        renderDevices(selected, devices)
    }

    // The selected device and its link, then every device but the selected one with its "Use". Rebuilt only when
    // a row changed.
    private fun renderDevices(
        selected: String?,
        devices: List<PttDevice>,
    ) {
        if (shownDevices == selected to devices) return
        shownDevices = selected to devices
        val chosen = devices.firstOrNull { it.address == selected }
        pttDevice.setText(
            chosen?.let {
                context.getString(if (it.connected) R.string.ptt_device_connected else R.string.ptt_device_not_connected, label(it))
            } ?: context.getString(R.string.ptt_device_none),
        )
        pttForget.visibility = if (chosen != null) View.VISIBLE else View.GONE
        pttDevices.removeAllViews()
        for (device in devices) {
            if (device.address == selected) continue
            val line = LinearLayout(context)
            line.orientation = LinearLayout.HORIZONTAL
            line.gravity = Gravity.CENTER_VERTICAL
            val name = TextView(context)
            name.setText(label(device))
            line.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val use = Button(context)
            use.setText(context.getString(R.string.ptt_use))
            use.contentDescription = context.getString(R.string.ptt_use_desc, label(device))
            use.isAllCaps = false
            use.setOnClickListener(
                object : View.OnClickListener {
                    override fun onClick(v: View) = guarded("ptt use") { pickPtt(device.address) }
                },
            )
            line.addView(use)
            pttDevices.addView(line)
        }
    }

    private fun label(device: PttDevice): String =
        context.getString(
            R.string.ptt_device_label,
            device.name?.takeIf { it.isNotBlank() } ?: context.getString(R.string.ptt_device_unnamed),
            redactedAddress(device.address),
        )

    private fun audioText(
        plant: PlantLink,
        fault: Int,
    ): String =
        when (plant) {
            PlantLink.UNBOUND -> {
                context.getString(R.string.audio_unbound)
            }

            PlantLink.UNTRUSTED -> {
                context.getString(R.string.audio_untrusted)
            }

            PlantLink.REFUSED -> {
                context.getString(R.string.audio_refused)
            }

            PlantLink.ATTACHED -> {
                when (fault) {
                    IVoiceListener.FAULT_MIC_PERMISSION -> context.getString(R.string.fault_mic_permission)
                    IVoiceListener.FAULT_NOT_FOREGROUND -> context.getString(R.string.fault_not_foreground)
                    IVoiceListener.FAULT_CAPTURE -> context.getString(R.string.fault_capture)
                    IVoiceListener.FAULT_BLUETOOTH_OFF -> context.getString(R.string.fault_bluetooth_off)
                    else -> ""
                }
            }
        }

    // A denial names its cause when can-talk is false (plan §11.6): no link, the root ("no net"), or no Speak in the
    // joined net. With can-talk true the service denied for its own reason, which the fault line carries.
    private fun pttText(
        code: Int,
        voice: VoiceState?,
    ): String =
        when (code) {
            IVoiceListener.PTT_PERMIT, IVoiceListener.PTT_TALKING -> {
                context.getString(R.string.ptt_talking)
            }

            IVoiceListener.PTT_TIMEOUT_WARNING -> {
                context.getString(R.string.ptt_timeout_warning)
            }

            IVoiceListener.PTT_DENIED -> {
                context.getString(
                    when {
                        voice?.link != Link.SYNCED -> R.string.ptt_denied_not_connected
                        voice.currentPath == null -> R.string.ptt_denied_no_net
                        !voice.canSpeak -> R.string.ptt_denied_no_speak
                        else -> R.string.ptt_denied
                    },
                )
            }

            else -> {
                ""
            }
        }

    // The net the user last joined, while connected but not in it and it is gone or its join is blocked (plan
    // §11.6: denied, full, moved to the root). The core blocks such a path until a flush and keeps the request. A
    // blocked listen shows on its own row ([NetRow.blocked]).
    private fun noAccess(
        voice: VoiceState?,
        wanted: String?,
    ): String? =
        wanted?.takeIf { path ->
            voice?.link == Link.SYNCED && path != voice.currentPath && voice.nets.none { it.path == path && it.enter }
        }

    // The tree: a bold heading per container, then one row per net, indented by depth, with its name (and
    // "listening" while the server reports our listener there, or "No access to <path>" while it blocks one we ask),
    // a join where Enter allows it (disabled in the joined net) and a listen toggle where it is listenable. Rebuilt
    // only when a row changed, or after a toggle, so the toggle shows what root A asks for rather than the tap.
    private fun renderNets(rows: List<NetRow>) {
        if (rows == shownRows) return
        shownRows = rows
        nets.removeAllViews()
        if (rows.isEmpty()) {
            nets.addView(TextView(context).apply { setText(context.getString(R.string.nets_none)) })
            return
        }
        val indent = INDENT_DP * context.resources.displayMetrics.density
        for (row in rows) {
            val line = LinearLayout(context)
            line.orientation = LinearLayout.HORIZONTAL
            line.gravity = Gravity.CENTER_VERTICAL
            val name = TextView(context)
            name.setText(
                when {
                    row.blocked -> context.getString(R.string.net_no_access, row.path)
                    row.heard -> context.getString(R.string.net_listening, row.name)
                    else -> row.name
                },
            )
            name.setPaddingRelative((row.depth * indent).toInt(), 0, 0, 0)
            if (row.depth == 0) {
                name.setTypeface(null, Typeface.BOLD) // a container heading, never a net
                name.isAccessibilityHeading = true
            }
            line.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (row.enter) line.addView(joinButton(row))
            if (row.listenable) line.addView(listenToggle(row))
            nets.addView(line)
        }
    }

    private fun joinButton(row: NetRow): Button {
        val button = Button(context)
        button.setText(context.getString(R.string.net_join))
        button.contentDescription = context.getString(R.string.net_join_desc, row.path) // names the net for TalkBack
        button.isAllCaps = false
        button.isEnabled = !row.joined
        button.setOnClickListener(
            object : View.OnClickListener {
                override fun onClick(v: View) = guarded("join") { join(row.path) }
            },
        )
        return button
    }

    private fun listenToggle(row: NetRow): CheckBox {
        val toggle = CheckBox(context)
        toggle.setText(context.getString(R.string.net_listen))
        toggle.contentDescription = context.getString(R.string.net_listen_desc, row.path)
        toggle.isChecked = row.listened
        toggle.setOnClickListener(
            object : View.OnClickListener {
                override fun onClick(v: View) =
                    guarded("listen") {
                        shownRows = null // the next render shows what root A made of it
                        listen(row.path, toggle.isChecked)
                    }
            },
        )
        return toggle
    }

    /**
     * The PTT is a hold, not a click: the touch listener drives it, and reports the release as a click so that
     * accessibility services see one. An accessibility click alone cannot hold the button, so it transmits nothing.
     */
    private class PttButton(
        context: Context,
    ) : Button(context) {
        override fun performClick(): Boolean = super.performClick()
    }

    private companion object {
        const val PTT_MIN_HEIGHT_DP = 96
        const val INDENT_DP = 16
    }
}
