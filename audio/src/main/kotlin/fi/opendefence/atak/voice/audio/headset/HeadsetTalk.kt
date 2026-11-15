package fi.opendefence.atak.voice.audio.headset

import android.bluetooth.BluetoothAssignedNumbers
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import java.util.concurrent.Executor

/** The vendor command a headset's talk button sends over HFP: `AT+XEVENT=TALK,1` at the press, `TALK,0` at the release. */
internal const val XEVENT = "+XEVENT"

private const val TALK = "TALK"

/**
 * A headset vendor event as a PTT edge: true for `+XEVENT=TALK,1`, false for `TALK,0`, null for anything else. The
 * platform splits the arguments at commas and hands numbers over as Integers, so each is read as text.
 */
internal fun talkEdge(
    command: String?,
    args: Array<*>?,
): Boolean? {
    if (command != XEVENT || args == null || args.size < 2 || args[0]?.toString() != TALK) return null
    return when (args[1]?.toString()) {
        "1" -> true
        "0" -> false
        else -> null
    }
}

/**
 * A Bluetooth headset's talk button as a PTT input: the HFP vendor event `+XEVENT=TALK,1/0`, which the platform's
 * Bluetooth app broadcasts as ACTION_VENDOR_SPECIFIC_HEADSET_EVENT. That broadcast is protected, so only the platform
 * sends it, and receiving it needs BLUETOOTH_CONNECT: without the grant nothing arrives and nothing breaks. The press
 * and the release come at the button's own edges, so a hold talks for as long as it is held.
 *
 * The receiver ([open]) exists only while the plugin's setting is [on] and the service is [armed]; every attach's end
 * turns the setting off. A press while a phone call rings or runs ([inCall]) is ignored: the call holds the headset's
 * microphone. A headset's link going down, the receiver going away, and an event of a closed receiver release a held
 * press. No app can forge the event; any connected headset that sends it can press once the user turned the setting
 * on. Audio thread; the receiver posts there.
 */
internal class HeadsetTalk(
    private val inCall: () -> Boolean,
    private val armed: () -> Boolean,
    private val open: (HeadsetTalk, id: Int) -> () -> Unit,
    private val key: (down: Boolean) -> Unit,
) {
    private var on = false
    private var close: (() -> Unit)? = null
    private var id = 0
    private var held = false

    /** The plugin's setting, from the binder; every attach's end turns it off. */
    fun setting(on: Boolean) {
        this.on = on
        evaluate()
    }

    /** The setting or the arm may have changed: the receiver follows. */
    fun evaluate() {
        val wanted = on && armed()
        if (wanted && close == null) {
            close = open(this, ++id)
            Log.i(TAG, "headset talk add id=$id")
        } else if (!wanted && close != null) {
            close?.invoke()
            close = null
            Log.i(TAG, "headset talk remove id=$id")
            releaseHeld()
        }
    }

    /** An edge that receiver [id] heard; a closed receiver's do nothing. */
    fun edge(
        id: Int,
        down: Boolean,
    ) {
        if (id != this.id || close == null) return
        val call = down && inCall()
        // A headset sends a release as it connects: an up edge with nothing held changes nothing, and is not logged.
        if (down || held) Log.i(TAG, "headset talk down=${down.bit} taken=${(!call).bit}")
        if (call) return
        if (down) {
            if (held) return
            held = true
            key(true)
        } else {
            releaseHeld()
        }
    }

    /** Receiver [id] heard a headset's link go down: a held press ends. */
    fun linkLost(id: Int) {
        if (id != this.id) return
        Log.i(TAG, "headset talk link lost held=${held.bit}")
        releaseHeld()
    }

    private fun releaseHeld() {
        if (!held) return
        held = false
        key(false)
    }

    private val Boolean.bit get() = if (this) 1 else 0

    companion object {
        /** On the platform: the receiver runs on the main thread and posts to [audio]. */
        fun create(
            context: Context,
            audio: Executor,
            armed: () -> Boolean,
            key: (down: Boolean) -> Unit,
        ): HeadsetTalk {
            val am = checkNotNull(context.getSystemService(AudioManager::class.java))
            return HeadsetTalk(
                inCall = { am.mode == AudioManager.MODE_RINGTONE || am.mode == AudioManager.MODE_IN_CALL },
                armed = armed,
                open = { talk, id ->
                    val receiver =
                        object : BroadcastReceiver() {
                            override fun onReceive(
                                c: Context,
                                intent: Intent,
                            ) {
                                if (intent.action == BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED) {
                                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
                                    if (state != BluetoothProfile.STATE_CONNECTED) audio.execute { talk.linkLost(id) }
                                    return
                                }
                                val down =
                                    talkEdge(
                                        intent.getStringExtra(BluetoothHeadset.EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_CMD),
                                        argsOf(intent),
                                    ) ?: return
                                audio.execute { talk.edge(id, down) }
                            }
                        }
                    // Both are protected broadcasts from the Bluetooth app (uid bluetooth, not system): an unexported
                    // receiver hears only system, root and its own uid, so from API 33 it is exported, as BtAudioPolicy's.
                    val filter = IntentFilter(BluetoothHeadset.ACTION_VENDOR_SPECIFIC_HEADSET_EVENT)
                    filter.addCategory(
                        "${BluetoothHeadset.VENDOR_SPECIFIC_HEADSET_EVENT_COMPANY_ID_CATEGORY}.${BluetoothAssignedNumbers.PLANTRONICS}",
                    )
                    filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                    } else {
                        context.registerReceiver(receiver, filter)
                    }
                    val stop: () -> Unit = { context.unregisterReceiver(receiver) }
                    stop
                },
                key = key,
            )
        }
    }
}

private fun argsOf(intent: Intent): Array<*>? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        intent.getSerializableExtra(BluetoothHeadset.EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_ARGS, Array<Any>::class.java)
    } else {
        @Suppress("DEPRECATION") // the typed form exists from API 33
        intent.getSerializableExtra(BluetoothHeadset.EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_ARGS) as? Array<*>
    }
