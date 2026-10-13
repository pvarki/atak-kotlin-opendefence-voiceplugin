// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant
import fi.opendefence.atak.voice.audio.ipc.plantIntent

/** Where the binder to the voice service stands, as the pane shows it (plan §11.6). */
internal enum class PlantLink {
    /** Not bound, or the service's process died; BIND_AUTO_CREATE brings it back. */
    UNBOUND,

    /** The service package's signer is not pinned for this build type: nothing was bound. Retried on reload. */
    UNTRUSTED,

    /** The service refused ATAK (SecurityException): unbound. Retried on reload. */
    REFUSED,

    /** Attached: PTT, can-talk and voice reach the service. */
    ATTACHED,
}

/**
 * The plugin's side of the voice binder (plan §2.4, §11.2, §11.3), in ATAK's process. It binds the service in
 * [pkg], the plugin's own APK, by explicit component, and only after the package's signer matched one of [pins]
 * ([signedBy]; production: `PackageManager.hasSigningCertificate` with `CERT_INPUT_SHA256`). No pin, or no
 * match, logs AUDIT `service_signer_rejected` and binds nothing; the release build has no pin yet, so it fails
 * closed.
 *
 * On connect the client attaches its listener, which is the service's signer check of ATAK. The service refusing
 * ATAK there (SecurityException) logs AUDIT `service_refused` and unbinds, so the client stays unbound until the
 * plugin reloads; ATAK keeps running.
 *
 * Callbacks: [onTx] runs on the binder thread that delivered the frame (the voice client posts it to its own
 * thread); [onLink], [onPtt], [onDevice] and [onFault] run on main, through [post]. [bindService] and
 * [unbindService] are the platform's calls for the plugin's one bind intent; [wrap] turns the client's listener
 * into the binder object the service receives (production: [ListenerStub]).
 */
internal class PlantClient(
    private val pkg: String,
    pins: List<ByteArray>,
    private val signedBy: (pkg: String, sha256: ByteArray) -> Boolean,
    private val bindService: (ServiceConnection) -> Boolean,
    private val unbindService: (ServiceConnection) -> Unit,
    private val post: (Runnable) -> Unit,
    private val onLink: (PlantLink) -> Unit,
    private val onTx: (opus: ByteArray, last: Boolean) -> Unit,
    private val onPtt: (state: Int) -> Unit,
    private val onDevice: (name: String?, address: String?, connected: Boolean) -> Unit,
    private val onFault: (code: Int) -> Unit,
    private val wrap: (IVoiceListener) -> IVoiceListener = ::ListenerStub,
) {
    private val pins = pins.map { it.copyOf() }

    // Main only: whether bindService was called and not undone, so unbindService is called exactly once.
    private var bound = false

    /** Main: binds the service after the signer check; [onLink] reports an unpinned signer or a failed bind. */
    fun bind() {
        if (bound) return
        if (pins.none { signedBy(pkg, it) }) {
            Log.e(TAG, "AUDIT service_signer_rejected")
            onLink(PlantLink.UNTRUSTED)
            return
        }
        bound = true
        if (!bindService(connection)) {
            Log.w(TAG, "the voice service did not bind")
            unbind()
            onLink(PlantLink.UNBOUND)
        }
    }

    /** Main: drops the binder; unbindService runs exactly once per bindService. */
    fun unbind() {
        if (bound) {
            bound = false
            try {
                unbindService(connection)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "the voice service was not bound") // the platform dropped the binding already
            }
        }
    }

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName?,
                service: IBinder?,
            ) = guarded("voice service connect") { connected(service) }

            // The service's process died; BIND_AUTO_CREATE starts it again and connects anew.
            override fun onServiceDisconnected(name: ComponentName?) =
                guarded("voice service disconnect") { if (bound) onLink(PlantLink.UNBOUND) }

            // The binding cannot come back on its own (the package was replaced): bind again.
            override fun onBindingDied(name: ComponentName?) =
                guarded("voice service binding died") {
                    if (!bound) return@guarded
                    unbind()
                    onLink(PlantLink.UNBOUND)
                    bind()
                }

            // The service handed out no binder: the intent did not match. Nothing will connect.
            override fun onNullBinding(name: ComponentName?) =
                guarded("voice service null binding") {
                    Log.w(TAG, "the voice service returned no binder")
                    unbind()
                    onLink(PlantLink.UNBOUND)
                }
        }

    // Main: the attach is the service's signer check of ATAK; a refusal there unbinds.
    private fun connected(service: IBinder?) {
        if (!bound) return
        val p = IVoicePlant.Stub.asInterface(service) ?: return
        try {
            p.attach(wrap(Listener()))
        } catch (e: SecurityException) {
            Log.e(TAG, "AUDIT service_refused")
            unbind()
            onLink(PlantLink.REFUSED)
            return
        } catch (e: RemoteException) {
            onLink(PlantLink.UNBOUND) // the service died before the attach; it connects again when it restarts
            return
        }
        onLink(PlantLink.ATTACHED)
    }

    /** The service's callbacks: the frames on the binder thread, the rest on main. */
    private inner class Listener : IVoiceListener {
        override fun onTx(
            opus: ByteArray?,
            last: Boolean,
        ) = guarded("voice frame") { if (opus != null) this@PlantClient.onTx(opus, last) }

        override fun onPtt(state: Int) = event { this@PlantClient.onPtt(state) }

        override fun onPttDevice(
            name: String?,
            address: String?,
            connected: Boolean,
        ) = event { onDevice(name, address, connected) }

        override fun onFault(code: Int) = event { this@PlantClient.onFault(code) }

        // Only the binder that wraps this listener crosses the process boundary.
        override fun asBinder(): IBinder? = null

        private fun event(block: () -> Unit) = post(guardedTask("voice service event", block))
    }

    companion object {
        /**
         * The production client: ATAK's [atak] context binds (the caller must be ATAK's UID), with
         * BIND_AUTO_CREATE and BIND_INCLUDE_CAPABILITIES, so the service may use the microphone while ATAK is in
         * the foreground. [pins] are hex SHA-256 digests of the service's signing certificate.
         */
        fun create(
            atak: Context,
            pkg: String,
            pins: Array<String>,
            post: (Runnable) -> Unit,
            onLink: (PlantLink) -> Unit,
            onTx: (ByteArray, Boolean) -> Unit,
            onPtt: (Int) -> Unit,
            onDevice: (String?, String?, Boolean) -> Unit,
            onFault: (Int) -> Unit,
        ): PlantClient {
            val pm = atak.packageManager
            return PlantClient(
                pkg = pkg,
                pins = pins.map(::sha256Of),
                signedBy = { p, sha256 -> pm.hasSigningCertificate(p, sha256, PackageManager.CERT_INPUT_SHA256) },
                bindService = { c -> atak.bindService(plantIntent(pkg), c, Context.BIND_AUTO_CREATE or Context.BIND_INCLUDE_CAPABILITIES) },
                unbindService = { c -> atak.unbindService(c) },
                post = post,
                onLink = onLink,
                onTx = onTx,
                onPtt = onPtt,
                onDevice = onDevice,
                onFault = onFault,
            )
        }

        /**
         * A pin as its 32 bytes; anything but 64 lowercase hex digits, as `apksigner --print-certs` prints them and
         * as :audio's CallerGate reads them, fails the build's own test.
         */
        internal fun sha256Of(hex: String): ByteArray {
            require(hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }) {
                "a SHA-256 pin has 64 lowercase hex digits"
            }
            return ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
    }
}

/** The binder object the service holds for [l]: every call goes straight to [l]. */
internal class ListenerStub(
    private val l: IVoiceListener,
) : IVoiceListener.Stub() {
    override fun onTx(
        opus: ByteArray?,
        last: Boolean,
    ) = l.onTx(opus, last)

    override fun onPtt(state: Int) = l.onPtt(state)

    override fun onPttDevice(
        name: String?,
        address: String?,
        connected: Boolean,
    ) = l.onPttDevice(name, address, connected)

    override fun onFault(code: Int) = l.onFault(code)
}
