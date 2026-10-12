// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import android.content.Context
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.TextView
import com.atak.plugins.impl.PluginContextProvider
import com.atak.plugins.impl.PluginLayoutInflater
import com.atakmap.android.maps.MapView
import com.atakmap.comms.CommsMapComponent
import com.atakmap.comms.CotServiceRemote
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.Refusal
import fi.opendefence.atak.voice.core.VoiceClient
import fi.opendefence.atak.voice.core.VoiceState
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
 * The plugin's composition root (root A, plan §11.2). ATAK creates it from assets/plugin.xml; whatever onStart
 * registers, onStop unregisters (plan §11.5 f).
 *
 * It builds one voice client per TAK server (host and port) on the `odvoice-core` scheduler, and a new one when
 * the server changes (plan §11.5 g). The client reads the identity inside its dial supplier before every dial, so
 * no field here holds a key or a Dial (J1). Every field belongs to ATAK's main thread, which runs the start and
 * stop work, the toolbar and pane, and the posted server, network and state updates, so disconnect() never runs
 * on the core thread.
 * ATAK may call onStart and onStop from its PluginScannerThread, so both hand their work to main themselves. The
 * start and stop work catch every Throwable there, as ATAK's loader does around onStart: a plugin that fails to
 * start must not take ATAK down. For the same reason every posted task and every callback runs [guarded].
 */
class VoicePlugin(
    services: IServiceController,
) : IPlugin {
    private val context: Context =
        requireNotNull(services.getService(PluginContextProvider::class.java))
            .pluginContext
            .apply { setTheme(R.style.PluginTheme) }
    private val ui: IHostUIService? = services.getService(IHostUIService::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var pane: Pane? = null
    private var statusView: TextView? = null
    private var status = ""

    // Built in onStart, torn down in onStop.
    private var scheduler: ScheduledExecutorService? = null
    private var watcher: NetworkAvailabilityWatcher? = null
    private var client: VoiceClient? = null
    private var server: TakServer? = null // the one the client was built for

    private val toolbarItem =
        ToolbarItem
            .Builder(
                context.getString(R.string.app_name),
                MarshalManager.marshal(context.getDrawable(R.drawable.ic_plugin), Drawable::class.java, Bitmap::class.java),
            ).setIdentifier(context.packageName) // stable, so ATAK keeps the user's toolbar layout
            .setListener(
                // An object, not a SAM lambda: lambdas break in release builds.
                object : ToolbarItemAdapter() {
                    override fun onClick(item: ToolbarItem) = guarded("pane") { showPane() }
                },
            ).build()

    // ATAK calls its output listeners one after another, TAKServerListener's among them. A post reads the
    // server list once they have all run, and coalesces a burst of updates.
    private val readHost = guardedTask("server update") { if (scheduler != null) rebuild(AtakIdentity.server()) }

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
                    scheduler =
                        Executors.newSingleThreadScheduledExecutor(
                            object : ThreadFactory {
                                override fun newThread(task: Runnable) = Thread(task, "odvoice-core")
                            },
                        )
                    // ATAK's own context: Android checks the caller's package against ATAK's UID.
                    watcher =
                        MapView.getMapView()?.context?.let { atak ->
                            NetworkAvailabilityWatcher(atak) { client?.connect() }.also { it.start() }
                        }
                    CommsMapComponent.getInstance()?.addOutputsChangedListener(outputs)
                    rebuild(AtakIdentity.server())
                    Log.i(TAG, "started")
                } catch (e: Throwable) {
                    // The type only: a message may carry identity details.
                    Log.e(TAG, "start failed: ${e.javaClass.simpleName}")
                    stopSafely() // undoes whatever the start registered
                }
            }
        }

    private val stop =
        object : Runnable {
            override fun run() {
                // Each step runs guarded: one that throws must not leave the client connected or the core running.
                // 1. No more host, network or pane events.
                guarded("stop outputs") { CommsMapComponent.getInstance()?.removeOutputsChangedListener(outputs) }
                main.removeCallbacks(readHost)
                guarded("stop network") { watcher?.stop() }
                guarded("stop pane") { pane?.let { ui?.closePane(it) } }
                guarded("stop toolbar") { ui?.removeToolbarItem(toolbarItem) }
                // 2. The client publishes CLOSED and runs no callback once this returns.
                guarded("stop client") { client?.disconnect() }
                // Last, the core thread.
                guarded("stop core") { scheduler?.shutdownNow() }
                // Whatever failed above, nothing of this start is kept, and the pane shows no stale status.
                watcher = null
                pane = null
                statusView = null
                client = null
                server = null
                scheduler = null
                status = ""
                Log.i(TAG, "stopped")
            }
        }

    // ATAK loads plugins on its PluginScannerThread: the start work runs on main.
    override fun onStart() {
        main.post(start)
    }

    // A start that has not run yet never runs. Off main, this waits at most STOP_WAIT_MS for main to tear down.
    override fun onStop() {
        main.removeCallbacks(start)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopSafely()
            return
        }
        val done = CountDownLatch(1)
        main.post(
            object : Runnable {
                override fun run() {
                    try {
                        stopSafely()
                    } finally {
                        done.countDown()
                    }
                }
            },
        )
        try {
            if (!done.await(STOP_WAIT_MS, TimeUnit.MILLISECONDS)) Log.w(TAG, "stop still pending on ATAK main")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun stopSafely() {
        try {
            stop.run()
        } catch (e: Throwable) {
            Log.e(TAG, "stop failed: ${e.javaClass.simpleName}")
        }
    }

    private fun hostMayHaveChanged() {
        main.removeCallbacks(readHost)
        main.post(readHost)
    }

    // One client per TAK server: the same host and port keep their client, any change replaces it (plan §11.5 g).
    // The port counts because ATAK keys the identity by it (AtakIdentity.read).
    private fun rebuild(next: TakServer?) {
        val old = client
        if (old != null && server == next) return
        client = null
        server = null
        old?.disconnect()
        val core = scheduler ?: return
        if (next == null) {
            show(context.getString(R.string.status_no_tak_server))
            return
        }
        Log.i(TAG, "voice client for a new TAK server")
        val created = VoiceClient(dial = { AtakIdentity.load(next) }, next.host, VoiceClient.PORT, core)
        // Runs on odvoice-core; the pane is main's. A state from a replaced client is dropped there.
        created.onState = { state ->
            guarded("voice state") { main.post(guardedTask("voice state") { if (client === created) show(statusOf(state)) }) }
        }
        client = created
        server = next
        created.connect()
    }

    // Plain text only (plan P7); server text arrives cleaned by the core.
    private fun show(text: String) {
        status = text
        statusView?.setText(text)
    }

    private fun statusOf(state: VoiceState): String =
        when (state.link) {
            Link.CLOSED -> context.getString(R.string.status_closed)
            Link.CONNECTING -> context.getString(R.string.status_connecting)
            Link.SYNCED -> context.getString(R.string.status_synced, state.currentPath ?: context.getString(R.string.status_no_net))
            Link.BACKOFF, Link.REFUSED -> reasonOf(state)
        }

    // The user's text for each refusal (plan §11.6); a kick shows the server's reason, cleaned by the core.
    private fun reasonOf(state: VoiceState): String =
        state.serverText?.takeIf { state.refusal == Refusal.KICKED && it.isNotBlank() }
            ?: context.getString(reasonOf(state.refusal))

    private fun reasonOf(refusal: Refusal?): Int =
        when (refusal) {
            null, Refusal.LINK_LOST -> R.string.status_reconnecting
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
                val view = PluginLayoutInflater.inflate(context, R.layout.pane, null) as TextView
                view.setText(status)
                statusView = view
                PaneBuilder(view)
                    .setMetaValue(Pane.RELATIVE_LOCATION, Pane.Location.Default)
                    .setMetaValue(Pane.PREFERRED_WIDTH_RATIO, 0.5)
                    .setMetaValue(Pane.PREFERRED_HEIGHT_RATIO, 0.5)
                    .build()
                    .also { pane = it }
            }
        if (!host.isPaneVisible(shown)) host.showPane(shown, null)
    }

    private companion object {
        // VoiceClient.disconnect waits up to its DRAIN_MS (1 s) for the core; main may be busy before it gets here.
        const val STOP_WAIT_MS = 2_000L
    }
}
