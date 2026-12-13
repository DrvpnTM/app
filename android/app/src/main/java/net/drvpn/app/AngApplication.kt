package net.drvpn.app

import android.app.Application
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.work.Configuration
import androidx.work.WorkManager
import net.drvpn.app.AppConfig.ANG_PACKAGE
import net.drvpn.app.handler.AppLocaleManager
import net.drvpn.app.handler.MmkvManager
import net.drvpn.app.handler.SettingsManager
import net.drvpn.app.ui.compose.ThemeManager

class AngApplication : Application() {
    companion object {
        lateinit var application: AngApplication
    }

    /**
     * Attaches the base context to the application.
     * @param base The base context.
     */
    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base?.let(ContextCompat::getContextForLanguage))
        application = this
    }

    private val workManagerConfiguration: Configuration = Configuration.Builder()
        .setDefaultProcessName("${ANG_PACKAGE}:bg")
        .build()

    /**
     * Initializes the application.
     */
    override fun onCreate() {
        super.onCreate()

        MmkvManager.initialize(this)

        // One-time: make the hacker theme the look for existing installs too, not just fresh ones
        // (the default only applies when the key is absent). Users can still switch afterwards.
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_DRVPN_THEME_MIGRATED, false) != true) {
            ThemeManager.setThemeStyle("hacker")
            MmkvManager.encodeSettings(AppConfig.PREF_DRVPN_THEME_MIGRATED, true)
        }

        AppLocaleManager.initialize(this)

        // Initialize WorkManager with the custom configuration
        WorkManager.initialize(this, workManagerConfiguration)

        // Ensure critical preference defaults are present in MMKV early
        SettingsManager.initApp(this)

        // Initialize theme state from MMKV
        ThemeManager.refresh()
    }
}
