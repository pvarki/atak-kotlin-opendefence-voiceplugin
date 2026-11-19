package fi.opendefence.atak.voice.audio.service

import android.Manifest
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import fi.opendefence.atak.voice.audio.BuildConfig
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant
import fi.opendefence.atak.voice.audio.ipc.PLANT_SERVICE
import fi.opendefence.atak.voice.audio.ipc.armIntent
import fi.opendefence.atak.voice.audio.ipc.plantIntent
import org.junit.Assume.assumeFalse
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** How long a test waits for the service. */
internal const val WAIT_MS = 3_000L

/** The instrumentation argument of the run without RECORD_AUDIO (README, Device tests). */
private const val NO_MIC_ARGUMENT = "noMic"

/**
 * True in the run without RECORD_AUDIO: only that run's cases run, on a fresh install. A revoke kills the test
 * process, so they cannot share a run with the cases that grant it.
 */
internal fun noMicRun(): Boolean = InstrumentationRegistry.getArguments().getString(NO_MIC_ARGUMENT) == "true"

/** The instrumentation argument that -PreleaseCandidateTest=true passes: the SDK development key's digest. */
private const val SDK_KEY_ARGUMENT = "sdkKeySha256"

/** The SDK development key's digest in the release-candidate run (README, Device tests, run 5); null otherwise. */
internal fun sdkKeyArgument(): String? = InstrumentationRegistry.getArguments().getString(SDK_KEY_ARGUMENT)

/**
 * True in the release-candidate run: the release build type, or the argument that only its switch passes. Either
 * one alone makes that run's case fail rather than skip.
 */
internal fun releaseCandidateRun(): Boolean = BuildConfig.BUILD_TYPE == "release" || sdkKeyArgument() != null

/**
 * The real VoiceService, bound from the test APK the way the plugin binds it: with plantIntent, unless a test binds
 * another intent.
 * The service runs in this process, but GatedStub hands no caller the local object, so every call goes through
 * the gate as a cross-process call would. Unbinds whatever it bound in [close].
 */
internal class ServiceRig : AutoCloseable {
    val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val connections = mutableListOf<Connection>()

    /**
     * True when this test APK passes the build's gate: signed with a pinned ATAK signer (the takDebugKey settings)
     * and its package allowed, in debug.
     */
    val pinned: Boolean =
        CallerGate
            .create(
                context,
                CallerGate.pins(BuildConfig.ATAK_SIGNERS),
                BuildConfig.ATAK_PACKAGES,
                RejectionLog(SystemClock::elapsedRealtime),
            ).mayAttach(Process.myUid())

    /** True when this test APK is signed with the certificate of SHA-256 digest [sha256], in apksigner's form. */
    fun signedWith(sha256: String): Boolean =
        context.packageManager.hasSigningCertificate(
            Process.myUid(),
            CallerGate.pins(arrayOf(sha256)).single(),
            PackageManager.CERT_INPUT_SHA256,
        )

    val micGranted: Boolean
        get() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * Grants RECORD_AUDIO to the test APK, whose process holds the service, as the shell would: AGP installs the test
     * APK without runtime permissions. A grant keeps the process running. Skipped in the run without RECORD_AUDIO.
     */
    fun grantMic() {
        assumeFalse("the noMic run keeps RECORD_AUDIO ungranted", noMicRun())
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName,
            Manifest.permission.RECORD_AUDIO,
        )
        check(micGranted) { "RECORD_AUDIO was not granted" }
    }

    /** True while any app records: the service's capture shows up here. */
    val recording: Boolean
        get() = checkNotNull(context.getSystemService(AudioManager::class.java)).activeRecordingConfigurations.isNotEmpty()

    inner class Connection : ServiceConnection {
        private val bound = LinkedBlockingQueue<IBinder>()

        override fun onServiceConnected(
            name: ComponentName,
            service: IBinder,
        ) {
            bound += service
        }

        override fun onServiceDisconnected(name: ComponentName) = Unit

        fun await(ms: Long = WAIT_MS): IVoicePlant? = bound.poll(ms, TimeUnit.MILLISECONDS)?.let { IVoicePlant.Stub.asInterface(it) }

        fun unbind() {
            if (connections.remove(this)) context.unbindService(this)
        }
    }

    fun intent(): Intent = plantIntent(context.packageName)

    /** A new client of the service, as the plugin or a second app would be. */
    fun bind(
        flags: Int = Context.BIND_AUTO_CREATE,
        intent: Intent = intent(),
    ): Connection {
        val c = Connection()
        check(context.bindService(intent, c, flags)) { "the service did not bind" }
        connections += c
        return c
    }

    /**
     * The plugin's arm with an attach's [token], from this test process: an instrumentation may start a microphone
     * foreground service. Returns once the service runs in the foreground.
     */
    fun arm(token: ByteArray?) {
        context.startForegroundService(armIntent(context.packageName, checkNotNull(token) { "the attach gave no arm token" }))
        check(within { foreground() }) { "the arm did not put the service in the foreground" }
    }

    /** True while the platform holds the service in the foreground. */
    fun foreground(): Boolean = services().any { it.foreground }

    /** True while the platform holds any instance of the service: bound, started, or not yet destroyed. */
    fun running(): Boolean = services().isNotEmpty()

    // The platform still lists an app's own services to it.
    @Suppress("DEPRECATION")
    private fun services(): List<ActivityManager.RunningServiceInfo> =
        checkNotNull(context.getSystemService(ActivityManager::class.java))
            .getRunningServices(Int.MAX_VALUE)
            .filter { it.service.className == PLANT_SERVICE }

    /** True once [condition] holds, polling until [ms] passed. */
    fun within(
        ms: Long = WAIT_MS,
        condition: () -> Boolean,
    ): Boolean {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            if (condition()) return true
            SystemClock.sleep(50)
        }
        return condition()
    }

    override fun close() = connections.toList().forEach { it.unbind() }

    /**
     * Waits until the service instance this test used is destroyed, after [close]: the next test gets a new one, with
     * none of this one's transmit state (a press's refractory, a press still held, a teardown still running).
     */
    fun awaitStopped() = check(within { !running() }) { "the service outlived the test's unbinds" }
}

/** The plugin's listener, recording what the service reports. */
internal class RecordingListener : IVoiceListener.Stub() {
    val ptt = LinkedBlockingQueue<Int>()
    val faults = LinkedBlockingQueue<Int>()
    val vox = LinkedBlockingQueue<Int>()

    override fun onTx(
        opus: ByteArray?,
        last: Boolean,
    ) = Unit

    override fun onPtt(state: Int) {
        ptt += state
    }

    override fun onPttDevice(
        name: String?,
        address: String?,
        connected: Boolean,
    ) = Unit

    override fun onFault(code: Int) {
        faults += code
    }

    override fun onVox(state: Int) {
        vox += state
    }
}
