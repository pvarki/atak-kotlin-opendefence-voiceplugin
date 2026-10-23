// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.atakmap.android.ipc.AtakBroadcast

/**
 * Carries [OdMainBar] over AtakBroadcast, ATAK's bus inside its own process, never as an Android system broadcast: one
 * receiver for the three actions Voice takes, and the messages Voice sends. It holds no state and decides nothing;
 * [OdMainBar] checks every message. It needs ATAK, so no unit test covers it.
 *
 * AtakBroadcast documents only that a send is asynchronous, so the receiver relies on no delivery thread. It only
 * posts one guarded task to main, in the order the messages came (ODMain's tap before the DISCOVER it sends with it),
 * and the task reads the extras that [OdMainBar] asks for, one at a time with getStringExtra. Nothing here walks the
 * extras, asks for a Parcelable or Serializable one, or logs a message: on a hostile Bundle getStringExtra throws
 * inside the guard, which costs that message and a type-only log line. On Android 12 and 12L, though, the first
 * getStringExtra deserializes every value in the Bundle, so a Serializable that is slow to read can stall main into an
 * ANR, which no guard stops. ATAKActivity's read of the intent that carried the message, and every other receiver on
 * ATAK's bus, already have the same exposure. Android 13 and later never deserialize a value through getStringExtra.
 */
internal class OdMainLink(
    icon: String,
    ver: String,
    private val post: (Runnable) -> Unit,
    open: () -> Unit,
) {
    private val bar = OdMainBar(icon, ver, ::broadcast, open)

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context?,
                intent: Intent?,
            ) = guarded("odmain") {
                val message = intent ?: return@guarded
                post(guardedTask("odmain") { bar.received(message.action.orEmpty(), message::getStringExtra) })
            }
        }

    /** The receiver first, then the PING: a reply that comes at once finds it registered. */
    fun start() {
        val filter =
            AtakBroadcast
                .DocumentedIntentFilter(OdMainBar.PING_RESULT, "ODMain answers Voice's PING")
                .addAction(OdMainBar.DISCOVER, "ODMain asks its family plugins to offer again")
                .addAction(OdMainBar.BAR_TAP, "The user tapped Voice on ODMain's thumb bar")
        AtakBroadcast.getInstance().registerReceiver(receiver, filter)
        bar.start()
    }

    /** The button goes, then the receiver: each step guarded, so a withdrawal that throws still unregisters. */
    fun stop() {
        guarded("odmain withdraw") { bar.stop() }
        guarded("odmain unregister") { AtakBroadcast.getInstance().unregisterReceiver(receiver) }
    }

    private fun broadcast(
        action: String,
        extras: Map<String, String>,
    ) {
        val intent = Intent(action)
        extras.forEach { (name, value) -> intent.putExtra(name, value) }
        AtakBroadcast.getInstance().sendBroadcast(intent)
    }
}
