package app.qthrone.mobile.ui

import android.os.Bundle
import android.content.Intent
import android.view.View
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import app.qthrone.mobile.BuildConfig
import app.qthrone.mobile.R
import app.qthrone.mobile.database.DataStore
import app.qthrone.mobile.bg.carrier.VkRelayAccount
import app.qthrone.mobile.ktx.FixedLinearLayoutManager
import app.qthrone.mobile.ktx.confirmAction
import app.qthrone.mobile.ktx.triggerFullRestart
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The settings root: one entry per sub-screen (app.qthrone.mobile.ui.settings, opened by [SettingsFragment]),
 * the backup screen and the reset action.
 */
open class SettingsPreferenceFragment(private val advanced: Boolean = false) : PreferenceFragmentCompat() {

    private var vkAccountPreference: Preference? = null
    private var vkAccountInfo: VkRelayAccount.UiInfo? = null

    override fun onCreateAnimator(transit: Int, enter: Boolean, nextAnim: Int): android.animation.Animator? =
        MobileScreenMotion.create(this, nextAnim)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        listView.layoutManager = FixedLinearLayoutManager(listView)
        app.qthrone.mobile.ui.MobileSettingsStyle.apply(this, view)
    }

    override fun onResume() {
        super.onResume()
        refreshVkAccountSummary()
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.preferenceDataStore = DataStore.configurationStore
        addPreferencesFromResource(if (advanced) R.xml.global_preferences else R.xml.qmobile_settings)
        findPreference<Preference>("qmobileLogs")?.setOnPreferenceClickListener {
            (activity as? MainActivity)?.displayFragment(LogcatFragment())
            true
        }
        findPreference<Preference>("qmobileUpdate")?.setOnPreferenceClickListener { startActivity(android.content.Intent(requireContext(),app.qthrone.mobile.update.UpdateActivity::class.java));true }

        findPreference<Preference>("qmobileVkAccount")?.let { preference ->
            vkAccountPreference = preference
            // Pro exposes VK login together with qWDTT and server management on one screen.
            // Keep the standalone shortcut in Client, where it is the requested quick login entry.
            if (BuildConfig.BUILD_TYPE != "client") preference.isVisible = false
            preference.setOnPreferenceClickListener {
                val info = vkAccountInfo
                val intent = Intent(requireContext(), VkRelayActivity::class.java)
                if (info == null || !info.linked || info.needsRelink) intent.putExtra("login", true)
                startActivity(intent)
                true
            }
        }
        findPreference<Preference>("qmobileVkRelay")?.let { preference ->
            if (BuildConfig.BUILD_TYPE != "client") {
                preference.title = "Аккаунт VK, qWDTT и серверы"
                preference.summary = "Вход VK, автохеши и управление серверами"
            }
        }

        findPreference<Preference>(KEY_BACKUP)!!.setOnPreferenceClickListener {
            (activity as? MainActivity)?.displayFragmentWithId(R.id.nav_tools)
            true
        }


    }

    private fun refreshVkAccountSummary() {
        val preference = vkAccountPreference ?: return
        lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) { VkRelayAccount.uiInfo() }
            if (!isAdded || vkAccountPreference !== preference) return@launch
            vkAccountInfo = info
            preference.summary = when {
                !info.linked -> "Не привязан · нажмите, чтобы войти в VK"
                info.needsRelink -> "Нужно подтвердить привязку VK"
                !info.autoJsTokenReady -> "${info.displayName} · нажмите, чтобы подтвердить вход для WDTT Plus"
                else -> "Привязан: ${info.displayName}"
            }
        }
    }

    private companion object {
        const val KEY_BACKUP = "settingsBackup"
        const val KEY_RESET_SETTINGS = "resetSettings"
    }
}

class AdvancedSettingsPreferenceFragment : SettingsPreferenceFragment(true)
