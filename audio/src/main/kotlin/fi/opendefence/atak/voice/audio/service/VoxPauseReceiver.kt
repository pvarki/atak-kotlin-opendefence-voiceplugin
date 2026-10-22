// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

internal const val ACTION_VOX_PAUSE = "fi.opendefence.atak.voice.audio.action.VOX_PAUSE"

/** Set by the live voice service, from onCreate until onDestroy: pauses VOX, and can do nothing else. */
@Volatile internal var voxPauseHook: (() -> Unit)? = null

/**
 * The notification's Pause for VOX (VOICE-ROADMAP §1.3). Unexported and without an intent filter, so only the
 * service's own explicit, immutable PendingIntent reaches it; it reads no extras.
 */
class VoxPauseReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action == ACTION_VOX_PAUSE) voxPauseHook?.invoke()
    }
}
