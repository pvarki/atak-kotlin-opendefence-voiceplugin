// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.atak.plugins.impl.PluginLayoutInflater
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.VoiceState

/**
 * The plugin's pane (plan §7 S9 commit 6, §11.6): the voice status, the audio service's state and faults, the
 * current talkers, the PTT state, the on-screen PTT, and the enterable nets by full path, each a button that joins
 * it. "Allow microphone" shows on FAULT_MIC_PERMISSION and starts the service's permission activity. A net the
 * user asked for that the server does not let them in shows as "No access to <path>".
 *
 * Main thread only. Every text goes through TextView.setText(String): plain text, never HTML (P7); server text
 * arrives cleaned by the core. [ptt] gets true on the press and false on the release, once each. Only lifting the
 * finger releases it: the PTT sits outside the pane's ScrollView, and on the press it asks every ancestor, ATAK's
 * pane container too, not to take the gesture over. A pane that closes or hides during a press releases it
 * ([release]).
 */
internal class VoicePane(
    private val context: Context,
    private val join: (path: String) -> Unit,
    private val ptt: (down: Boolean) -> Unit,
    askPermission: () -> Unit,
) {
    val view: View = PluginLayoutInflater.inflate(context, R.layout.pane, null)
    private val status: TextView = view.findViewById(R.id.voice_status)
    private val audio: TextView = view.findViewById(R.id.audio_status)
    private val allowMic: Button = view.findViewById(R.id.allow_microphone)
    private val talker: TextView = view.findViewById(R.id.talker)
    private val pttState: TextView = view.findViewById(R.id.ptt_state)
    private val pttButton = PttButton(context)
    private val netReason: TextView = view.findViewById(R.id.net_reason)
    private val nets: LinearLayout = view.findViewById(R.id.nets)
    private var shownNets: List<String>? = null
    private var shownPath: String? = null
    private var pressed = false

    init {
        pttButton.setText(context.getString(R.string.ptt))
        pttButton.minHeight = (PTT_MIN_HEIGHT_DP * context.resources.displayMetrics.density).toInt()
        view.findViewById<FrameLayout>(R.id.ptt_slot).addView(
            pttButton,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        allowMic.setOnClickListener(
            object : View.OnClickListener {
                override fun onClick(v: View) = guarded("allow microphone") { askPermission() }
            },
        )
        pttButton.setOnTouchListener(
            object : View.OnTouchListener {
                override fun onTouch(
                    v: View,
                    event: MotionEvent,
                ): Boolean {
                    guarded("ptt") {
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                v.parent?.requestDisallowInterceptTouchEvent(true) // a drift is no scroll
                                press()
                            }

                            MotionEvent.ACTION_UP -> {
                                release()
                                v.performClick()
                            }

                            MotionEvent.ACTION_CANCEL -> {
                                release()
                            }
                        }
                    }
                    return true
                }
            },
        )
    }

    /** Ends a press in progress: the pane closed or hid, or the plugin stops. */
    fun release() {
        if (!pressed) return
        pressed = false
        ptt(false)
    }

    private fun press() {
        if (pressed) return
        pressed = true
        ptt(true)
    }

    /**
     * [voiceStatus] is the link line root A built; [voice] the client's last snapshot (null without a client),
     * [plant] the service's state, [pttCode] its last PTT state, [fault] its last fault (0 for none) and [wanted]
     * the net the user last joined (null for none).
     */
    fun render(
        voiceStatus: String,
        voice: VoiceState?,
        plant: PlantLink,
        pttCode: Int,
        fault: Int,
        wanted: String?,
    ) {
        status.setText(voiceStatus)
        audio.setText(audioText(plant, fault))
        allowMic.visibility = if (plant == PlantLink.ATTACHED && fault == IVoiceListener.FAULT_MIC_PERMISSION) View.VISIBLE else View.GONE
        talker.setText(
            voice
                ?.talkers
                ?.takeIf { it.isNotEmpty() }
                ?.let { context.getString(R.string.talking, it.joinToString(", ")) }
                .orEmpty(),
        )
        pttState.setText(pttText(pttCode, voice))
        pttButton.isEnabled = plant == PlantLink.ATTACHED
        if (plant != PlantLink.ATTACHED) release()
        netReason.setText(noAccess(voice, wanted)?.let { context.getString(R.string.net_no_access, it) }.orEmpty())
        renderNets(
            voice
                ?.nets
                .orEmpty()
                .filter { it.enter }
                .map { it.path },
            voice?.currentPath,
        )
    }

    private fun audioText(
        plant: PlantLink,
        fault: Int,
    ): String =
        when (plant) {
            PlantLink.UNBOUND -> {
                context.getString(R.string.audio_unbound)
            }

            PlantLink.UNTRUSTED -> {
                context.getString(R.string.audio_untrusted)
            }

            PlantLink.REFUSED -> {
                context.getString(R.string.audio_refused)
            }

            PlantLink.ATTACHED -> {
                when (fault) {
                    IVoiceListener.FAULT_MIC_PERMISSION -> context.getString(R.string.fault_mic_permission)
                    IVoiceListener.FAULT_NOT_FOREGROUND -> context.getString(R.string.fault_not_foreground)
                    IVoiceListener.FAULT_CAPTURE -> context.getString(R.string.fault_capture)
                    IVoiceListener.FAULT_BLUETOOTH_OFF -> context.getString(R.string.fault_bluetooth_off)
                    else -> ""
                }
            }
        }

    // A denial names its cause when can-talk is false (plan §11.6): no link, the root ("no net"), or no Speak in the
    // joined net. With can-talk true the service denied for its own reason, which the fault line carries.
    private fun pttText(
        code: Int,
        voice: VoiceState?,
    ): String =
        when (code) {
            IVoiceListener.PTT_PERMIT, IVoiceListener.PTT_TALKING -> {
                context.getString(R.string.ptt_talking)
            }

            IVoiceListener.PTT_TIMEOUT_WARNING -> {
                context.getString(R.string.ptt_timeout_warning)
            }

            IVoiceListener.PTT_DENIED -> {
                context.getString(
                    when {
                        voice?.link != Link.SYNCED -> R.string.ptt_denied_not_connected
                        voice.currentPath == null -> R.string.ptt_denied_no_net
                        !voice.canSpeak -> R.string.ptt_denied_no_speak
                        else -> R.string.ptt_denied
                    },
                )
            }

            else -> {
                ""
            }
        }

    // The net the user asked for, while connected but not in it and it is gone or blocked (plan §11.6: denied,
    // full, moved to the root, listener removed). The core blocks such a path until a flush and keeps the request.
    private fun noAccess(
        voice: VoiceState?,
        wanted: String?,
    ): String? =
        wanted?.takeIf { path ->
            voice?.link == Link.SYNCED && path != voice.currentPath && voice.nets.none { it.path == path && it.enter }
        }

    // One button per enterable net, by full path; the joined one is disabled. Rebuilt only when the list or the
    // joined net changed.
    private fun renderNets(
        paths: List<String>,
        current: String?,
    ) {
        if (paths == shownNets && current == shownPath) return
        shownNets = paths
        shownPath = current
        nets.removeAllViews()
        if (paths.isEmpty()) {
            nets.addView(TextView(context).apply { setText(context.getString(R.string.nets_none)) })
            return
        }
        for (path in paths) {
            val row = Button(context)
            row.setText(path)
            row.isAllCaps = false
            row.isEnabled = path != current
            row.setOnClickListener(
                object : View.OnClickListener {
                    override fun onClick(v: View) = guarded("join") { join(path) }
                },
            )
            nets.addView(row)
        }
    }

    /**
     * The PTT is a hold, not a click: the touch listener drives it, and reports the release as a click so that
     * accessibility services see one. An accessibility click alone cannot hold the button, so it transmits nothing.
     */
    private class PttButton(
        context: Context,
    ) : Button(context) {
        override fun performClick(): Boolean = super.performClick()
    }

    private companion object {
        const val PTT_MIN_HEIGHT_DP = 96
    }
}
