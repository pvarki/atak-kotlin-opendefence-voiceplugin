// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/ui/XvDropDownReceiver.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.isVisible
import com.atak.plugins.impl.PluginLayoutInflater
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.VoiceState
import fi.opendefence.atak.voice.core.identity.Username

/**
 * The plugin's pane (plan §7 S9 commit 6, S10 commit 4, S11 commit 3, §11.6), laid out after TAK-XVoice's main view
 * and its pages (pane.xml), one page at a time:
 * - Main: beside the title, the connection line and its status dot ([dotOf]); under the header, the problem strip
 *   (the link's hint, and the service's faults, with "Allow microphone" on FAULT_MIC_PERMISSION), pinned so it always
 *   shows; then the page's one scroll, which holds the PTT card: the net the session is in (a tap opens
 *   Nets), one line for the user's net lost, or a join refused or on its way ([joinOf]), or else who talks in that
 *   net ([talkersOf]), the member count (a tap opens Members) and the PTT, whose face says whether a press can go
 *   out and what the burst is doing ([pttFaceOf], with a haptic tick when it goes on the air, nears the cap or is
 *   denied); below the card, VOX's line ([voxLineOf]) and the nets we listen to, each with who talks there.
 * - Nets: a heading per container, then each net with a join where Enter allows it, the net the server put the
 *   session in too, and a listen toggle where it is listenable ([netTree]); a join returns to Main. Above the list,
 *   the joined net with its Leave ([leave]), which ends the join and stays on Nets, where the row then offers Undo for
 *   five seconds: a join of the net left. Without a joined net the row says "No net", so the list never moves. [listen] reports a toggle; root A keeps the toggles in memory.
 * - Members: who is in the session's net, by callsign.
 * - Settings: Devices holds the PTT device picker (the selected device and its link, "Scan for PTT devices"
 *   ([scanPtt], true when a scan started, with a line that says it runs, found nothing, or Bluetooth is off
 *   ([scanStatusOf])), each device found with a "Use" ([pickPtt] with its address), and "Forget the PTT device"
 *   ([pickPtt] with null)); TX/RX holds the "PTT tones" toggle ([tones]), the "Volume-up PTT" switch
 *   ([volumeKeyPtt]), off by default, with a hint that volume up then talks in ATAK, other apps and locked, the
 *   "Headset PTT" switch ([headsetPtt]), off by default, with a hint that a Bluetooth headset's talk button then
 *   talks, and VOX's switch
 *   ([vox]), off until the user turns it on there (D2), with a hint that says what VOX does and costs (D4, P21), and
 *   VOX's sensitivity, a slider from Less to More with a Default that restores the default position
 *   ([voxSensitivity], when the thumb is released or a key or TalkBack moves it); Server holds the TAK server for
 *   voice in use with its Change ([chooseServer]), enabled while two or more Deploy App servers are connected, then
 *   "Voice on" ([voiceSwitch]), which XVoice's Server tab had as Connect and Disconnect, and "Enable
 *   power-saving mode" ([powerSaving]).
 *
 * A net the user joined or asked to listen to that the server blocks shows as "No access to <path>", and the user's
 * net the server took the session out of, or that went away, as "No longer in <path>" until the user joins a net.
 * The pane opens on Main every time ([home]).
 *
 * Main thread only. Every text goes through TextView.setText(String): plain text, never HTML (P7). Server text
 * arrives cleaned by the core; device names come from the devices' own advertising and addresses show redacted.
 * [ptt] gets true on the press and false on the release, once each. Only lifting the finger releases it: the PTT sits
 * in Main's scroll (the owner's choice: a swipe that starts on the PTT presses it rather than scrolls), and on the
 * press it asks every ancestor, the scroll and ATAK's pane container too, not to take the gesture over, so a hold
 * that drifts never scrolls.
 * A pane that closes or hides during a press releases it ([release]), and so does leaving Main.
 */
internal class VoicePane(
    private val context: Context,
    private val join: (path: String) -> Unit,
    private val leave: () -> Unit,
    private val listen: (path: String, on: Boolean) -> Unit,
    private val ptt: (down: Boolean) -> Unit,
    askPermission: () -> Unit,
    private val pickPtt: (address: String?) -> Unit,
    scanPtt: () -> Boolean,
    tones: (on: Boolean) -> Unit,
    voiceSwitch: (on: Boolean) -> Unit,
    powerSaving: (on: Boolean) -> Unit,
    vox: (on: Boolean) -> Unit,
    voxSensitivity: (position: Int) -> Unit,
    volumeKeyPtt: (on: Boolean) -> Unit,
    headsetPtt: (on: Boolean) -> Unit,
    chooseServer: () -> Unit,
) {
    val view: View = PluginLayoutInflater.inflate(context, R.layout.pane, null)
    private val pages: Map<Page, View> =
        mapOf(
            Page.MAIN to view.findViewById(R.id.page_main),
            Page.NETS to view.findViewById(R.id.page_nets),
            Page.MEMBERS to view.findViewById(R.id.page_members),
            Page.SETTINGS to view.findViewById(R.id.page_settings),
        )
    private val statusDot: View = view.findViewById(R.id.status_dot)
    private val status: TextView = view.findViewById(R.id.status_text)
    private val faultRow: View = view.findViewById(R.id.fault_row)
    private val faultText: TextView = view.findViewById(R.id.fault_text)
    private val allowMic: Button = view.findViewById(R.id.allow_microphone)
    private val netHeader: View = view.findViewById(R.id.net_header)
    private val netName: TextView = view.findViewById(R.id.net_name)
    private val cardLine: TextView = view.findViewById(R.id.card_line)
    private val members: Button = view.findViewById(R.id.members)
    private val pttButton = PttButton(context)
    private val listening: TextView = view.findViewById(R.id.listening)
    private val nets: LinearLayout = view.findViewById(R.id.nets)
    private val currentRow: LinearLayout = view.findViewById(R.id.net_current_row)
    private val currentLabel = text(R.style.OdDim, "")
    private val currentNet = text(R.style.OdText, "").apply { typeface = Typeface.MONOSPACE }
    private val leaveButton: Button = view.findViewById(R.id.net_leave)
    private val membersTitle: TextView = view.findViewById(R.id.members_title)
    private val membersList: LinearLayout = view.findViewById(R.id.members_list)
    private val tabs: Map<Tab, Pair<Button, View>> =
        mapOf(
            Tab.DEVICES to (view.findViewById<Button>(R.id.tab_devices) to view.findViewById(R.id.section_devices)),
            Tab.TXRX to (view.findViewById<Button>(R.id.tab_txrx) to view.findViewById(R.id.section_txrx)),
            Tab.SERVER to (view.findViewById<Button>(R.id.tab_server) to view.findViewById(R.id.section_server)),
        )
    private val serverLine: TextView = view.findViewById(R.id.server_line)
    private val serverChange: Button = view.findViewById(R.id.server_change)
    private val voiceOnBox: CompoundButton = view.findViewById(R.id.voice_on)
    private val powerSavingBox: CompoundButton = view.findViewById(R.id.power_saving)
    private val pttDevice: TextView = view.findViewById(R.id.ptt_device)
    private val pttForget: Button = view.findViewById(R.id.ptt_forget)
    private val pttDevices: LinearLayout = view.findViewById(R.id.ptt_devices)
    private val scanStatus: TextView = view.findViewById(R.id.scan_status)
    private val pttScan: Button = view.findViewById(R.id.ptt_scan)
    private val pttTones: CompoundButton = view.findViewById(R.id.ptt_tones)
    private val volumeKeyBox: CompoundButton = view.findViewById(R.id.volume_key_ptt)
    private val headsetBox: CompoundButton = view.findViewById(R.id.headset_ptt)
    private val voxBox: CompoundButton = view.findViewById(R.id.vox)
    private val voxStatus: TextView = view.findViewById(R.id.vox_status)
    private val voxSensitivityBar: SeekBar = view.findViewById(R.id.vox_sensitivity)
    private val voxDefault: Button = view.findViewById(R.id.vox_default)
    private var shownRows: List<NetRow>? = null
    private var shownMembers: Pair<String?, List<Pair<String, Boolean>>>? = null
    private var shownDevices: Pair<String?, List<PttDevice>>? = null
    private var pressed = false
    private var deniedWhileHeld = false
    private var lastCode = IVoiceListener.PTT_IDLE
    private var rest = PttFace.NO_AUDIO
    private var lastFault = 0
    private var face: PttFace? = null
    private var scanning = false
    private var scanned = false
    private var found = 0
    private var voiceShownOn = true
    private var shownSensitivity = -1 // the stored position the slider last showed
    private var joinedNet: String? = null // the net the user joined and is in, as the rows last showed
    private var leftNet: String? = null // the net a Leave just left, offered back by Undo until UNDO_MS passes
    private val folds = HashMap<String, Boolean>() // the user's last tap on each foldable heading: true for open

    // Undo is offered for UNDO_MS after a Leave.
    private val undoEnded =
        object : Runnable {
            override fun run() =
                guarded("undo end") {
                    leftNet = null
                    showCurrent()
                }
        }

    // The service stops a scan after PTT_SCAN_MS; the pane counts the same time.
    private val scanEnded =
        object : Runnable {
            override fun run() =
                guarded("scan end") {
                    scanning = false
                    scanned = true
                    renderScan()
                }
        }

    init {
        pttButton.textSize = PTT_TEXT_SP
        pttButton.setTypeface(null, Typeface.BOLD)
        showPtt()
        view.findViewById<FrameLayout>(R.id.ptt_slot).addView(
            pttButton,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        view.findViewById<View>(R.id.settings).onClick("settings") { show(Page.SETTINGS) }
        netHeader.onClick("nets") { show(Page.NETS) }
        members.onClick("members") { show(Page.MEMBERS) }
        for (back in listOf(R.id.nets_back, R.id.members_back, R.id.settings_back)) {
            view.findViewById<View>(back).onClick("back") { show(Page.MAIN) }
        }
        val names = LinearLayout(context)
        names.orientation = LinearLayout.VERTICAL
        names.addView(currentLabel)
        names.addView(currentNet)
        currentRow.addView(names, 0, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        showCurrent()
        allowMic.onClick("allow microphone") { askPermission() }
        leaveButton.onClick("leave") { leaveOrUndo() }
        for ((tab, controls) in tabs) controls.first.onClick("tab") { showTab(tab) }
        serverChange.onClick("server") { chooseServer() }
        voiceOnBox.onClick("voice on") { voiceSwitch(voiceOnBox.isChecked) }
        powerSavingBox.onClick("power saving") { powerSaving(powerSavingBox.isChecked) }
        pttScan.onClick("ptt scan") {
            if (scanPtt()) {
                scanning = true
                view.removeCallbacks(scanEnded)
                view.postDelayed(scanEnded, IVoicePlant.PTT_SCAN_MS.toLong())
                renderScan()
            }
        }
        pttForget.onClick("ptt forget") { pickPtt(null) }
        pttTones.onClick("ptt tones") { tones(pttTones.isChecked) }
        volumeKeyBox.onClick("volume key ptt") { volumeKeyPtt(volumeKeyBox.isChecked) }
        headsetBox.onClick("headset ptt") { headsetPtt(headsetBox.isChecked) }
        voxBox.onClick("vox") { vox(voxBox.isChecked) }
        voxSensitivityBar.max = IVoicePlant.VOX_SENSITIVITY_MAX
        voxSensitivityBar.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                private var touched = false

                override fun onProgressChanged(
                    bar: SeekBar,
                    progress: Int,
                    fromUser: Boolean,
                ) {
                    // A key or TalkBack moves the thumb with no touch to release: each step goes at once.
                    if (fromUser && !touched) guarded("vox sensitivity") { voxSensitivity(progress) }
                }

                override fun onStartTrackingTouch(bar: SeekBar) {
                    touched = true
                }

                override fun onStopTrackingTouch(bar: SeekBar) {
                    touched = false
                    guarded("vox sensitivity") { voxSensitivity(bar.progress) }
                }
            },
        )
        voxDefault.onClick("vox default") { voxSensitivity(IVoicePlant.VOX_SENSITIVITY_DEFAULT) }
        pttButton.setOnTouchListener(
            object : View.OnTouchListener {
                override fun onTouch(
                    v: View,
                    event: MotionEvent,
                ): Boolean {
                    guarded("ptt") {
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                timePress("screen", event.eventTime)
                                v.parent?.requestDisallowInterceptTouchEvent(true) // a drift is no scroll
                                v.isPressed = true // the listener takes every event, so the button sets none itself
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
        showTab(Tab.DEVICES)
    }

    /** Ends a press in progress: the pane closed or hid, Main was left, or the plugin stops. */
    fun release() {
        pttButton.isPressed = false
        if (!pressed) return
        pressed = false
        deniedWhileHeld = false
        ptt(false)
        showPtt()
    }

    private fun press() {
        if (pressed) return
        pressed = true
        ptt(true)
        showPtt()
    }

    // The PTT's face from the last rendered state and the hold; a new face sets the label, the look and the tick.
    private fun showPtt() {
        if (pressed && lastCode == IVoiceListener.PTT_DENIED) deniedWhileHeld = true
        val next = pttFaceOf(lastCode, rest, pressed, deniedWhileHeld)
        val previous = face
        if (next == previous) return
        face = next
        pttButton.setText(context.getString(next.label))
        pttButton.setBackgroundResource(next.background)
        pttButton.setTextColor(context.getColorStateList(if (next.darkText) R.color.on_accent else R.color.text_states))
        val denial = setOf(PttFace.DENIED, PttFace.RELEASE)
        val tick =
            when {
                next == PttFace.TRANSMITTING -> HapticFeedbackConstants.CONFIRM
                next == PttFace.TIME_LIMIT -> HapticFeedbackConstants.LONG_PRESS
                next in denial && previous !in denial -> HapticFeedbackConstants.REJECT
                else -> null
            }
        if (previous != null && tick != null) pttButton.performHapticFeedback(tick)
    }

    /**
     * [voiceStatus] is the link line root A built; [voiceHint] what the problem strip under the header says about
     * it, or empty; [voice] the client's last snapshot (null without a client),
     * [plant] the service's state, [pttCode] its last PTT state, [fault] its last fault (0 for none), [wanted]
     * the net the user joined on this TAK server (null for none), [listens] the nets root A asks the client to listen to,
     * [devices] the picker's list, led by the selected PTT device [selected] (null for none), [tonesOn] the
     * stored tone setting, [voiceOn] false while the user keeps voice off, [powerSavingOn] the stored power
     * saving, [vox] VOX's switch and state, [voxSensitivity] its stored sensitivity, [volumeKeyOn] the stored
     * Volume-up PTT, [headsetOn] the stored Headset PTT, [server] the TAK server line, and [serverChoosable]
     * whether its Change is enabled.
     */
    fun render(
        voiceStatus: String,
        voiceHint: String,
        voice: VoiceState?,
        plant: PlantLink,
        pttCode: Int,
        fault: Int,
        wanted: String?,
        listens: Set<String>,
        selected: String?,
        devices: List<PttDevice>,
        tonesOn: Boolean,
        voiceOn: Boolean,
        powerSavingOn: Boolean,
        vox: VoxUi,
        voxSensitivity: Int,
        volumeKeyOn: Boolean,
        headsetOn: Boolean,
        server: String,
        serverChoosable: Boolean,
    ) {
        statusDot.backgroundTintList = ColorStateList.valueOf(context.getColor(colorOf(dotOf(voice, plant))))
        status.setText(voiceStatus)
        val audio = if (voiceOn) audioText(plant, fault) else "" // voice off unbinds the service on purpose
        val problem = listOf(voiceHint, audio).filter { it.isNotEmpty() }.joinToString("\n")
        faultText.setText(problem)
        faultRow.isVisible = problem.isNotEmpty()
        allowMic.isVisible = plant == PlantLink.ATTACHED && fault == IVoiceListener.FAULT_MIC_PERMISSION
        val net =
            if (voice?.link != Link.SYNCED) {
                context.getString(R.string.net_offline)
            } else {
                voice.currentPath ?: context.getString(R.string.net_none)
            }
        netName.setText(net)
        netHeader.contentDescription = context.getString(R.string.net_pick_desc, net)
        val talk = talkersOf(voice)
        renderCardLine(joinOf(voice, wanted), voice?.lostNet ?: wanted ?: voice?.currentPath, talk.here)
        val inNet = membersOf(voice)
        members.setText(context.getString(R.string.members_count, inNet.size))
        members.contentDescription = context.getString(R.string.members_desc, inNet.size)
        lastCode = pttCode
        rest = restingFaceOf(plant, voice, fault, voiceOn)
        lastFault = fault
        pttButton.isEnabled = plant == PlantLink.ATTACHED
        if (plant != PlantLink.ATTACHED) release()
        showPtt()
        val heard =
            listenedOf(voice).map { path ->
                val there = talk.listened[path].orEmpty()
                if (there.isEmpty()) path else context.getString(R.string.listened_talking, path, callsigns(there))
            }
        listening.setText(if (heard.isEmpty()) "" else context.getString(R.string.listening, heard.joinToString(", ")))
        listening.isVisible = heard.isNotEmpty()
        val voxLine = voxLineOf(voiceOn, plant, vox)
        val voxText = voxLine?.let { context.getString(voxTextOf(it)) }.orEmpty()
        voxStatus.setText(voxText)
        voxStatus.isVisible = voxText.isNotEmpty()
        renderNets(netTree(voice, listens))
        renderMembers(voice?.currentPath, inNet.map { it to (it in talk.here) })
        renderDevices(selected, devices)
        found = devices.count { it.address != selected }
        if (!voiceOn && scanning) {
            // Voice off stopped the service's scan: so ends the pane's.
            view.removeCallbacks(scanEnded)
            scanning = false
        }
        voiceShownOn = voiceOn
        pttScan.isEnabled = voiceOn
        renderScan()
        pttTones.isChecked = tonesOn
        volumeKeyBox.isChecked = volumeKeyOn
        headsetBox.isChecked = headsetOn
        serverLine.setText(server)
        serverChange.isEnabled = serverChoosable
        voiceOnBox.isChecked = voiceOn
        powerSavingBox.isChecked = powerSavingOn
        voxBox.isChecked = voxChecked(vox)
        // Only a change of the stored position moves the thumb: a render mid-drag leaves it under the finger.
        if (voxSensitivity != shownSensitivity) {
            shownSensitivity = voxSensitivity
            voxSensitivityBar.progress = voxSensitivity
        }
        voxDefault.isEnabled = voxDefaultEnabled(voxSensitivity)
    }

    private fun voxTextOf(line: VoxLine): Int =
        when (line) {
            VoxLine.NO_HEADSET -> R.string.vox_no_headset
            VoxLine.ARMED -> R.string.vox_armed
            VoxLine.OPEN -> R.string.vox_open
            VoxLine.PAUSED_HEADSET -> R.string.vox_paused_headset
            VoxLine.PAUSED_MIC -> R.string.vox_paused_mic
            VoxLine.PAUSED_USER -> R.string.vox_paused_user
            VoxLine.WAITING_NET -> R.string.vox_waiting_net
            VoxLine.NOT_ARMED -> R.string.vox_not_armed
        }

    private fun renderScan() {
        val status = scanStatusOf(lastFault, scanning, scanned, found, voiceShownOn)
        scanStatus.isVisible = status != null
        val (text, color) =
            when (status) {
                ScanStatus.VOICE_OFF -> R.string.status_voice_off to R.color.muted
                ScanStatus.BLUETOOTH_OFF -> R.string.fault_bluetooth_off to R.color.danger
                ScanStatus.SCANNING -> R.string.scan_running to R.color.muted
                ScanStatus.NONE_FOUND -> R.string.scan_none to R.color.muted
                null -> return
            }
        scanStatus.setText(context.getString(text))
        scanStatus.setTextColor(context.getColor(color))
    }

    /** The TAK server changed: the Undo on offer, a join of the net just left, goes. */
    fun endUndo() {
        view.removeCallbacks(undoEnded)
        undoEnded.run()
    }

    /** Back to Main, which ends a press: the pane opens there every time, as XVoice's does. */
    fun home() = show(Page.MAIN)

    // The card's one line: the user's net lost, or a join refused or on its way, each naming [net]; else who talks in
    // the session's net; else that the session is in [net] without the user's join, so talk is off; else nothing.
    private fun renderCardLine(
        join: Join?,
        net: String?,
        here: List<String>,
    ) {
        val (text, color) =
            when {
                join == Join.LOST -> context.getString(R.string.net_lost, net) to R.color.danger
                join == Join.NO_ACCESS -> context.getString(R.string.net_no_access, net) to R.color.danger
                join == Join.JOINING -> context.getString(R.string.net_joining, net) to R.color.muted
                here.isNotEmpty() -> context.getString(R.string.talking, callsigns(here)) to R.color.accent
                join == Join.NOT_JOINED -> context.getString(R.string.net_not_joined, net) to R.color.warn_button
                else -> "" to R.color.muted
            }
        cardLine.setText(text)
        cardLine.setTextColor(context.getColor(color))
        val talking = (join == null || join == Join.NOT_JOINED) && here.isNotEmpty()
        cardLine.contentDescription = if (talking) context.getString(R.string.talking_desc, callsigns(here)) else null
    }

    private fun callsigns(names: List<String>): String = names.joinToString(", ", transform = Username::callsign)

    // Leave in the joined net's row, which then offers Undo for UNDO_MS; Undo joins the net left again, as a join does.
    private fun leaveOrUndo() {
        view.removeCallbacks(undoEnded)
        val left = leftNet
        if (left != null) {
            leftNet = null
            join(left)
            show(Page.MAIN)
        } else {
            leftNet = joinedNet ?: return
            leave()
            view.postDelayed(undoEnded, UNDO_MS)
        }
        showCurrent()
    }

    // The row above the nets: the net left and its Undo while offered, else the joined net and its Leave, else "No
    // net" and a disabled Leave. It always shows, so the list below never moves under a tap.
    private fun showCurrent() {
        val left = leftNet
        val net = left ?: joinedNet
        currentLabel.setText(context.getString(if (left != null) R.string.net_left else R.string.net_current))
        currentNet.setText(net ?: context.getString(R.string.net_none))
        leaveButton.isEnabled = net != null
        leaveButton.setText(context.getString(if (left != null) R.string.net_undo else R.string.net_leave))
        leaveButton.contentDescription =
            net?.let { context.getString(if (left != null) R.string.net_undo_desc else R.string.net_leave_desc, it) }
        leaveButton.setTextColor(context.getColorStateList(if (left != null) R.color.text_states_accent else R.color.leave_text))
    }

    // Ends any press first: off Main none can be held, so only leaving Main and [home] end one.
    private fun show(page: Page) {
        release()
        pages.forEach { (p, v) -> v.isVisible = p == page }
    }

    private fun showTab(shown: Tab) {
        for ((tab, controls) in tabs) {
            val (button, section) = controls
            val on = tab == shown
            section.isVisible = on
            button.isSelected = on
        }
    }

    // A heading per container, then one row per net, indented by depth, with its name (and "listening" while the
    // server reports our listener there, or "No access to <path>" while it blocks one we ask), a join where Enter
    // allows it ("Joined" and disabled in the joined net) and a listen toggle where it is listenable; the joined net and
    // its Leave sit above the scroll. A foldable heading folds and unfolds its nets on a tap ([foldRows]). Rebuilt only
    // when a row changed, or after a toggle or a fold, so the toggle shows what root A asks for rather than the tap.
    private fun renderNets(rows: List<NetRow>) {
        if (rows == shownRows) return
        shownRows = rows
        joinedNet = rows.firstOrNull { it.joined }?.path
        showCurrent()
        drawNets(rows)
    }

    private fun drawNets(rows: List<NetRow>) {
        nets.removeAllViews()
        if (rows.isEmpty()) {
            nets.addView(text(R.style.OdDim, context.getString(R.string.nets_none)))
            return
        }
        val indent = INDENT_DP * context.resources.displayMetrics.density
        for (row in foldRows(rows, folds)) {
            if (row.depth == 0) {
                nets.addView(if (row.name in FOLDABLE) foldHeading(rows, row.name) else text(R.style.OdSection, row.name))
                continue
            }
            val line = LinearLayout(context)
            line.orientation = LinearLayout.HORIZONTAL
            line.gravity = Gravity.CENTER_VERTICAL
            line.minimumHeight = (ROW_MIN_DP * context.resources.displayMetrics.density).toInt()
            line.background = context.getDrawable(R.drawable.od_row_bg)
            val name =
                text(
                    R.style.OdText,
                    when {
                        row.blocked -> context.getString(R.string.net_no_access, row.path)
                        row.heard -> context.getString(R.string.net_listening, row.name)
                        else -> row.name
                    },
                )
            name.typeface = Typeface.MONOSPACE
            name.maxLines = 2 // similar names stay told apart, and "listening" and blocked paths keep their end
            name.ellipsize = TextUtils.TruncateAt.END
            if (row.blocked) name.setTextColor(context.getColor(R.color.muted))
            name.setPaddingRelative(((row.depth - 1) * indent).toInt(), 0, 0, 0)
            line.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (row.enter) line.addView(joinButton(row), spaced())
            if (row.listenable) line.addView(listenToggle(row), spaced())
            nets.addView(line)
        }
    }

    // A foldable container's heading, drawn as a bar that a tap folds or unfolds: its name, the nets there the user
    // joined or listens to, and an arrow that shows whether its nets show.
    private fun foldHeading(
        rows: List<NetRow>,
        container: String,
    ): View {
        val open = isOpen(rows, container, folds)
        val density = context.resources.displayMetrics.density
        val bar = LinearLayout(context)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.minimumHeight = (ROW_MIN_DP * density).toInt()
        bar.setBackgroundResource(R.drawable.od_row_bg)
        val pad = (ROW_PAD_DP * 1.5f * density).toInt()
        bar.setPadding(pad, 0, pad, 0)
        val name = text(R.style.OdText, container)
        name.setTypeface(null, Typeface.BOLD)
        bar.addView(name)
        val summary = activeIn(rows, container).joinToString(", ") { it.name }
        val active = text(R.style.OdDim, summary)
        active.setPaddingRelative(pad, 0, pad, 0)
        bar.addView(active, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(ImageView(context).apply { setImageResource(if (open) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down) })
        val label = if (summary.isEmpty()) container else "$container, $summary"
        bar.contentDescription = context.getString(if (open) R.string.group_open_desc else R.string.group_folded_desc, label)
        bar.onClick("fold") {
            folds[container] = !open
            drawNets(rows)
        }
        bar.layoutParams =
            LinearLayout
                .LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = (ROW_GAP_DP * density).toInt() }
        return bar
    }

    private fun joinButton(row: NetRow): Button {
        val button = Button(context, null, 0, R.style.OdPill)
        button.setText(context.getString(if (row.joined) R.string.net_joined else R.string.net_join))
        // Names the net for TalkBack, and whether the user is in it.
        button.contentDescription = context.getString(if (row.joined) R.string.net_joined_desc else R.string.net_join_desc, row.path)
        button.isEnabled = !row.joined
        button.onClick("join") {
            view.removeCallbacks(undoEnded) // a join ends the Undo on offer
            leftNet = null
            join(row.path)
            show(Page.MAIN)
        }
        return button
    }

    private fun listenToggle(row: NetRow): CheckBox {
        val toggle = CheckBox(context, null, 0, R.style.OdChip) // a chip, still announced as a checkbox
        toggle.setText(context.getString(R.string.net_listen))
        toggle.contentDescription = context.getString(R.string.net_listen_desc, row.path)
        toggle.isChecked = row.listened
        toggle.onClick("listen") {
            shownRows = null // the next render shows what root A made of it
            listen(row.path, toggle.isChecked)
        }
        return toggle
    }

    // The joined net's members by callsign, a talker marked; rebuilt only when the net or a row changed.
    private fun renderMembers(
        path: String?,
        rows: List<Pair<String, Boolean>>,
    ) {
        if (shownMembers == path to rows) return
        shownMembers = path to rows
        membersTitle.setText(path ?: context.getString(R.string.net_none))
        membersList.removeAllViews()
        if (rows.isEmpty()) {
            membersList.addView(
                text(R.style.OdDim, context.getString(R.string.members_none)).apply {
                    textSize = EMPTY_TEXT_SP
                    val pad = (EMPTY_PAD_DP * context.resources.displayMetrics.density).toInt()
                    setPadding(0, pad, 0, pad)
                },
            )
            return
        }
        for ((name, talking) in rows) {
            val callsign = Username.callsign(name)
            val row = PluginLayoutInflater.inflate(context, R.layout.member_row, null)
            val avatar = row.findViewById<TextView>(R.id.member_avatar)
            avatar.setText(initials(callsign))
            avatar.background =
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(avatarFill(callsign).toInt())
                }
            val line = row.findViewById<TextView>(R.id.member_name)
            line.setText(if (talking) context.getString(R.string.talking, callsign) else callsign)
            if (talking) {
                line.setTextColor(context.getColor(R.color.accent))
                row.contentDescription = context.getString(R.string.talking_desc, callsign)
            }
            row.findViewById<View>(R.id.member_talking).isVisible = talking
            membersList.addView(row)
        }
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
        pttForget.isVisible = chosen != null
        pttDevices.removeAllViews()
        for (device in devices) {
            if (device.address == selected) continue
            val line = LinearLayout(context)
            line.orientation = LinearLayout.HORIZONTAL
            line.gravity = Gravity.CENTER_VERTICAL
            line.minimumHeight = (ROW_MIN_DP * context.resources.displayMetrics.density).toInt()
            line.setBackgroundResource(R.drawable.od_row_bg)
            line.addView(text(R.style.OdText, label(device)), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val use = Button(context, null, 0, R.style.OdTextButton)
            use.setText(context.getString(R.string.ptt_use))
            use.contentDescription = context.getString(R.string.ptt_use_desc, label(device))
            use.onClick("ptt use") { pickPtt(device.address) }
            line.addView(use, spaced())
            pttDevices.addView(line)
        }
    }

    private fun label(device: PttDevice): String = deviceLabel(context, device)

    private fun audioText(
        plant: PlantLink,
        fault: Int,
    ): String =
        when (plant) {
            PlantLink.UNBOUND -> context.getString(R.string.audio_unbound)
            PlantLink.UNTRUSTED -> context.getString(R.string.audio_untrusted)
            PlantLink.REFUSED -> context.getString(R.string.audio_refused)
            PlantLink.ATTACHED -> faultMessage(fault)
        }

    private fun faultMessage(fault: Int): String =
        when (fault) {
            IVoiceListener.FAULT_MIC_PERMISSION -> context.getString(R.string.fault_mic_permission)
            IVoiceListener.FAULT_NOT_FOREGROUND -> context.getString(R.string.fault_not_foreground)
            IVoiceListener.FAULT_CAPTURE -> context.getString(R.string.fault_capture)
            IVoiceListener.FAULT_BLUETOOTH_OFF -> context.getString(R.string.fault_bluetooth_off)
            else -> ""
        }

    private fun text(
        style: Int,
        value: String,
    ): TextView = TextView(context, null, 0, style).apply { setText(value) }

    // A control after another in a row, set apart from it.
    private fun spaced() =
        LinearLayout
            .LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { marginStart = (ROW_GAP_DP * context.resources.displayMetrics.density).toInt() }

    private fun View.onClick(
        what: String,
        block: () -> Unit,
    ) = setOnClickListener(
        object : View.OnClickListener {
            override fun onClick(v: View) = guarded(what, block)
        },
    )

    private enum class Page { MAIN, NETS, MEMBERS, SETTINGS }

    private enum class Tab { DEVICES, TXRX, SERVER }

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
        const val PTT_TEXT_SP = 18f
        const val INDENT_DP = 16
        const val ROW_MIN_DP = 56
        const val EMPTY_TEXT_SP = 15f
        const val EMPTY_PAD_DP = 18
        const val ROW_PAD_DP = 8
        const val ROW_GAP_DP = 8
        const val UNDO_MS = 5_000L
    }
}
