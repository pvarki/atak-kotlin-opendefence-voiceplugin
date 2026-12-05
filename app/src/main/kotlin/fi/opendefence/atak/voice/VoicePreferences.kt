package fi.opendefence.atak.voice

import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.os.Handler
import android.os.Looper
import android.widget.SeekBar
import com.atakmap.android.preference.PluginPreferenceFragment
import com.atakmap.android.util.PdfHelper
import com.atakmap.coremap.filesystem.FileSystemUtils
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant
import fi.opendefence.atak.voice.audio.ipc.redactMac
import java.lang.ref.WeakReference

/** The settings as the plugin holds them now, for its pages in Tool Preferences; the pane renders the same values. */
internal data class SettingsView(
    val voiceOn: Boolean,
    val powerSaving: Boolean,
    val server: String,
    val serverChoosable: Boolean,
    val tones: Boolean,
    val volumeKeyPtt: Boolean,
    val headsetPtt: Boolean,
    val vox: VoxUi,
    val voxSensitivity: Int,
    val selected: String?,
    val devices: List<PttDevice>,
    val fault: Int,
)

/**
 * The plugin's own setters, the ones the pane's Settings call, so a change in Tool Preferences acts at once as the
 * pane's does: Voice on binds or lets the service go, VOX and Headset PTT ask for the Bluetooth grant, and so on.
 * Main thread.
 */
internal interface VoiceSettings {
    fun view(): SettingsView

    fun voiceOn(on: Boolean)

    fun powerSaving(on: Boolean)

    fun tones(on: Boolean)

    fun volumeKeyPtt(on: Boolean)

    fun headsetPtt(on: Boolean)

    fun vox(on: Boolean)

    fun voxSensitivity(position: Int)

    /** True when a scan started. */
    fun scanPtt(): Boolean

    fun pickPtt(address: String?)

    /** Asks which TAK server's voice to use, in [window]. */
    fun chooseServer(window: Context)
}

/** A PTT device as the picker names it: its advertised name, or Unnamed, and its redacted address. */
internal fun deviceLabel(
    context: Context,
    device: PttDevice,
): String =
    context.getString(
        R.string.ptt_device_label,
        device.name?.takeIf { it.isNotBlank() } ?: context.getString(R.string.ptt_device_unnamed),
        redactMac(device.address),
    )

/** The selected PTT device and its link, or none, as the pane's Devices tab shows it. */
internal fun deviceLine(
    context: Context,
    view: SettingsView,
): String {
    val chosen = view.devices.firstOrNull { it.address == view.selected } ?: return context.getString(R.string.ptt_device_none)
    val line = if (chosen.connected) R.string.ptt_device_connected else R.string.ptt_device_not_connected
    return context.getString(line, deviceLabel(context, chosen))
}

/**
 * OD Voice's pages in ATAK's Settings > Tool Preferences, beside the pane's own Settings, which stay as they are. Each
 * row shows the plugin's value ([VoiceSettings.view]) and each change goes through the plugin's setter, never into a
 * preferences file of its own: the page's PreferenceManager would write under the plugin's package, which ATAK's
 * process cannot create, so every row is not persistent. The plugin calls [changed] whenever it renders, so an open
 * page follows the pane, the service and Clear content. Android recreates a fragment through its no-argument
 * constructor, so the plugin's context and setters are set in [attach] and held here; the context weakly, as the
 * plugin keeps it alive while it is loaded. Without the setters (the plugin stopped) the rows do nothing.
 * The PTT device picker sits on a page of its own, which ATAK's showScreen opens: a nested PreferenceScreen would open
 * a dialog from the plugin's context, which has no window.
 */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION") // ATAK's Tool Preferences host android.preference fragments
abstract class VoicePreferencePage(
    xml: Int,
) : PluginPreferenceFragment(context(), xml) {
    override fun onResume() {
        super.onResume()
        open = WeakReference(this)
        bindRows()
        refresh()
    }

    override fun onPause() {
        if (open.get() === this) open = WeakReference(null)
        super.onPause()
    }

    /** Sets the rows' listeners, once per resume. */
    internal abstract fun bindRows()

    /** Shows [view] on the rows. */
    internal abstract fun show(
        c: Context,
        view: SettingsView,
    )

    internal fun refresh() {
        val view = settings?.view() ?: return
        guarded("preferences") { show(context(), view) }
    }

    internal fun onClick(
        key: String,
        action: () -> Unit,
    ) {
        findPreference(key)?.onPreferenceClickListener =
            object : android.preference.Preference.OnPreferenceClickListener {
                override fun onPreferenceClick(row: android.preference.Preference): Boolean {
                    guarded("preferences $key") { action() }
                    return true
                }
            }
    }

    /** A check box that calls [change], then shows the plugin's value: the box never sets itself. */
    internal fun onBox(
        key: String,
        change: (VoiceSettings, Boolean) -> Unit,
    ) {
        findPreference(key)?.onPreferenceChangeListener =
            object : android.preference.Preference.OnPreferenceChangeListener {
                override fun onPreferenceChange(
                    row: android.preference.Preference,
                    newValue: Any?,
                ): Boolean {
                    val on = newValue as? Boolean ?: return false
                    guarded("preferences $key") { settings?.let { change(it, on) } }
                    refresh()
                    return false
                }
            }
    }

    internal fun check(
        key: String,
        on: Boolean,
    ) {
        (findPreference(key) as? android.preference.CheckBoxPreference)?.isChecked = on
    }

    internal fun summary(
        key: String,
        text: String,
    ) {
        findPreference(key)?.summary = text
    }

    companion object {
        const val KEY = "fi.opendefence.atak.voice.preferences"

        private var plugin = WeakReference<Context>(null)
        private var settings: VoiceSettings? = null
        private var open = WeakReference<VoicePreferencePage>(null)

        /** The plugin started: its context and its setters. Main thread. */
        internal fun attach(
            context: Context,
            host: VoiceSettings,
        ) {
            plugin = WeakReference(context)
            settings = host
            open.get()?.refresh()
        }

        /** The plugin stops: no row reaches the plugin any more. Main thread. */
        internal fun detach() {
            settings = null
        }

        /** The plugin rendered: the open page shows its values again. Main thread. */
        internal fun changed() {
            open.get()?.refresh()
        }

        internal fun host(): VoiceSettings? = settings

        internal fun context(): Context = checkNotNull(plugin.get()) { "OD Voice is not loaded" }
    }
}

/**
 * The main page, which ATAK's Tool Preferences lists: Connection, PTT device, Transmit, Voice activation and Help, the
 * pane's settings under the pane's own texts. Connection holds the TAK server for voice, whose row opens the plugin's
 * server question in this page's window ([VoiceSettings.chooseServer]) while two or more Deploy App servers are
 * connected, then Voice on and power saving. VOX's sensitivity opens a dialog with the pane's slider and its
 * Default.
 */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION") // as VoicePreferencePage
class VoicePreferences : VoicePreferencePage(R.xml.odvoice_preferences) {
    override fun getSubTitle(): String {
        val c = context()
        return getSubTitle(c.getString(R.string.prefs_parent), c.getString(R.string.prefs_title))
    }

    override fun bindRows() {
        onClick(SERVER) { activity?.let { host()?.chooseServer(it) } }
        onBox(VOICE_ON) { s, on -> s.voiceOn(on) }
        onBox(POWER_SAVING) { s, on -> s.powerSaving(on) }
        onBox(TONES) { s, on -> s.tones(on) }
        onBox(VOLUME_KEY_PTT) { s, on -> s.volumeKeyPtt(on) }
        onBox(HEADSET_PTT) { s, on -> s.headsetPtt(on) }
        onBox(VOX) { s, on -> s.vox(on) }
        onClick(PTT_DEVICE) { showScreen(PttDevicePreferences()) }
        onClick(VOX_SENSITIVITY) { pickSensitivity() }
        bindManual()
    }

    override fun show(
        c: Context,
        view: SettingsView,
    ) {
        summary(SERVER, view.server)
        findPreference(SERVER)?.isEnabled = view.serverChoosable
        check(VOICE_ON, view.voiceOn)
        check(POWER_SAVING, view.powerSaving)
        check(TONES, view.tones)
        check(VOLUME_KEY_PTT, view.volumeKeyPtt)
        check(HEADSET_PTT, view.headsetPtt)
        check(VOX, voxChecked(view.vox))
        summary(PTT_DEVICE, deviceLine(c, view))
        summary(
            VOX_SENSITIVITY,
            c.getString(
                R.string.prefs_vox_sensitivity_summary,
                view.voxSensitivity,
                IVoicePlant.VOX_SENSITIVITY_MAX,
                IVoicePlant.VOX_SENSITIVITY_DEFAULT,
            ),
        )
    }

    // The pane's slider, from Less to More, in a dialog in the settings page's own window. OK stores the position,
    // Default the default one; Cancel leaves the stored one.
    private fun pickSensitivity() {
        val window = activity ?: return
        val stored = host()?.view()?.voxSensitivity ?: return
        val c = context()
        val bar =
            SeekBar(window).apply {
                max = IVoicePlant.VOX_SENSITIVITY_MAX
                progress = stored
                val pad = (DIALOG_PAD_DP * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
            }

        fun set(position: () -> Int) =
            object : DialogInterface.OnClickListener {
                override fun onClick(
                    d: DialogInterface,
                    which: Int,
                ) = guarded("vox sensitivity") {
                    host()?.voxSensitivity(position())
                    refresh()
                }
            }
        AlertDialog
            .Builder(window)
            .setTitle(c.getString(R.string.vox_sensitivity))
            .setMessage(c.getString(R.string.prefs_vox_sensitivity_hint))
            .setView(bar)
            .setNegativeButton(c.getString(R.string.prefs_cancel), null)
            .setNeutralButton(c.getString(R.string.vox_default), set { IVoicePlant.VOX_SENSITIVITY_DEFAULT })
            .setPositiveButton(c.getString(R.string.prefs_ok), set { bar.progress })
            .show()
    }

    /**
     * The user manual row, as OD Navigation's: ATAK's PdfHelper copies the PDF from the plugin's assets under ATAK's
     * tools folder and opens it in the device's PDF viewer. Only TPP builds carry the PDF, so elsewhere the row says it
     * is not in this build.
     */
    private fun bindManual() {
        val row = findPreference(MANUAL) ?: return
        val c = context()
        if (c.assets.list("")?.contains(MANUAL_ASSET) != true) {
            row.summary = c.getString(R.string.prefs_manual_missing)
            row.isEnabled = false
            return
        }
        onClick(MANUAL) {
            val window = activity ?: return@onClick
            PdfHelper.extractAndShow(c, window, MANUAL_ASSET, FileSystemUtils.getItem(MANUAL_FILE).path, true)
        }
    }

    private companion object {
        const val SERVER = "odvoice_server"
        const val VOICE_ON = "odvoice_voice_on"
        const val POWER_SAVING = "odvoice_power_saving"
        const val PTT_DEVICE = "odvoice_ptt_device"
        const val TONES = "odvoice_ptt_tones"
        const val VOLUME_KEY_PTT = "odvoice_volume_key_ptt"
        const val HEADSET_PTT = "odvoice_headset_ptt"
        const val VOX = "odvoice_vox"
        const val VOX_SENSITIVITY = "odvoice_vox_sensitivity"
        const val MANUAL = "odvoice_user_manual"
        const val MANUAL_ASSET = "usermanual.pdf"
        const val MANUAL_FILE = "tools/odvoice/usermanual.pdf"
        const val DIALOG_PAD_DP = 24
    }
}

/**
 * Tool Preferences > OD Voice > PTT device: the pane's Devices tab. The selected device and its link, "Forget the PTT
 * device", "Scan for PTT devices" with the scan's state, and each device the scan found, which a tap selects. The
 * service stops a scan after PTT_SCAN_MS; the page counts the same time, as the pane does.
 */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION") // as VoicePreferencePage
class PttDevicePreferences : VoicePreferencePage(R.xml.odvoice_ptt_devices) {
    private val main = Handler(Looper.getMainLooper())
    private var scanning = false
    private var scanned = false
    private var shown: Pair<String?, List<PttDevice>>? = null

    private val scanEnded =
        guardedTask("scan end") {
            scanning = false
            scanned = true
            refresh()
        }

    override fun getSubTitle(): String {
        val c = context()
        return getSubTitle(c.getString(R.string.prefs_title), c.getString(R.string.ptt_devices))
    }

    override fun onPause() {
        main.removeCallbacks(scanEnded)
        scanning = false
        shown = null
        super.onPause()
    }

    override fun bindRows() {
        onClick(FORGET) { host()?.pickPtt(null) }
        onClick(SCAN) {
            if (host()?.scanPtt() == true) {
                scanning = true
                main.removeCallbacks(scanEnded)
                main.postDelayed(scanEnded, IVoicePlant.PTT_SCAN_MS.toLong())
            }
            refresh()
        }
    }

    override fun show(
        c: Context,
        view: SettingsView,
    ) {
        summary(SELECTED, deviceLine(c, view))
        findPreference(FORGET)?.isEnabled = view.selected != null
        if (!view.voiceOn && scanning) {
            // Voice off stopped the service's scan: so ends the page's.
            main.removeCallbacks(scanEnded)
            scanning = false
        }
        findPreference(SCAN)?.isEnabled = view.voiceOn
        val found = view.devices.count { it.address != view.selected }
        val status =
            when (scanStatusOf(view.fault, scanning, scanned, found, view.voiceOn)) {
                ScanStatus.VOICE_OFF -> R.string.status_voice_off
                ScanStatus.BLUETOOTH_OFF -> R.string.fault_bluetooth_off
                ScanStatus.SCANNING -> R.string.scan_running
                ScanStatus.NONE_FOUND -> R.string.scan_none
                null -> R.string.prefs_scan_summary
            }
        summary(SCAN, c.getString(status))
        showFound(c, view)
    }

    // Every device but the selected one, each a row whose tap selects it. Rebuilt only when a row changed.
    private fun showFound(
        c: Context,
        view: SettingsView,
    ) {
        if (shown == view.selected to view.devices) return
        shown = view.selected to view.devices
        val list = findPreference(FOUND) as? android.preference.PreferenceCategory ?: return
        list.removeAll()
        for (device in view.devices) {
            if (device.address == view.selected) continue
            list.addPreference(
                android.preference.Preference(list.context).apply {
                    isPersistent = false
                    title = deviceLabel(c, device)
                    summary = c.getString(R.string.prefs_ptt_use)
                    onPreferenceClickListener =
                        object : android.preference.Preference.OnPreferenceClickListener {
                            override fun onPreferenceClick(row: android.preference.Preference): Boolean {
                                guarded("ptt use") { host()?.pickPtt(device.address) }
                                return true
                            }
                        }
                },
            )
        }
    }

    private companion object {
        const val SELECTED = "odvoice_ptt_selected"
        const val FORGET = "odvoice_ptt_forget"
        const val SCAN = "odvoice_ptt_scan"
        const val FOUND = "odvoice_ptt_found"
    }
}
