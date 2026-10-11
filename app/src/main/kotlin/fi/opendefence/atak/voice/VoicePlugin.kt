// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import android.content.Context
import android.graphics.drawable.Drawable
import com.atak.plugins.impl.PluginContextProvider
import com.atak.plugins.impl.PluginLayoutInflater
import fi.opendefence.atak.voice.core.PluginLog
import gov.tak.api.commons.graphics.Bitmap
import gov.tak.api.plugin.IPlugin
import gov.tak.api.plugin.IServiceController
import gov.tak.api.ui.IHostUIService
import gov.tak.api.ui.Pane
import gov.tak.api.ui.PaneBuilder
import gov.tak.api.ui.ToolbarItem
import gov.tak.api.ui.ToolbarItemAdapter
import gov.tak.platform.marshal.MarshalManager

/**
 * The plugin's composition root. ATAK creates it from assets/plugin.xml;
 * whatever onStart registers, onStop unregisters.
 */
class VoicePlugin(
    services: IServiceController,
) : IPlugin {
    private val context: Context =
        requireNotNull(services.getService(PluginContextProvider::class.java))
            .pluginContext
            .apply { setTheme(R.style.PluginTheme) }
    private val ui: IHostUIService? = services.getService(IHostUIService::class.java)
    private val log = PluginLog(TAG)
    private var pane: Pane? = null

    private val toolbarItem =
        ToolbarItem
            .Builder(
                context.getString(R.string.app_name),
                MarshalManager.marshal(context.getDrawable(R.drawable.ic_plugin), Drawable::class.java, Bitmap::class.java),
            ).setIdentifier(context.packageName) // stable, so ATAK keeps the user's toolbar layout
            .setListener(
                // An object, not a SAM lambda: lambdas break in release builds.
                object : ToolbarItemAdapter() {
                    override fun onClick(item: ToolbarItem) = showPane()
                },
            ).build()

    override fun onStart() {
        ui?.addToolbarItem(toolbarItem)
        log.info("started")
    }

    override fun onStop() {
        pane?.let { ui?.closePane(it) }
        pane = null
        ui?.removeToolbarItem(toolbarItem)
        log.info("stopped")
    }

    private fun showPane() {
        val host = ui ?: return
        val shown =
            pane ?: PaneBuilder(PluginLayoutInflater.inflate(context, R.layout.pane, null))
                .setMetaValue(Pane.RELATIVE_LOCATION, Pane.Location.Default)
                .setMetaValue(Pane.PREFERRED_WIDTH_RATIO, 0.5)
                .setMetaValue(Pane.PREFERRED_HEIGHT_RATIO, 0.5)
                .build()
                .also { pane = it }
        if (!host.isPaneVisible(shown)) host.showPane(shown, null)
    }

    private companion object {
        const val TAG = "ODVoice"
    }
}
