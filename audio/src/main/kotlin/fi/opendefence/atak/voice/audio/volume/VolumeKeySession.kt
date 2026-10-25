// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.volume

import android.content.Context
import android.media.AudioManager
import android.media.AudioManager.ADJUST_LOWER
import android.media.AudioManager.ADJUST_RAISE
import android.media.AudioManager.ADJUST_SAME
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import java.util.concurrent.Executor

/** The caller [VolumeKeySession.adjust] gets when the session cannot name one: never the system. */
internal const val UNKNOWN_UID = -1

/**
 * Volume up as a PTT key outside ATAK's window (VOICE-ROADMAP M11, D10): with the phone locked, or another app in front.
 * A media session that fakes a remote playback takes the volume keys there: a framework MediaSession with
 * setPlaybackToRemote over a relative VolumeProvider, in STATE_PLAYING. While it exists, the volume keys change no
 * volume in any app, and media buttons that reach it do nothing. Whether a phone sends +1 at the press and 0 at the
 * release, under the system's uid, only a device shows.
 *
 * It exists only while the plugin's setting is [on] (the user's "Volume-up PTT" with ATAK's window not in front; in
 * front, ATAK's own key events carry volume up), the service is [armed], and no phone call rings or runs ([inCall]:
 * the call's volume keys stay the call's). While the setting is on and the service armed, a mode listener ([watch])
 * evaluates again, and each adjustment checks the call again. Going away ([open]'s release) also releases a held
 * press: at a call, disarm, the setting going off and the attach's end.
 *
 * [adjust] drops any caller but the system's (hardware keys come from it), through [foreign], a rate-limited AUDIT
 * `volume_key_foreign uid=<n>`. From the system, +1 is a press ([key] true; repeats ignored), 0 after it the release
 * ([key] false), and -1 lowers voice's volume one step ([lower]). INFO lines, numbers only, trace the session's adds
 * and removes with the state that decided them, and each adjustment with its direction, caller and whether it was
 * taken.
 *
 * Security (D10): a new input that can key the microphone while ATAK is not in front, the screen off included. The uid
 * filter stops only callers that name themselves: any installed app, with no permission, can hand its own window a
 * volume key, which the framework code in that app passes on as the system's (AOSP PhoneWindow.onKeyDown, then
 * MediaSessionRecord.adjustVolume), so the session sees uid 1000 and cannot tell it from a press. Any app can so key
 * the microphone for as long as the session exists: the setting on and ATAK not in front. The owner accepted this on
 * 2026-10-25, as a forged press sends only to our own server and the user's net: what remains is that the net hears
 * the room, and that presses repeated past PTT's 30 s cap can fill the net. The microphone indicator shows it.
 *
 * Every call runs on the audio thread; the platform's callbacks post here.
 */
internal class VolumeKeySession(
    private val inCall: () -> Boolean,
    private val armed: () -> Boolean,
    private val watch: (VolumeKeySession) -> () -> Unit,
    private val open: (VolumeKeySession, id: Int) -> () -> Unit,
    private val key: (down: Boolean) -> Unit,
    private val lower: () -> Unit,
    private val foreign: (uid: Int) -> Unit,
) {
    private var on = false
    private var unwatch: (() -> Unit)? = null
    private var close: (() -> Unit)? = null
    private var id = 0
    private var held = false

    /** The plugin's setting, from the binder; every attach's end turns it off. */
    fun setting(on: Boolean) {
        this.on = on
        evaluate()
    }

    /** The setting, the arm or the call may have changed: the listener and the session follow. */
    fun evaluate() {
        val armed = armed()
        val wanted = on && armed
        if (wanted && unwatch == null) unwatch = watch(this)
        if (!wanted) {
            unwatch?.invoke()
            unwatch = null
        }
        val call = inCall()
        if (wanted && !call) {
            if (close != null) return
            close = open(this, ++id)
            Log.i(TAG, "volume session add id=$id")
        } else if (close != null) {
            close?.invoke()
            close = null
            Log.i(TAG, "volume session remove id=$id on=${on.bit} armed=${armed.bit} call=${call.bit}")
            releaseHeld()
        }
    }

    /** A volume adjustment that session [id] received from [uid]; a released session's do nothing. */
    fun adjust(
        id: Int,
        direction: Int,
        uid: Int,
    ) {
        val system = uid == Process.SYSTEM_UID
        val current = id == this.id && close != null
        val call = system && current && inCall()
        Log.i(TAG, "volume adjust dir=$direction uid=$uid taken=${(system && current && !call).bit}")
        if (!system) {
            foreign(uid)
            return
        }
        if (call) evaluate() // a call the mode listener did not report yet
        if (!current || call) return
        when (direction) {
            ADJUST_RAISE -> pressOnce()
            ADJUST_SAME -> releaseHeld()
            ADJUST_LOWER -> lower()
        }
    }

    private fun pressOnce() {
        if (held) return
        held = true
        key(true)
    }

    private fun releaseHeld() {
        if (!held) return
        held = false
        key(false)
    }

    private val Boolean.bit get() = if (this) 1 else 0

    companion object {
        /** On the platform: the mode listener runs on [audio], the session's callbacks on the main thread, posting there. */
        fun create(
            context: Context,
            audio: Executor,
            armed: () -> Boolean,
            key: (down: Boolean) -> Unit,
            lower: () -> Unit,
            foreign: (uid: Int) -> Unit,
        ): VolumeKeySession {
            val am = checkNotNull(context.getSystemService(AudioManager::class.java))
            val main = Handler(Looper.getMainLooper())
            return VolumeKeySession(
                // Not MODE_IN_COMMUNICATION: VOX on a Bluetooth headset holds that mode itself.
                inCall = { am.mode == AudioManager.MODE_RINGTONE || am.mode == AudioManager.MODE_IN_CALL },
                armed = armed,
                watch = { keys ->
                    val mode = AudioManager.OnModeChangedListener { keys.evaluate() }
                    am.addOnModeChangedListener(audio, mode)
                    val stop: () -> Unit = { am.removeOnModeChangedListener(mode) }
                    stop
                },
                open = { keys, id ->
                    val session = MediaSession(context, "odvoice-volume-key")
                    val volume =
                        object : VolumeProvider(VOLUME_CONTROL_RELATIVE, 1, 0) {
                            override fun onAdjustVolume(direction: Int) {
                                // Valid only inside a session callback: anything else throws, and leaves the caller unknown.
                                val uid = runCatching { session.currentControllerInfo.uid }.getOrDefault(UNKNOWN_UID)
                                audio.execute { keys.adjust(id, direction, uid) }
                            }
                        }
                    session.setCallback(object : MediaSession.Callback() {}, main)
                    session.setPlaybackToRemote(volume)
                    session.setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_PLAYING, 0, 1f).build())
                    session.isActive = true
                    val close: () -> Unit = { session.release() }
                    close
                },
                key = key,
                lower = lower,
                foreign = foreign,
            )
        }
    }
}
