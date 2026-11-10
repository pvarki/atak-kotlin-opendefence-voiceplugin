package fi.opendefence.atak.voice

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant
import fi.opendefence.atak.voice.audio.ipc.armIntent
import fi.opendefence.atak.voice.audio.ipc.plantIntent

/**
 * How long after its bind the client still arms the service (plan §11.4): Android's 10 s from the bind (see
 * [PlantClient]), less the arm's own way to the service's startForeground.
 */
internal const val ARM_FRESH_MS = 8_000L

/** After the first AUDIT `vox_stray_corrected`, at most one more this often, with the count: the service's limit. */
internal const val STRAY_LOG_EVERY_MS = 60_000L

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
 * match, logs AUDIT `service_signer_rejected` and binds nothing: it fails closed.
 *
 * Every bind is a new generation: [bindGen] and [plant] are written on ATAK's main thread only and read from any
 * thread. On connect the client attaches a new listener for the new generation, and every callback of an older
 * listener is dropped, on the binder thread and again on main. [plant] is published only once the attach returned,
 * so no call reaches a binder the service has not attached yet. Calls are never queued: each reads [plant] once,
 * and while there is none the call is dropped. A PTT edge or a voice frame that arrives late would be worse
 * than one that is lost.
 *
 * The service refusing ATAK (SecurityException from any call) logs AUDIT `service_refused` and unbinds, so the
 * client stays unbound until the plugin reloads; ATAK keeps running. A RemoteException drops only that call
 * while the binder still answers a ping; otherwise it counts as the service's death.
 *
 * Arming: the attach returns a token, kept on main for that generation. [arm], called while ATAK is in front,
 * starts the service with it ([startForegroundService]), which puts the service in the microphone foreground
 * service; it does nothing while unattached or without the APK's RECORD_AUDIO grant ([micGranted]), since a start
 * the service cannot honour would get its process killed. ATAK's refusal of the start is logged and dropped.
 *
 * Android checks a service record's first startForeground against the APK's own state once the record is over 10 s
 * old, which refuses the microphone type; later arms of a record that was in the foreground keep the grant of ATAK's
 * arm start. The platform makes the record at the bind and keeps it across a restart of the APK's process. So [arm]
 * binds anew instead, for a new record, when the binding is over [ARM_FRESH_MS] old ([now]) and no arm went out for
 * the attach, or when the attach's last arm was refused (FAULT_ARM_REFUSED, with no transmission since). The service
 * undoes a refused arm's start before it reports the fault, so the unbind ends the old service unless something else
 * holds its record: another app's bind, or a start still in force. The bind then gets the old binder back, which logs
 * AUDIT `service_record_held`, and [arm] never binds anew away from that binder. At most one rebind per
 * [ARM_FRESH_MS], and [arm] starts the service as before meanwhile, so a service that cannot be armed even when new is
 * never rebound in a loop.
 *
 * Callbacks: [onTx] and [keying] run on the binder thread that delivered the frame or the PTT state, so the voice
 * client, which posts both to its own thread, gets a press's start and end in order with its frames (D41's key-up
 * beacons); [onLink], [onPtt], [onDevice], [onFault] and [onVox] run on main, through [post]. [onPtt] never gets
 * PTT_PRIMING, which is no PTT face, and [onVox] gets only the states the binder defines. [bindService] and
 * [unbindService] are the platform's calls for the plugin's one bind intent; [wrap] turns the client's listener
 * into the binder object the service receives (production: [ListenerStub]).
 */
internal class PlantClient(
    private val pkg: String,
    pins: List<ByteArray>,
    private val signedBy: (pkg: String, sha256: ByteArray) -> Boolean,
    private val bindService: (ServiceConnection) -> Boolean,
    private val unbindService: (ServiceConnection) -> Unit,
    private val startForegroundService: (token: ByteArray) -> Unit,
    private val micGranted: () -> Boolean,
    private val now: () -> Long,
    private val post: (Runnable) -> Unit,
    private val onLink: (PlantLink) -> Unit,
    private val onTx: (opus: ByteArray, last: Boolean) -> Unit,
    private val onPtt: (state: Int) -> Unit,
    private val onDevice: (name: String?, address: String?, connected: Boolean) -> Unit,
    private val onFault: (code: Int) -> Unit,
    private val keying: (state: Int) -> Unit = {},
    private val onVox: (state: Int) -> Unit = {},
    private val wrap: (IVoiceListener) -> IVoiceListener = ::ListenerStub,
) {
    private val pins = pins.map { it.copyOf() }

    @Volatile private var plant: IVoicePlant? = null

    @Volatile private var bindGen = 0

    // Main only: whether bindService was called and not undone, so unbindService is called exactly once.
    private var bound = false

    // Main only: the attach's arm token, while its binder is published.
    private var armToken: ByteArray? = null

    // Main only, for arming (see the class): until when the binding's service can be armed, whether an arm went out
    // for the attach and whether one was refused since, the earliest next rebind, and the binder the last rebind left.
    private var armableUntil = Long.MIN_VALUE
    private var armSent = false
    private var armFailed = false
    private var nextRebind = Long.MIN_VALUE
    private var replaced: IBinder? = null

    // Main only: VOX's corrections since the last AUDIT line, -1 before the first, and when that line went out.
    private var strays = -1
    private var strayLoggedAt = 0L

    /** Main: binds the service after the signer check; [onLink] reports an unpinned signer or a failed bind. */
    fun bind() {
        if (bound) return
        if (pins.none { signedBy(pkg, it) }) {
            Log.e(TAG, "AUDIT service_signer_rejected")
            onLink(PlantLink.UNTRUSTED)
            return
        }
        bound = true
        armableUntil = now() + ARM_FRESH_MS // a new record, unless something else still holds the old one
        if (!bindService(connection)) {
            Log.w(TAG, "the voice service did not bind")
            unbind()
            onLink(PlantLink.UNBOUND)
        }
    }

    /**
     * Main: the stop and voice off let the service go. It may stay up for another client, and its onUnbind runs only
     * once every client has gone (plan §11.5 f): can-talk false, no PTT device, no scan and no locked volume key first,
     * then the unbind. Each step runs guarded, so one that throws skips none of the others.
     */
    fun letGo() {
        guarded("let go can-talk") { setCanTalk(false) }
        guarded("let go ptt device") { selectPtt(null) }
        guarded("let go ptt scan") { scanPtt(false) }
        guarded("let go volume key") { setVolumeKey(false) }
        guarded("let go headset talk") { setHeadsetTalk(false) }
        guarded("let go unbind") { unbind() }
    }

    /**
     * Main: drops the binder, so no plant and no callback of the current generation from here on; unbindService
     * runs exactly once per bindService.
     */
    fun unbind() {
        plant = null
        armToken = null
        bindGen++
        if (bound) {
            bound = false
            try {
                unbindService(connection)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "the voice service was not bound") // the platform dropped the binding already
            }
        }
    }

    /** From odvoice-core only, except in teardown once the voice client has gone quiet (plan §11.3). */
    fun setCanTalk(on: Boolean) = call { it.setCanTalk(on) }

    fun setTones(on: Boolean) = call { it.setTones(on) }

    fun setVox(on: Boolean) = call { it.setVox(on) }

    fun setVoxSensitivity(position: Int) = call { it.setVoxSensitivity(position) }

    fun setVolumeKey(on: Boolean) = call { it.setVolumeKey(on) }

    fun setHeadsetTalk(on: Boolean) = call { it.setHeadsetTalk(on) }

    /**
     * Main: VOX runs against the user's stored wish (VoicePlugin), so its switch goes off again, with AUDIT
     * `vox_stray_corrected`: any code under ATAK's UID can turn VOX on (plan P19), and a switch-off can be lost.
     * Limited as the service limits its lines (plan §11.6): the first at once, then at most one per
     * [STRAY_LOG_EVERY_MS] with the count since the last, so a caller that turns VOX on in a loop cannot rotate it out
     * of logcat. A report already on its way when the user turned VOX off is corrected, and counted, too.
     */
    fun correctVox() {
        val t = now()
        if (++strays == 0 || t - strayLoggedAt >= STRAY_LOG_EVERY_MS) {
            Log.e(TAG, if (strays == 0) "AUDIT vox_stray_corrected" else "AUDIT vox_stray_corrected count=$strays")
            strays = 0
            strayLoggedAt = t
        }
        setVox(false)
    }

    fun pttDown(inputId: String) = call { it.pttDown(inputId) }

    fun pttUp(inputId: String) = call { it.pttUp(inputId) }

    fun play(
        session: Int,
        opus: ByteArray,
        last: Boolean,
    ) = call { it.play(session, opus, last) }

    fun prepare() = call { it.prepare() }

    fun scanPtt(on: Boolean) = call { it.scanPtt(on) }

    fun selectPtt(address: String?) = call { it.selectPtt(address) }

    /** Main, while ATAK is in front: arms the attached service, or binds anew for one that can be; see the class. */
    fun arm() {
        val token = armToken ?: return
        if (!micGranted()) return
        val t = now()
        val unarmable = armFailed || (!armSent && t > armableUntil)
        if (unarmable && t >= nextRebind && plant?.asBinder() !== replaced) {
            nextRebind = t + ARM_FRESH_MS
            Log.i(TAG, "the voice service can no longer be armed: binding it anew")
            rebind()
            return
        }
        try {
            startForegroundService(token)
            armSent = true
            armFailed = false // until this arm is refused too
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException: ATAK is not in front after all.
            Log.w(TAG, "the voice service may not be armed now: ${e.javaClass.simpleName}")
        } catch (e: SecurityException) {
            Log.w(TAG, "the voice service may not be armed now: ${e.javaClass.simpleName}")
        }
    }

    // Never queued: no plant, no call. The plant read here may be unbound meanwhile; the service then refuses or
    // ignores the call, which is the same as dropping it. The generation is read first, the reverse of the writers'
    // order, so a binder is never paired with a generation newer than its own.
    private inline fun call(block: (IVoicePlant) -> Unit) {
        val gen = bindGen
        val p = plant ?: return
        try {
            block(p)
        } catch (e: SecurityException) {
            refused(gen)
        } catch (e: RemoteException) {
            if (!p.asBinder().pingBinder()) onMain(gen) { lost() }
        }
    }

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName?,
                service: IBinder?,
            ) = guarded("voice service connect") { connected(service) }

            // The service's process died; BIND_AUTO_CREATE starts it again and connects anew.
            override fun onServiceDisconnected(name: ComponentName?) = guarded("voice service disconnect") { if (bound) lost() }

            // The binding cannot come back on its own (the package was replaced): bind again.
            override fun onBindingDied(name: ComponentName?) = guarded("voice service binding died") { if (bound) rebind() }

            // The service handed out no binder: the intent did not match. Nothing will connect.
            override fun onNullBinding(name: ComponentName?) =
                guarded("voice service null binding") {
                    Log.w(TAG, "the voice service returned no binder")
                    unbind()
                    onLink(PlantLink.UNBOUND)
                }
        }

    // Main: a new binder, so a new generation and a new listener. The attach is the service's signer check of
    // ATAK; a refusal there unbinds. The service refuses every other call until the attach returns, so the binder
    // is published only then: a call made meanwhile is dropped, and the ATTACHED re-send restores can-talk.
    private fun connected(service: IBinder?) {
        if (!bound) return
        val p = IVoicePlant.Stub.asInterface(service) ?: return
        // The old binder after a rebind: the old service outlived the unbind, as something else holds its record.
        if (service === replaced) Log.e(TAG, "AUDIT service_record_held") else replaced = null
        val gen = ++bindGen
        armSent = false // nothing armed in this generation yet
        armFailed = false
        val token =
            try {
                p.attach(wrap(Listener(gen)))
            } catch (e: SecurityException) {
                refused(gen)
                return
            } catch (e: RemoteException) {
                lost() // the service died before the attach; it connects again when it restarts
                return
            }
        plant = p
        armToken = token
        onLink(PlantLink.ATTACHED)
    }

    // Main: the service's process is gone; the next connect starts a new generation. The platform restarts the
    // service under its old record, whose age still counts from the bind.
    private fun lost() {
        plant = null
        armToken = null
        bindGen++
        onLink(PlantLink.UNBOUND)
    }

    // Main: a new binding, so a new service record once nothing else holds the old one; ATTACHED follows its attach.
    private fun rebind() {
        replaced = plant?.asBinder()
        unbind()
        onLink(PlantLink.UNBOUND)
        bind()
    }

    // Any thread: the service refused this generation. On main, unless a newer generation came first, it logs one
    // AUDIT line and unbinds; the unbind ends the generation, so the refusals of calls still in flight log nothing.
    private fun refused(gen: Int) {
        onMain(gen) {
            Log.e(TAG, "AUDIT service_refused")
            unbind()
            onLink(PlantLink.REFUSED)
        }
    }

    // Runs [block] on main if [gen] is still the current generation there.
    private fun onMain(
        gen: Int,
        block: () -> Unit,
    ) {
        post(guardedTask("voice service event") { if (gen == bindGen) block() })
    }

    /** The callbacks of one generation; every one is dropped once a newer bind exists (plan §11.3). */
    private inner class Listener(
        private val gen: Int,
    ) : IVoiceListener {
        override fun onTx(
            opus: ByteArray?,
            last: Boolean,
        ) = guarded("voice frame") { if (gen == bindGen && opus != null) this@PlantClient.onTx(opus, last) }

        // A transmission shows the service armed after all.
        override fun onPtt(state: Int) {
            if (gen == bindGen) guarded("key-up") { keying(state) }
            if (state == IVoiceListener.PTT_PRIMING) return
            event {
                if (state == IVoiceListener.PTT_PERMIT || state == IVoiceListener.PTT_TALKING) armFailed = false
                this@PlantClient.onPtt(state)
            }
        }

        override fun onPttDevice(
            name: String?,
            address: String?,
            connected: Boolean,
        ) = event { onDevice(name, address, connected) }

        // The pane shows a refused arm as a refused press: either way ATAK's next focus restores PTT.
        override fun onFault(code: Int) =
            event {
                val refused = code == IVoiceListener.FAULT_ARM_REFUSED
                if (refused) armFailed = true
                this@PlantClient.onFault(if (refused) IVoiceListener.FAULT_NOT_FOREGROUND else code)
            }

        override fun onVox(state: Int) =
            event { if (state in IVoiceListener.VOX_OFF..IVoiceListener.VOX_PAUSED_USER) this@PlantClient.onVox(state) }

        // Only the binder that wraps this listener crosses the process boundary.
        override fun asBinder(): IBinder? = null

        private fun event(block: () -> Unit) {
            if (gen == bindGen) onMain(gen, block)
        }
    }

    companion object {
        /**
         * The production client: ATAK's [atak] context binds (the caller must be ATAK's UID) with BIND_AUTO_CREATE
         * only, so the service inherits none of ATAK's capabilities, and arms it. [pins] are hex SHA-256 digests of
         * the service's signing certificate.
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
            keying: (Int) -> Unit,
            onVox: (Int) -> Unit = {},
        ): PlantClient {
            val pm = atak.packageManager
            return PlantClient(
                pkg = pkg,
                pins = pins.map(::sha256Of),
                signedBy = { p, sha256 -> pm.hasSigningCertificate(p, sha256, PackageManager.CERT_INPUT_SHA256) },
                bindService = { c -> atak.bindService(plantIntent(pkg), c, Context.BIND_AUTO_CREATE) },
                unbindService = { c -> atak.unbindService(c) },
                startForegroundService = { token -> atak.startForegroundService(armIntent(pkg, token)) },
                micGranted = { pm.checkPermission(Manifest.permission.RECORD_AUDIO, pkg) == PackageManager.PERMISSION_GRANTED },
                now = SystemClock::elapsedRealtime,
                post = post,
                onLink = onLink,
                onTx = onTx,
                onPtt = onPtt,
                onDevice = onDevice,
                onFault = onFault,
                keying = keying,
                onVox = onVox,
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

    override fun onVox(state: Int) = l.onVox(state)
}
