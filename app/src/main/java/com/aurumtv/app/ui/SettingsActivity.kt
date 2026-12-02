package com.aurumtv.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.aurumtv.app.R
import com.aurumtv.app.settings.SettingsFragment
import com.aurumtv.app.settings.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings (prototype #settings): hosts the settings agent's
 * [SettingsFragment] in `settingsContainer` (41 options, 8 cards).
 * Implements [SettingsStore.SettingsHost]: equalizer → EqualizerActivity,
 * manage lists → AddListActivity, reset lists → ProfileManager
 * reset for every enabled profile, language change → recreate so the
 * whole UI switches language at once. Initial focus: first option
 * (requested on the fragment's first focusable row once attached).
 * BACK: double-BACK exit (D46) — root screen.
 */
class SettingsActivity : ListScreenBase(), SettingsStore.SettingsHost {

    override val sidebarScreen: AurumSidebar.Screen = AurumSidebar.Screen.SETTINGS
    override val sidebarCollapsesInLists: Boolean = false
    override val exitOnBack: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        setupSidebar(findViewById(R.id.sidebar))
        findViewById<TextView>(R.id.screenTitle).setText(R.string.title_settings)
        findViewById<View>(R.id.searchPill).setOnClickListener {
            startActivity(Intent(this, SearchActivity::class.java))
            overridePendingTransition(0, 0)
        }
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settingsContainer, SettingsFragment())
                .commit()
        }
        // Initial focus: first option inside the fragment.
        findViewById<View>(R.id.settingsContainer).post {
            val container = findViewById<View>(R.id.settingsContainer)
            container.focusSearch(View.FOCUS_DOWN)?.requestFocus()
        }
    }

    override fun openEqualizer() {
        startActivity(Intent(this, EqualizerActivity::class.java))
        overridePendingTransition(0, 0)
    }

    override fun onManageLists() {
        startActivity(Intent(this, AddListActivity::class.java))
        overridePendingTransition(0, 0)
    }

    override fun onResetListsConfirmed() {
        lifecycleScope.launch(Dispatchers.IO) {
            val manager = UiData.profiles(this@SettingsActivity)
            for (profileId in manager.activeProfileIds()) {
                manager.resetManagement(profileId)
            }
            withContext(Dispatchers.Main) { toast(R.string.lists_reset) }
        }
    }

    override fun onLanguageChanged() {
        recreate()
    }
}
