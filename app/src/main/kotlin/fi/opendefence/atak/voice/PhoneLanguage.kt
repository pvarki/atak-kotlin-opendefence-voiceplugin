package fi.opendefence.atak.voice

import android.app.LocaleManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import android.view.LayoutInflater

/**
 * The plugin's context in the phone's language.
 *
 * ATAK makes the plugin's context from its own configuration, and ATAK keeps its app language at en-US ahead of the
 * phone's ([en_US, fi_FI] on a Finnish phone). Android counts default resources as English, so that list always
 * picks them and values-fi never shows. This context takes the phone's locales instead and keeps everything else of
 * ATAK's: the same plugin resources, overriding only the locale, and ATAK's plugin context underneath, so the plugin's
 * class loader stays the one ATAK loaded it with.
 *
 * Its resources, assets and theme come from the localized resources, and a layout inflater taken from it inflates
 * through it, so layouts, styles and strings resolve in the phone's language. The locale is read once, when the
 * plugin starts: a language changed while ATAK runs shows after the plugin's next start. Other configuration
 * changes (orientation, size, night mode) still reach these resources, as only the locale is overridden.
 */
internal class PhoneLanguage private constructor(
    plugin: Context,
    private val localized: Resources,
) : ContextWrapper(plugin) {
    private val theme: Resources.Theme = localized.newTheme().apply { setTo(plugin.theme) }

    override fun getResources(): Resources = localized

    override fun getAssets(): AssetManager = localized.assets

    override fun getTheme(): Resources.Theme = theme

    override fun setTheme(resid: Int) = theme.applyStyle(resid, true)

    override fun getSystemService(name: String): Any? =
        super.getSystemService(name).let { if (it is LayoutInflater) it.cloneInContext(this) else it }

    companion object {
        /** [plugin], ATAK's plugin context, with the phone's locales. */
        fun of(plugin: Context): Context {
            val phone = Configuration().apply { setLocales(phoneLocales(plugin)) }
            return PhoneLanguage(plugin, plugin.createConfigurationContext(phone).resources)
        }

        /**
         * The phone's own locales. From Android 13 ATAK's app language overrides even the system resources in ATAK's
         * process, so only LocaleManager still tells the phone's; before 13 there are no app languages to override.
         */
        private fun phoneLocales(plugin: Context): LocaleList =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                plugin.getSystemService(LocaleManager::class.java).systemLocales
            } else {
                Resources.getSystem().configuration.locales
            }
    }
}
