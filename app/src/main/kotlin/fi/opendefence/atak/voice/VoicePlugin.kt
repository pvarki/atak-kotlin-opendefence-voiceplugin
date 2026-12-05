package fi.opendefence.atak.voice

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.ArrayAdapter
import com.atak.plugins.impl.PluginContextProvider
import com.atakmap.android.data.ClearContentRegistry
import com.atakmap.android.maps.MapView
import com.atakmap.android.preference.AtakPreferences
import com.atakmap.android.user.VolumeSwitchManager
import com.atakmap.app.preferences.ToolsPreferenceFragment
import com.atakmap.comms.CommsMapComponent
import com.atakmap.comms.CotServiceRemote
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant
import fi.opendefence.atak.voice.audio.ipc.permissionIntent
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.Refusal
import fi.opendefence.atak.voice.core.VoiceClient
import fi.opendefence.atak.voice.core.VoiceHost
import fi.opendefence.atak.voice.core.VoiceState
import fi.opendefence.atak.voice.devices.HoldKey
import fi.opendefence.atak.voice.devices.SamsungKey
import gov.tak.api.commons.graphics.Bitmap
import gov.tak.api.plugin.IPlugin
import gov.tak.api.plugin.IServiceController
import gov.tak.api.ui.IHostUIService
import gov.tak.api.ui.Pane
import gov.tak.api.ui.PaneBuilder
import gov.tak.api.ui.ToolbarItem
import gov.tak.api.ui.ToolbarItemAdapter
import gov.tak.platform.marshal.MarshalManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/** The one logcat tag of the edges; the core logs under the same name. */
internal const val TAG = "ODVoice"

/**
 * The M2 measurement line of a PTT press (VOICE-ROADMAP M2), logged before the press goes out: [input], the age of
 * its event ([eventTime] on the [now] clock, uptime milliseconds) and the monotonic time, at DEBUG. Only a debug build
 * with `log.tag.ODVoice` at DEBUG logs it, the switch the core's and the voice service's timing lines share.
 */
internal fun timePress(
    input: String,
    eventTime: Long,
    now: Long = SystemClock.uptimeMillis(),
) {
    if (!BuildConfig.DEBUG || !Log.isLoggable(TAG, Log.DEBUG)) return
    Log.d(TAG, "TIMING tx.press in=$input age_ms=${now - eventTime} t=${System.nanoTime()}")
}

/**
 * The plugin's composition root (root A, plan §11.2). ATAK creates it from assets/plugin.xml; whatever onStart
 * registers, onStop unregisters (plan §11.5 f).
 *
 * It binds the voice service by signer ([PlantClient]) and, once the service attached, builds one voice client
 * for the TAK server voice uses on the `odvoice-core` scheduler, and a new one when that server changes (plan §11.5
 * a, g). The client reads the identity inside its dial supplier before every dial, so no field here holds a key or a
 * Dial (J1). Incoming voice goes to the service, the service's frames to the client. The client's canSpeak reaches
 * the service only from `odvoice-core` ([CanTalkMirror]), so the service always ends on the newest value, and the
 * last value goes again after every (re)attach (plan §11.3). Every state also feeds the auto-follow
 * ([ListenFollower], plan §5.4), with the team and role read from ATAK's preferences on start and on every change,
 * and posted to `odvoice-core`, which alone uses them. The pane's listen toggles go there too, and live in memory
 * until the plugin stops. A net the client reports lost (`VoiceState.lostNet`: the server took the session out of it,
 * or it went away) leaves [VoicePrefs] on `odvoice-core`, so no later client joins it unasked (P26).
 *
 * The TAK server ([pickServer]): voice uses a Deploy App TAK server ATAK is connected to, the user's choice while ATAK
 * is connected to it, else the first one connected. With none connected the client goes, and the next change of
 * ATAK's servers dials again. The question which server to use shows by itself only after a new TAK server connection
 * was imported ([VoicePrefs.askFor]), once that server and another Deploy App server are connected, until the user
 * answers it; Settings' Change asks it on request. The user's net is stored with the TAK server it was joined on and
 * joined only there (J3).
 *
 * The PTT device picker: a scan asks the service to look for BLE PTT devices, after asking for the APK's Bluetooth
 * permissions if it lacks one; the user's choice goes to the service ([PlantClient.selectPtt]) and into
 * [VoicePrefs]; the service reports finds and the selected device's link ([PttDevices]). Clear content wipes the
 * choice and the finds, and stops the scan. The selection goes again after every (re)attach, and the stop deselects it.
 *
 * Arming ([PlantClient.arm]): the plugin arms after every attach while ATAK's window has focus, and whenever it
 * gains focus again; an armed service stays armed until the attach ends. [PlantClient] says why only ATAK in front
 * can arm, and when it binds anew instead.
 *
 * Key sources (plan §2.3: root A lists them): on a Samsung model with the Active Key ([SamsungKey]), a [HoldKey] reads
 * ATAK's key events while ATAK is in the foreground and presses INPUT_KEY, and so does volume up while the user's
 * "Volume-up PTT" is on ([VoicePrefs.volumeKeyPtt], VOICE-ROADMAP M10); volume down stays ATAK's. The key listener is
 * on ATAK's MapView only while a key needs it. Turning the setting off, voice off and the stop release a press; the
 * stop also unregisters the listener. ATAK's own volume-key listener, VolumeSwitchManager, which cycles the map layers,
 * is disabled while volume up is a hold key and voice is on, and enabled again otherwise ([atakVolumeSwitch]). The
 * service hears it ([PlantClient.setVolumeKey]) as the setting on and ATAK's window not in front ([volumeKeyOutside]),
 * at each change of either, attach and focus: there, with the phone locked or another app in front, the service's own
 * session takes volume up (M11).
 *
 * ODMain's thumb bar ([OdMainLink]): while ODMain answers in the same ATAK, a Voice button on its thumb bar opens the
 * pane as the toolbar item does; without ODMain nothing visible changes, though the link still listens on ATAK's bus
 * and sends one PING at each start. The link starts last and stops first, each guarded, so a failure there costs only
 * the button. The button's icon is the toolbar item's own identifier, [toolbarId].
 *
 * ATAK's Settings > Tool Preferences > OD Voice ([VoicePreferences]) shows the pane's settings, grouped, and changes
 * them through the same setters ([settings]); every render refreshes an open page. It registers after the service's
 * client and unregisters first, each guarded, so a failure there costs only the page.
 *
 * Debug builds measure (VOICE-ROADMAP M2): the client logs its timing lines, and each press logs its own ([timePress]).
 *
 * The voice link keeps the CPU awake when it says so (D28, VOICE-FIELD-PLAN): a partial wake lock in ATAK's process,
 * under ATAK's WAKE_LOCK and billed to ATAK, timed so it lapses on its own, and released at the stop. The user's
 * "power-saving mode" makes the link ping less often ([VoicePrefs.powerSaving]); switching it redials at once.
 *
 * Fields belong to ATAK's main thread, which runs the start and stop work, the toolbar and pane, and the posted
 * server, network, service and state updates, so disconnect() never runs on the core thread. [client] and
 * [plant] are also read from other threads, so they are volatile. Main sets [canTalk] in the start work, before the
 * core thread exists; from then on only the core thread uses it.
 * ATAK may call onStart and onStop from its PluginScannerThread, so both hand their work to main themselves. The
 * start and stop work catch every Throwable there, as ATAK's loader does around onStart: a plugin that fails to
 * start must not take ATAK down. For the same reason every posted task and every callback runs [guarded].
 */
class VoicePlugin(
    services: IServiceController,
) : IPlugin {
    private val context: Context =
        PhoneLanguage
            .of(requireNotNull(services.getService(PluginContextProvider::class.java)).pluginContext)
            .apply { setTheme(R.style.PluginTheme) }
    private val ui: IHostUIService? = services.getService(IHostUIService::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var pane: Pane? = null
    private var paneView: VoicePane? = null
    private var voiceStatus = ""
    private var voiceHint = "" // what the problem line below the PTT card says about [voiceStatus], or empty
    private var voiceState: VoiceState? = null // the current client's last snapshot
    private var listens: Set<String> = emptySet() // the listens the core asks of the client, for the toggles
    private var audio = PlantLink.UNBOUND
    private var pttState = IVoiceListener.PTT_IDLE
    private var fault = 0 // the service's last fault since the last attach or transmission; 0 for none
    private var voxState = IVoiceListener.VOX_OFF // the service's last word on VOX since the last attach
    private val pttDevices = PttDevices()

    // Built in onStart, torn down in onStop.
    private var scheduler: ScheduledExecutorService? = null
    private var watcher: NetworkAvailabilityWatcher? = null
    private var samsungKey: HoldKey? = null
    private var volumeKey: HoldKey? = null // only while the user's Volume-up PTT is on
    private var keysListening = false // [keys] is on the MapView
    private var volumeSwitchOff = false // ATAK's VolumeSwitchManager disabled by us
    private var inFront = false // ATAK's window has focus, on main
    private var mapView: MapView? = null // ATAK's: its context, its key events and its window focus
    private var odMain: OdMainLink? = null // ODMain's thumb bar

    @Volatile private var plant: PlantClient? = null

    @Volatile private var prefs: VoicePrefs? = null // read by the clear-content listener, on ATAK's thread

    @Volatile private var client: VoiceClient? = null

    @Volatile private var wakeLock: PowerManager.WakeLock? = null // the core thread acquires and releases it
    private var server: TakServer? = null // the one the client was built for
    private var servers: List<AtakServer> = emptyList() // ATAK's configured TAK servers, as last read
    private var pick: Pick? = null // which server voice uses, from [servers] and the stored choice
    private var serverDialog: AlertDialog? = null // android.app.AlertDialog
    private var serverRows: ArrayAdapter<String>? = null // android.widget.ArrayAdapter: the open question's rows
    private var shownOffered: List<AtakServer> = emptyList() // the servers those rows name, in order
    private var attached = false // the service attached since onStart: the client may dial (plan §11.5 a)
    private lateinit var canTalk: CanTalkMirror
    private var follower: ListenFollower<VoiceClient>? = null // main hands it to each core task; only those use it
    private var atakPrefs: AtakPreferences? = null

    private val toolbarId: String = context.packageName // ATAK holds the toolbar item under it; ODMain's bar draws its icon by it

    private val toolbarItem =
        ToolbarItem
            .Builder(
                context.getString(R.string.app_name),
                MarshalManager.marshal(context.getDrawable(R.drawable.ic_plugin), Drawable::class.java, Bitmap::class.java),
            ).setIdentifier(toolbarId) // stable, so ATAK keeps the user's toolbar layout
            .setListener(
                // An object, not a SAM lambda: lambdas break in release builds.
                object : ToolbarItemAdapter() {
                    override fun onClick(item: ToolbarItem) = guarded("pane") { showPane() }
                },
            ).build()

    // Tool Preferences' page: the pane's setters, and the values the pane renders.
    private val settings =
        object : VoiceSettings {
            override fun view() =
                SettingsView(
                    voiceOn = prefs?.voiceOff != true,
                    powerSaving = prefs?.powerSaving == true,
                    server = serverLine(),
                    serverChoosable = serverChoosable(servers),
                    tones = prefs?.tones == true,
                    volumeKeyPtt = prefs?.volumeKeyPtt == true,
                    headsetPtt = prefs?.headsetPtt == true,
                    vox = VoxUi(voxWanted(), voxState),
                    voxSensitivity = this@VoicePlugin.voxSensitivity(),
                    selected = prefs?.pttAddress,
                    devices = pttDevices.rows(prefs?.pttAddress),
                    fault = fault,
                )

            override fun voiceOn(on: Boolean) = voiceSwitch(on)

            override fun powerSaving(on: Boolean) = setPowerSaving(on)

            override fun tones(on: Boolean) = setTones(on)

            override fun volumeKeyPtt(on: Boolean) = setVolumeKeyPtt(on)

            override fun headsetPtt(on: Boolean) = setHeadsetPtt(on)

            override fun vox(on: Boolean) = setVox(on)

            override fun voxSensitivity(position: Int) = setVoxSensitivity(position)

            override fun scanPtt() = this@VoicePlugin.scanPtt()

            override fun pickPtt(address: String?) = this@VoicePlugin.pickPtt(address)

            override fun chooseServer(window: Context) = askServer(window)
        }

    // ATAK calls its output listeners one after another, TAKServerListener's among them. A post reads the
    // server list once they have all run, and coalesces a burst of updates.
    private val readHost = guardedTask("server update") { if (scheduler != null) readServers() }

    // The pane opens on Main again when it hides or closes, which ends a press on the on-screen PTT.
    private val paneLifecycle =
        object : IHostUIService.IPaneLifecycleListener {
            override fun onPaneVisible(visible: Boolean) = guarded("pane") { if (!visible) paneView?.home() }

            override fun onPaneClose() = guarded("pane") { paneView?.home() }
        }

    // ATAK's clear content: the stored net with its TAK server, the PTT device, the chosen and known TAK servers, the
    // pending question and the synced voice servers go ([VoicePrefs.clear], plan §7 S9 commit 7), the service lets the device go and stops its scan, and the
    // picker forgets the devices it found, on main. XV's panic wipe left its preferences.
    private val clearContent =
        object : ClearContentRegistry.ClearContentListener {
            override fun onClearContent(clearMaps: Boolean) =
                guarded("clear content") {
                    prefs?.clear()
                    plant?.selectPtt(null)
                    plant?.scanPtt(false)
                    main.post(
                        guardedTask("clear content") {
                            pttDevices.clear(null)
                            hostMayHaveChanged() // the stored choice is gone
                            render()
                        },
                    )
                }
        }

    // ATAK's team or role changed: called on main, which reads both and hands them to the core thread. Kept in a
    // field: SharedPreferences holds its listeners weakly.
    private val profileChanged =
        object : SharedPreferences.OnSharedPreferenceChangeListener {
            override fun onSharedPreferenceChanged(
                sp: SharedPreferences?,
                key: String?,
            ) = guarded("profile") { if (AtakProfile.concerns(key)) readProfile() }
        }

    // The latest key event's time, on main: a press a HoldKey reports began then.
    private var keyEventTime = 0L

    // ATAK's key events, on main: only the hold keys' are consumed.
    private val keys =
        object : View.OnKeyListener {
            override fun onKey(
                v: View?,
                keyCode: Int,
                event: KeyEvent?,
            ): Boolean {
                var consumed = false
                if (event != null) keyEventTime = event.eventTime
                guarded("key") {
                    consumed = event != null &&
                        listOfNotNull(samsungKey, volumeKey).any { it.onKey(keyCode, event.action, event.repeatCount) }
                }
                val volume = keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                if (volume && event?.repeatCount == 0) {
                    Log.i(TAG, "volume key code=$keyCode action=${event.action} consumed=${if (consumed) 1 else 0}")
                }
                return consumed
            }
        }

    // ATAK's window gained or lost focus: in front, its start may arm the service; volume up goes to the service's
    // session only while it is not in front.
    private val focus =
        object : ViewTreeObserver.OnWindowFocusChangeListener {
            override fun onWindowFocusChanged(hasFocus: Boolean) =
                guarded("focus") {
                    inFront = hasFocus
                    if (hasFocus) {
                        arm()
                        askOnce()
                    } else {
                        plant?.setVolumeKey(volumeKeyOutside())
                    }
                }
        }

    private val outputs =
        object : CotServiceRemote.OutputsChangedListener {
            override fun onCotOutputUpdated(data: Bundle?) = guarded("server update") { hostMayHaveChanged() }

            override fun onCotOutputRemoved(data: Bundle?) = guarded("server update") { hostMayHaveChanged() }
        }

    private val start =
        object : Runnable {
            override fun run() {
                try {
                    ui?.addToolbarItem(toolbarItem)
                    canTalk = CanTalkMirror { plant?.setCanTalk(it) } // before the core thread exists
                    follower = ListenFollower { to, path, on -> to.listen(path, on) }
                    scheduler =
                        Executors.newSingleThreadScheduledExecutor(
                            object : ThreadFactory {
                                override fun newThread(task: Runnable) = Thread(task, "odvoice-core")
                            },
                        )
                    val map = checkNotNull(MapView.getMapView()) { "no ATAK map view" }.also { mapView = it }
                    // ATAK's own context: Android checks the caller's package against ATAK's UID.
                    val atak = map.context
                    // The application's context: from Android 16 a wake lock made from an Activity's holds only while
                    // the Activity's display exists (DeX, an external display).
                    wakeLock =
                        atak.applicationContext
                            .getSystemService(PowerManager::class.java)
                            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                            ?.apply { setReferenceCounted(false) }
                    watcher = NetworkAvailabilityWatcher(atak) { client?.connect() }.also { it.start() }
                    // ATAK's data directory: the plugin's code runs as ATAK, which cannot write the APK's own.
                    prefs = VoicePrefs(atak.getSharedPreferences(VoicePrefs.FILE, Context.MODE_PRIVATE))
                    if (SamsungKey.supported(Build.MANUFACTURER.orEmpty(), Build.MODEL.orEmpty())) {
                        samsungKey = HoldKey(SamsungKey.KEY_CODE) { ptt(IVoicePlant.INPUT_KEY, it) }
                    }
                    if (prefs?.volumeKeyPtt == true) volumeKey = volumeUpKey()
                    listenKeys()
                    atakVolumeSwitch()
                    ClearContentRegistry.getInstance().registerListener(clearContent)
                    atakPrefs = AtakPreferences.getInstance(atak).also { it.registerListener(profileChanged) }
                    readProfile()
                    CommsMapComponent.getInstance()?.addOutputsChangedListener(outputs)
                    inFront = map.hasWindowFocus()
                    map.viewTreeObserver.addOnWindowFocusChangeListener(focus)
                    hostMayHaveChanged() // Settings show the server before the service attached
                    render()
                    // The voice client follows once the service attached (plantLinked).
                    plant =
                        PlantClient
                            .create(
                                atak = atak,
                                pkg = context.packageName,
                                pins = BuildConfig.SERVICE_SIGNERS_SHA256,
                                post = { main.post(it) },
                                onLink = ::plantLinked,
                                onTx = { opus, last -> client?.sendVoice(opus, last) },
                                onPtt = ::pttChanged,
                                onDevice = ::deviceReported,
                                onFault = ::faulted,
                                keying = ::keying,
                                onVox = ::voxChanged,
                            )
                    if (prefs?.voiceOff == true) show(context.getString(R.string.status_voice_off)) else plant?.bind()
                    guarded("start preferences") {
                        VoicePreferencePage.attach(context, settings)
                        ToolsPreferenceFragment.register(
                            ToolsPreferenceFragment.ToolPreference(
                                context.getString(R.string.prefs_title),
                                context.getString(R.string.prefs_summary),
                                VoicePreferencePage.KEY,
                                context.getDrawable(R.drawable.ic_plugin),
                                VoicePreferences(),
                            ),
                        )
                    }
                    // Last, and on its own: ODMain's thumb bar is extra, so a failure there costs only the button. With a
                    // ui, the toolbar item whose icon ODMain draws is up; the link is held before it starts, so the stop
                    // unregisters it whatever happens.
                    if (ui != null) {
                        guarded("start odmain") {
                            OdMainLink(toolbarId, BuildConfig.VERSION_NAME, { main.post(it) }, ::showPane)
                                .also { odMain = it }
                                .start()
                        }
                    }
                    Log.i(TAG, "started")
                } catch (e: Throwable) {
                    // The type only: a message may carry identity details.
                    Log.e(TAG, "start failed: ${e.javaClass.simpleName}")
                    guarded("stop") { stop() } // undoes whatever the start registered
                }
            }
        }

    // Each step runs guarded: one that throws must not leave the client connected, the core running or the service
    // bound.
    private fun stop() {
        // 1. No more host, network or pane events.
        guarded("stop odmain") { odMain?.stop() } // the button goes before the pane and the toolbar item
        guarded("stop preferences") {
            VoicePreferencePage.detach()
            ToolsPreferenceFragment.unregister(VoicePreferencePage.KEY)
        }
        guarded("stop outputs") { CommsMapComponent.getInstance()?.removeOutputsChangedListener(outputs) }
        guarded("stop dialog") { serverDialog?.dismiss() }
        guarded("stop clear content") { ClearContentRegistry.getInstance().unregisterListener(clearContent) }
        guarded("stop profile") { atakPrefs?.unregisterListener(profileChanged) }
        main.removeCallbacks(readHost)
        main.removeCallbacks(idleAfterDenial)
        guarded("stop network") { watcher?.stop() }
        guarded("stop arm") { mapView?.viewTreeObserver?.removeOnWindowFocusChangeListener(focus) }
        guarded("stop key") {
            if (keysListening) mapView?.removeOnKeyListener(keys)
            keysListening = false
            samsungKey?.release() // while the service is still bound
            volumeKey?.release()
            volumeKey = null
            atakVolumeSwitch() // ATAK's again
        }
        guarded("stop ptt") { paneView?.release() }
        guarded("stop pane") { pane?.let { ui?.closePane(it) } }
        guarded("stop toolbar") { ui?.removeToolbarItem(toolbarItem) }
        // 2. The client publishes CLOSED and runs no callback once this returns.
        guarded("stop client") { client?.disconnect() }
        guarded("stop wake lock") { wakeLock?.takeIf { it.isHeld }?.release() }
        // 3. The core thread, before the service hears the last can-talk: a can-talk that the core still had queued
        // (a re-attach's re-send) must not land after the false below.
        guarded("stop core") { scheduler?.let(::drain) }
        // 4. The service: can-talk false, then the unbind.
        plant?.letGo()
        // Whatever failed above, nothing of this start is kept, and the pane shows no stale status.
        watcher = null
        odMain = null
        wakeLock = null
        samsungKey = null
        volumeKey = null
        mapView = null
        pane = null
        paneView = null
        client = null
        server = null
        serverDialog = null
        serverRows = null
        shownOffered = emptyList()
        servers = emptyList()
        pick = null
        scheduler = null
        plant = null
        prefs = null
        atakPrefs = null
        follower = null
        attached = false
        audio = PlantLink.UNBOUND
        voiceStatus = ""
        voiceHint = ""
        voiceState = null
        listens = emptySet()
        pttState = IVoiceListener.PTT_IDLE
        fault = 0
        voxState = IVoiceListener.VOX_OFF
        pttDevices.clear(null)
        Log.i(TAG, "stopped")
    }

    // ATAK loads plugins on its PluginScannerThread: the start work runs on main.
    override fun onStart() {
        main.post(start)
    }

    // A start that has not run yet never runs. Off main, this waits at most STOP_WAIT_MS for main to tear down.
    override fun onStop() {
        main.removeCallbacks(start)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            guarded("stop") { stop() }
            return
        }
        val done = CountDownLatch(1)
        main.post(
            object : Runnable {
                override fun run() {
                    guarded("stop") { stop() }
                    done.countDown()
                }
            },
        )
        try {
            if (!done.await(STOP_WAIT_MS, TimeUnit.MILLISECONDS)) Log.w(TAG, "stop still pending on ATAK main")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // Stops the core thread and waits up to DRAIN_MS for its last task; an interrupt still lets the teardown go on.
    private fun drain(core: ScheduledExecutorService) {
        core.shutdownNow()
        try {
            if (!core.awaitTermination(VoiceClient.DRAIN_MS, TimeUnit.MILLISECONDS)) Log.w(TAG, "the core thread is still busy")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // Main: the team and role as ATAK reports them now, for the auto-follow on the core thread.
    private fun readProfile() {
        val profile = AtakProfile.read(atakPrefs?.sharedPrefs ?: return)
        follow("profile") { it.profile(profile) }
    }

    // Main: the user's listen toggle, for the auto-follow on the core thread.
    private fun toggleListen(
        path: String,
        on: Boolean,
    ) = follow("listen") { it.toggle(path, on) }

    // Main: [change] goes to this start's follower on the core thread, then what the follower asks for goes to the
    // pane's toggles, unless the plugin stopped or the client changed meanwhile.
    private fun follow(
        what: String,
        change: (ListenFollower<VoiceClient>) -> Unit,
    ) {
        val f = follower ?: return
        val c = client
        scheduler?.execute(
            guardedTask(what) {
                change(f)
                val asked = f.wanted
                main.post(
                    guardedTask("listens") {
                        if (follower === f && client === c) {
                            listens = asked
                            render()
                        }
                    },
                )
            },
        )
    }

    private fun hostMayHaveChanged() {
        main.removeCallbacks(readHost)
        main.post(readHost)
    }

    // Main: ATAK's TAK servers now; a new Deploy App server is an import, which asks once two are connected.
    private fun readServers() {
        servers = AtakIdentity.servers()
        val known = prefs?.knownServers.orEmpty()
        prefs?.saw(deployServers(servers).mapTo(HashSet()) { serverKey(it.server) }, importedKeys(known, servers))
        rebuild(pickServer(servers, prefs?.server))
        askOnce()
        refreshQuestion()
    }

    // Main: an open question lists the servers connected now; with fewer than two left there is no choice, and it closes
    // without an answer, so an import's question comes back once two are connected again.
    private fun refreshQuestion() {
        val rows = serverRows ?: return
        val now = offeredServers(servers)
        if (now == shownOffered) return
        if (!serverChoosable(servers)) {
            serverDialog?.let { open -> guarded("server dialog") { open.dismiss() } }
            return
        }
        shownOffered = now
        rows.clear()
        rows.addAll(now.map { serverLabel(context, it) })
    }

    // The service's state, on main. Each (re)attach clears the old PTT state, fault and VOX state, re-sends can-talk
    // from the core, and the selected PTT device and the settings from here; the first one lets the voice client dial. A refusal or an untrusted
    // signer holds until the plugin reloads: with no audio there is no voice session either (plan §11.5 a), so the
    // client goes and none dials again.
    private fun plantLinked(link: PlantLink) {
        audio = link
        pttState = IVoiceListener.PTT_IDLE
        fault = 0
        voxState = IVoiceListener.VOX_OFF
        pttDevices.unlink() // every attach starts without a device; the selection goes again below
        when (link) {
            PlantLink.ATTACHED -> {
                scheduler?.execute(guardedTask("can-talk") { canTalk.resend() })
                prefs?.pttAddress?.let { plant?.selectPtt(it) } // state only, never a PTT edge or audio (§11.5 f)
                plant?.setTones(prefs?.tones == true)
                plant?.setVoxSensitivity(voxSensitivity())
                plant?.setVox(voxWanted()) // a replayed true never lifts a pause; the service keeps it
                plant?.setVolumeKey(volumeKeyOutside())
                plant?.setHeadsetTalk(prefs?.headsetPtt == true)
                if (mapView?.hasWindowFocus() == true) arm()
                if (!attached) {
                    attached = true
                    readServers()
                }
            }

            PlantLink.REFUSED, PlantLink.UNTRUSTED -> {
                attached = false
                dropClient()
                voiceStatus = ""
                voiceHint = ""
            }

            PlantLink.UNBOUND -> {} // BIND_AUTO_CREATE brings a restarted service back
        }
        render()
    }

    // Main: ATAK is in front, so the service is armed, or bound anew to be. A "not in the foreground" fault is stale
    // from here on, and so is a missing microphone grant once the user has granted it.
    private fun arm() {
        plant?.arm()
        plant?.setVoxSensitivity(voxSensitivity()) // as for the switch: any code under ATAK's UID can set it
        plant?.setVox(voxWanted()) // the stored wish again: a dropped switch-off or report converges at every focus
        plant?.setVolumeKey(volumeKeyOutside()) // false now: ATAK's own key events carry volume up in front
        val stale =
            fault == IVoiceListener.FAULT_NOT_FOREGROUND ||
                (fault == IVoiceListener.FAULT_MIC_PERMISSION && granted(Manifest.permission.RECORD_AUDIO))
        if (stale) {
            fault = 0
            render()
        }
    }

    // Whether the APK holds [permission]: the plugin's code runs as ATAK, so it asks the package manager.
    private fun granted(permission: String): Boolean {
        val pm = mapView?.context?.packageManager ?: return false
        return pm.checkPermission(permission, context.packageName) == PackageManager.PERMISSION_GRANTED
    }

    // A denial stays on the PTT for DENIED_SHOWN_MS, with or without its tone: the IDLE right after it waits.
    private val idleAfterDenial = guardedTask("ptt") { setPtt(IVoiceListener.PTT_IDLE) }

    private fun pttChanged(state: Int) {
        main.removeCallbacks(idleAfterDenial)
        if (state == IVoiceListener.PTT_IDLE && pttState == IVoiceListener.PTT_DENIED) {
            main.postDelayed(idleAfterDenial, DENIED_SHOWN_MS)
            return
        }
        setPtt(state)
    }

    // A binder thread, in order with our frames: the press's start and end, for the voice client's key-up beacons.
    private fun keying(state: Int) {
        when (state) {
            IVoiceListener.PTT_PRIMING -> client?.keyUp()
            IVoiceListener.PTT_IDLE, IVoiceListener.PTT_DENIED -> client?.unkey()
        }
    }

    // Main: the service's PTT state. A transmission clears the last fault: the microphone works again.
    private fun setPtt(state: Int) {
        pttState = state
        if (state == IVoiceListener.PTT_PERMIT || state == IVoiceListener.PTT_TALKING) fault = 0
        render()
    }

    // Main: a device the scan found, or the selected device's link.
    private fun deviceReported(
        name: String?,
        address: String?,
        connected: Boolean,
    ) {
        pttDevices.report(name, address, connected, prefs?.pttAddress)
        render()
    }

    // "Scan for PTT devices": the scan and the device's link need the APK's own Bluetooth grants, which only its
    // permission activity can ask for; with both, a new scan replaces the old finds, and the selected device stays.
    // A Bluetooth-off fault is stale until the scan finds Bluetooth still off. True when a scan started, which needs
    // the attached service: with voice off, or while the service is away, nothing scans and the finds stay.
    private fun scanPtt(): Boolean {
        if (audio != PlantLink.ATTACHED) return false
        val missing = !granted(Manifest.permission.BLUETOOTH_SCAN) || !granted(Manifest.permission.BLUETOOTH_CONNECT)
        if (missing) {
            askPermission()
            return false
        }
        if (fault == IVoiceListener.FAULT_BLUETOOTH_OFF) fault = 0
        pttDevices.clear(prefs?.pttAddress)
        plant?.scanPtt(true)
        render()
        return true
    }

    // The user's PTT device, or none: stored, then sent; the service opens only this address.
    private fun pickPtt(address: String?) {
        pttDevices.picked(prefs?.pttAddress, address)
        prefs?.pttAddress = address
        plant?.selectPtt(address)
        render()
    }

    // "Voice on" in Settings, stored so it holds across restarts. Off releases any press, drops the voice client and
    // lets the service go as the stop does ([PlantClient.letGo]), so no microphone service runs and nothing is heard or sent; on
    // binds again, and the attach dials anew.
    private fun voiceSwitch(on: Boolean) {
        prefs?.voiceOff = !on
        val p = plant ?: return
        guarded("volume switch") { atakVolumeSwitch() }
        if (on) {
            voiceStatus = ""
            voiceHint = ""
            p.bind()
            render()
        } else {
            paneView?.release()
            samsungKey?.release()
            volumeKey?.release()
            attached = false
            dropClient()
            p.letGo()
            voiceStatus = context.getString(R.string.status_voice_off)
            voiceHint = ""
            plantLinked(PlantLink.UNBOUND) // resets the service's state and renders
        }
    }

    // The new Ping applies from the next dial, so the link redials now; a long backoff keeps its timer.
    private fun setPowerSaving(on: Boolean) {
        prefs?.powerSaving = on
        client?.connect()
        render()
    }

    // On odvoice-core, when the voice client asks (D28): ms from now, or 0 to let the CPU sleep.
    private fun keepAwake(ms: Long) =
        guarded("wake lock") {
            val lock = wakeLock ?: return@guarded
            when {
                ms > 0 -> lock.acquire(ms)
                lock.isHeld -> lock.release()
            }
        }

    // The PTT tones on or off: stored, then sent; every attach gets the stored setting again.
    private fun setTones(on: Boolean) {
        prefs?.tones = on
        plant?.setTones(on)
        render()
    }

    // VOX's switch: stored, then sent. Off lifts a pause; on never does, as only a press may. A Bluetooth headset
    // qualifies only with BLUETOOTH_CONNECT, without which its class reads as unknown: turning VOX on asks for it.
    private fun setVox(on: Boolean) {
        prefs?.vox = on
        plant?.setVox(voxWanted())
        if (on && !granted(Manifest.permission.BLUETOOTH_CONNECT)) askPermission()
        render()
    }

    // "Headset PTT": stored, then sent. The headset's talk event reaches the service only with BLUETOOTH_CONNECT, so
    // turning it on asks for it, as VOX does.
    private fun setHeadsetPtt(on: Boolean) {
        prefs?.headsetPtt = on
        plant?.setHeadsetTalk(on)
        if (on && !granted(Manifest.permission.BLUETOOTH_CONNECT)) askPermission()
        render()
    }

    private fun volumeUpKey() = HoldKey(KeyEvent.KEYCODE_VOLUME_UP) { ptt(IVoicePlant.INPUT_KEY, it) }

    // "Volume-up PTT": stored and sent, then volume up becomes a hold key, or stops being one, releasing a press in
    // progress (the late up then reaches ATAK, which acts on the down only).
    private fun setVolumeKeyPtt(on: Boolean) {
        prefs?.volumeKeyPtt = on
        plant?.setVolumeKey(volumeKeyOutside())
        if (on) {
            if (volumeKey == null) volumeKey = volumeUpKey()
        } else {
            volumeKey?.release()
            volumeKey = null
        }
        listenKeys()
        atakVolumeSwitch()
        render()
    }

    // Main: ATAK's own volume-key listener, VolumeSwitchManager (SDK javadoc: "can be overridden by plugins"), cycles
    // the map layers on the volume keys, and disabled it ignores them. It is disabled while volume up is a hold key and
    // voice is on, so the keys reach [keys], and ATAK's again otherwise. Only a change of ours is applied.
    private fun atakVolumeSwitch() {
        val map = mapView ?: return
        val off = volumeKey != null && prefs?.voiceOff != true
        if (off == volumeSwitchOff) return
        VolumeSwitchManager.getInstance(map).setEnabled(!off)
        volumeSwitchOff = off
        Log.i(TAG, "volume switch enabled=${if (off) 0 else 1}")
    }

    // Main: [keys] is on ATAK's MapView while a hold key exists, and off otherwise, so ATAK sees no listener of ours
    // on a device without the Active Key while volume-up PTT is off.
    private fun listenKeys() {
        val map = mapView ?: return
        val wanted = samsungKey != null || volumeKey != null
        if (wanted == keysListening) return
        if (wanted) map.addOnKeyListener(keys) else map.removeOnKeyListener(keys)
        keysListening = wanted
    }

    // VOX's sensitivity: stored, then sent; every attach and every focus sends the stored one again.
    private fun setVoxSensitivity(position: Int) {
        prefs?.voxSensitivity = position
        plant?.setVoxSensitivity(position)
        render()
    }

    private fun faulted(code: Int) {
        fault = code
        render()
    }

    private fun voxWanted() = prefs?.vox == true

    // Volume up is the service's to take: the user's setting is on and ATAK's window is not in front.
    private fun volumeKeyOutside() = prefs?.volumeKeyPtt == true && !inFront

    private fun voxSensitivity() = prefs?.voxSensitivity ?: IVoicePlant.VOX_SENSITIVITY_DEFAULT

    private fun voxChanged(state: Int) {
        voxState = state
        correctVox()
        render()
    }

    // VOX runs while the user's stored wish is off: another caller under ATAK's UID turned it on, or a switch-off was
    // lost. The off goes again, with an AUDIT line; it lifts no pause the user wants, as VOX is then off.
    private fun correctVox() {
        if (prefs?.voxStray(voxState) == true) plant?.correctVox()
    }

    // The on-screen PTT and the hold keys (plan §11.5 c): never queued, so a press while the service is away is
    // lost. A key's press is timed here, where its HoldKey decided it; the screen's in VoicePane's touch listener.
    private fun ptt(
        input: String,
        down: Boolean,
    ) {
        if (down && input == IVoicePlant.INPUT_KEY) timePress("key", keyEventTime)
        val p = plant ?: return
        if (down) p.pttDown(input) else p.pttUp(input)
    }

    // "Allow microphone": the service's permission activity, which asks for the APK's own fixed permission set.
    private fun askPermission() {
        mapView?.context?.startActivity(permissionIntent(context.packageName))
    }

    // One client per TAK server that voice uses: the same host and port keep their client, any change replaces it
    // (plan §11.5 g). The port counts because ATAK keys the identity by it (AtakIdentity.read). Nothing dials before
    // the service attached: without it there is no audio either way.
    private fun rebuild(next: Pick) {
        pick = next
        if (!attached) return render()
        val use = (next as? Pick.Use)?.server?.server
        if (client != null && server == use) return render()
        dropClient()
        val core = scheduler ?: return
        val f = follower ?: return
        when (next) {
            Pick.NoServer -> {
                show(context.getString(R.string.status_no_tak_server))
            }

            Pick.NoVoice -> {
                show(context.getString(R.string.status_no_voice_server), context.getString(R.string.status_voice_hint))
            }

            is Pick.Use -> {
                dial(next.server.server, core, f)
            }
        }
    }

    // The question by itself: only after a new TAK server connection was imported, once that server and another Deploy
    // App server are connected, after the service attached, while ATAK's map is in front, where it can be seen, and
    // while no question is open.
    private fun askOnce() {
        if (serverDialog != null || !attached || !inFront || !askNow(prefs?.askFor.orEmpty(), servers)) return
        val map = mapView?.context ?: return
        askServer(map)
    }

    // The question: the connected Deploy App TAK servers in a fresh dialog in [window], ATAK's map or Tool Preferences'
    // page, which replaces an earlier one (that one may sit in the other window, or leaked with a rotation). It needs
    // two connected. The user's answer, a server, Cancel or Back, answers the imports ([VoicePrefs.answered]); a close
    // by the plugin does not, so their question comes back. A tap stores the choice and reads the servers again, which
    // dials it. While it is open its rows follow the servers connected now ([refreshQuestion]).
    private fun askServer(window: Context) {
        if (!serverChoosable(servers)) return
        val offered = offeredServers(servers)
        serverDialog?.let { old -> guarded("server dialog") { old.dismiss() } }
        shownOffered = offered
        val rows =
            ArrayAdapter(
                window,
                android.R.layout.select_dialog_item,
                offered.map { serverLabel(context, it) }.toMutableList(),
            )
        serverRows = rows
        serverDialog =
            AlertDialog
                .Builder(window)
                .setTitle(context.getString(R.string.status_choose_server))
                .setAdapter(
                    rows,
                    object : DialogInterface.OnClickListener {
                        override fun onClick(
                            d: DialogInterface,
                            which: Int,
                        ) = guarded("server") {
                            prefs?.server = shownOffered[which].server
                            prefs?.answered()
                            hostMayHaveChanged()
                        }
                    },
                ).setNegativeButton(
                    context.getString(R.string.prefs_cancel),
                    object : DialogInterface.OnClickListener {
                        override fun onClick(
                            d: DialogInterface,
                            which: Int,
                        ) = guarded("server") { prefs?.answered() }
                    },
                ).setOnCancelListener(
                    object : DialogInterface.OnCancelListener {
                        override fun onCancel(d: DialogInterface) = guarded("server") { prefs?.answered() }
                    },
                ).setOnDismissListener(
                    object : DialogInterface.OnDismissListener {
                        override fun onDismiss(d: DialogInterface) {
                            guarded("server dialog") {
                                if (serverDialog === d) {
                                    serverDialog = null
                                    serverRows = null
                                    shownOffered = emptyList()
                                }
                            }
                        }
                    },
                ).show()
    }

    // Settings' TAK server line: the server voice uses, else that no Deploy App TAK server is connected.
    private fun serverLine(): String =
        when (val p = pick) {
            is Pick.Use -> serverLabel(context, p.server)
            null -> ""
            else -> context.getString(R.string.server_none_connected)
        }

    // Main: the voice client for [next], the TAK server voice uses.
    private fun dial(
        next: TakServer,
        core: ScheduledExecutorService,
        f: ListenFollower<VoiceClient>,
    ) {
        val voiceHost =
            VoiceHost.of(next.host)
                ?: return // pickServer offers only tak.<domain> servers
        Log.i(TAG, "voice client for a new TAK server")
        val created =
            VoiceClient(
                dial = { AtakIdentity.load(next) },
                voiceHost,
                VoiceClient.PORT,
                core,
                timing = BuildConfig.DEBUG,
                powerSaving = { prefs?.powerSaving == true },
                network = { watcher?.online != false },
                awake = ::keepAwake,
                beacons = BEACONS,
                version = BuildConfig.VERSION_NAME,
            )
        // Runs on odvoice-core; the pane is main's. A state from a replaced client is dropped there.
        created.onState = { state ->
            guarded("voice state") {
                canTalk.mirror(state.canSpeak)
                guarded("lost net") { state.lostNet?.let { prefs?.forgetNet(it) } }
                guarded("follow") { f.state(created, state) } // listens go through the client's own queue
                val asked = f.wanted
                main.post(
                    guardedTask("voice state") {
                        if (client === created) {
                            // Only the change into SYNCED: a link that stays synced through Clear Content writes
                            // nothing.
                            if (enteredSync(voiceState, state)) prefs?.synced(created.host)
                            voiceState = state
                            listens = asked
                            showLink(state)
                        }
                    },
                )
            }
        }
        created.onVoice = { session, opus, last -> guarded("voice frame") { plant?.play(session, opus, last) } }
        created.onKeyUp = { guarded("key-up") { plant?.prepare() } }
        // The user's net, only on the TAK server it was joined on (J3); a net from before servers were recorded is
        // taken as this server's. It is joined once the server allows it.
        prefs?.netOn(next)?.let { path ->
            if (prefs?.netServer == null) prefs?.join(path, next)
            created.join(path)
        }
        client = created
        server = next
        created.connect()
    }

    // Main: the current client goes. A client that could not drain published no last state: the service still
    // needs to hear false.
    private fun dropClient() {
        val old = client ?: return
        client = null
        server = null
        voiceState = null
        listens = emptySet()
        paneView?.endUndo() // an Undo would join the left net on whichever server comes next (J3)
        old.disconnect()
        scheduler?.execute(guardedTask("can-talk") { canTalk.mirror(false) })
    }

    private fun show(
        text: String,
        hint: String = "",
    ) {
        voiceStatus = text
        voiceHint = hint
        render()
    }

    private fun render() {
        val selected = prefs?.pttAddress
        paneView?.render(
            voiceStatus,
            voiceHint,
            voiceState,
            audio,
            pttState,
            fault,
            prefs?.netOn(server),
            listens,
            selected,
            pttDevices.rows(selected),
            prefs?.tones == true,
            prefs?.voiceOff != true,
            prefs?.powerSaving == true,
            VoxUi(voxWanted(), voxState),
            voxSensitivity(),
            prefs?.volumeKeyPtt == true,
            prefs?.headsetPtt == true,
            serverLine(),
            serverChoosable(servers),
        )
        guarded("preferences") { VoicePreferencePage.changed() }
    }

    // Main's status line for the client's state, and the hint No service puts on the problem line below the PTT card.
    private fun showLink(state: VoiceState) {
        val known = client?.host?.let { it in prefs?.syncedHosts.orEmpty() } == true
        val line = linkLineOf(state, known, watcher?.online != false)
        val text =
            when (line) {
                LinkLine.CLOSED -> {
                    context.getString(R.string.status_closed)
                }

                LinkLine.CONNECTING -> {
                    context.getString(R.string.status_connecting)
                }

                LinkLine.RECONNECTING -> {
                    context.getString(R.string.status_reconnecting)
                }

                LinkLine.NO_SERVICE -> {
                    context.getString(R.string.status_no_voice_server)
                }

                LinkLine.SYNCED -> {
                    context.getString(
                        R.string.status_synced,
                        (pick as? Pick.Use)?.server?.name ?: server?.host.orEmpty(),
                    )
                }

                LinkLine.REFUSED -> {
                    reasonOf(state)
                }
            }
        show(text, if (line == LinkLine.NO_SERVICE) context.getString(R.string.status_voice_hint) else "")
    }

    // The user's text for each refusal (plan §11.6); a kick shows the server's reason, cleaned by the core.
    private fun reasonOf(state: VoiceState): String =
        state.serverText?.takeIf { state.refusal == Refusal.KICKED && it.isNotBlank() }
            ?: context.getString(reasonOf(state.refusal))

    private fun reasonOf(refusal: Refusal?): Int =
        when (refusal) {
            null, Refusal.LINK_LOST, Refusal.NO_SERVER -> R.string.status_reconnecting
            Refusal.TLS -> R.string.refused_tls
            Refusal.NO_IDENTITY -> R.string.refused_identity
            Refusal.WRONG_USER_PW -> R.string.refused_wrong_user_pw
            Refusal.KICKED -> R.string.refused_kicked
            Refusal.AUTHENTICATOR_FAIL -> R.string.refused_authenticator
            Refusal.WRONG_SERVER_PW -> R.string.refused_not_ready
            Refusal.SERVER_FULL -> R.string.refused_full
            Refusal.OTHER_REJECT -> R.string.refused_other
        }

    private fun showPane() {
        val host = ui ?: return
        val shown =
            pane ?: run {
                val view =
                    VoicePane(
                        context = context,
                        join = { path ->
                            server?.let { prefs?.join(path, it) }
                            client?.join(path)
                        },
                        leave = {
                            prefs?.leave()
                            client?.leave()
                        },
                        listen = ::toggleListen,
                        ptt = { ptt(IVoicePlant.INPUT_SCREEN, it) },
                        askPermission = ::askPermission,
                        pickPtt = ::pickPtt,
                        scanPtt = ::scanPtt,
                        tones = ::setTones,
                        voiceSwitch = ::voiceSwitch,
                        powerSaving = ::setPowerSaving,
                        vox = ::setVox,
                        voxSensitivity = ::setVoxSensitivity,
                        volumeKeyPtt = ::setVolumeKeyPtt,
                        headsetPtt = ::setHeadsetPtt,
                        chooseServer = { mapView?.context?.let(::askServer) },
                    )
                paneView = view
                render()
                PaneBuilder(view.view)
                    .setMetaValue(Pane.RELATIVE_LOCATION, Pane.Location.Default)
                    .setMetaValue(Pane.PREFERRED_WIDTH_RATIO, 0.5)
                    .setMetaValue(Pane.PREFERRED_HEIGHT_RATIO, 0.5)
                    .build()
                    .also { pane = it }
            }
        if (!host.isPaneVisible(shown)) host.showPane(shown, paneLifecycle)
    }

    private companion object {
        // VoiceClient.disconnect and the core's shutdown each wait up to DRAIN_MS (1 s); main may be busy before
        // it gets here.
        const val STOP_WAIT_MS = 3_000L
        const val DENIED_SHOWN_MS = 1_500L
        const val WAKE_LOCK_TAG = "OpenDefenceVoice:link"

        /**
         * D41's switch: whether our presses send key-ups. On by the owner's word (2026-10-17); a build constant, so
         * turning it off takes a build too. A key-up has an empty payload and no terminator, which plugins from before
         * D41 and the browser client drop unplayed; a browser client from before its key-up fix lights its talker line
         * from the press.
         */
        const val BEACONS = true
    }
}

/**
 * Root A's copy of the voice client's canSpeak for the service (plan §11.3). Only `odvoice-core` calls it, so the
 * service always ends on the newest value. The service starts every attach with can-talk false.
 */
internal class CanTalkMirror(
    private val send: (Boolean) -> Unit,
) {
    private var last = false

    /** A new state's canSpeak: sent when it changed. */
    fun mirror(canSpeak: Boolean) {
        if (canSpeak == last) return
        last = canSpeak
        send(canSpeak)
    }

    /** After every (re)attach: the last value again. */
    fun resend() = send(last)
}
