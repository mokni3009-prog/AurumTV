package com.aurumtv.app.ui

import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.aurumtv.app.R
import com.aurumtv.app.data.ProfileManager
import com.aurumtv.app.data.SourceImport
import com.aurumtv.app.data.SourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Login / add list (prototype #login + #loading as overlay): centred
 * logo, URL field (initial focus) + name field, «Se connecter»,
 * «Fichier M3U local» (SAF picker). NO mode toggle, NO demo, NO
 * back-to-profiles link. After creating the profile the import runs
 * with the loading overlay; BACK cancels the import (decision 34)
 * and returns to the form — nothing is imported half-way.
 * Import runs on IO; the UI never blocks (§43).
 */
class AddListActivity : AurumActivity() {

    private var importJob: Job? = null
    private var importingProfileId: String? = null

    private lateinit var loadingOverlay: View
    private lateinit var loadLead: TextView
    private lateinit var loadProgress: ProgressBar
    private lateinit var loadPct: TextView
    private lateinit var loginError: TextView

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) addFromFile(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_add_list)
        FirstScreenResponsive.bindLogin(findViewById(R.id.loginRoot))
        val fieldUrl = findViewById<EditText>(R.id.fieldUrl)
        val fieldName = findViewById<EditText>(R.id.fieldName)
        loginError = findViewById<TextView>(R.id.loginError)
        loadingOverlay = findViewById(R.id.loadingOverlay)
        FirstScreenResponsive.bindLoading(findViewById(R.id.loginRoot), loadingOverlay)
        loadLead = loadingOverlay.findViewById(R.id.loadLead)
        loadProgress = loadingOverlay.findViewById(R.id.loadProgress)
        loadPct = loadingOverlay.findViewById(R.id.loadPct)
        loadingOverlay.findViewById<Button>(R.id.btnLoadCancel).setOnClickListener { cancelImport() }

        findViewById<Button>(R.id.btnAdd).setOnClickListener {
            addFromLink(fieldUrl.text.toString().trim(), fieldName.text.toString().trim())
        }
        findViewById<Button>(R.id.btnFile).setOnClickListener {
            pickFile.launch(arrayOf("*/*"))
        }
        // Initial focus: the link field (task rule).
        focusSoon(fieldUrl)
    }

    private fun addFromLink(url: String, name: String) {
        if (url.isEmpty()) {
            showError(getString(R.string.login_url_hint))
            return
        }
        val type = if (url.endsWith(".m3u8", ignoreCase = true)) SourceType.LINK_M3U8 else SourceType.LINK_M3U
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                UiData.profiles(this@AddListActivity)
                    .create(ProfileManager.ProfileInput(name, type, url))
            }
            result.fold(
                onSuccess = { profile -> startImport(profile.id, profile.name) },
                onFailure = { e -> showError(e.message ?: getString(R.string.list_load_error)) },
            )
        }
    }

    private fun addFromFile(uri: Uri) {
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: "Fichier local"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                UiData.profiles(this@AddListActivity).create(
                    ProfileManager.ProfileInput(name, SourceType.FILE, uri.toString()),
                )
            }
            result.fold(
                onSuccess = { profile -> startImport(profile.id, profile.name) },
                onFailure = { e -> showError(e.message ?: getString(R.string.list_load_error)) },
            )
        }
    }

    /** Runs SourceImport on IO and shows the loading overlay (prototype #loading). */
    fun startImport(profileId: String, profileName: String) {
        importingProfileId = profileId
        loadingOverlay.visibility = View.VISIBLE
        loadLead.text = getString(R.string.load_lead, profileName)
        loadProgress.isIndeterminate = true
        loadPct.text = ""
        setStep(1, R.string.load_status_doing)
        importJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                UiData.importer(this@AddListActivity).import(profileId)
            }
            when (result) {
                is SourceImport.ImportResult.Done -> {
                    setStep(4, R.string.load_status_done)
                    openLiveTv()
                }
                is SourceImport.ImportResult.Failed -> {
                    loadingOverlay.visibility = View.GONE
                    showError(result.message)
                }
            }
        }
    }

    private fun setStep(step: Int, statusRes: Int) {
        // Step icons 1..4 in the overlay; mark up to `step` as doing/done.
        for (i in 1..4) {
            val icon = loadingOverlay.findViewById<TextView>(
                resources.getIdentifier("loadStepIcon$i", "id", packageName),
            ) ?: continue
            val label = loadingOverlay.findViewById<TextView>(
                resources.getIdentifier("loadStep$i", "id", packageName),
            ) ?: continue
            if (i < step) {
                icon.text = "✓"
                label.setText(R.string.load_status_done)
            } else if (i == step) {
                icon.text = "◌"
                label.setText(statusRes)
            }
        }
    }

    private fun cancelImport() {
        importJob?.cancel()
        importJob = null
        importingProfileId = null
        loadingOverlay.visibility = View.GONE
    }

    private fun openLiveTv() {
        startScreen(android.content.Intent(this, LiveTvActivity::class.java), finishCurrent = true)
        overridePendingTransition(0, 0)
    }

    private fun showError(message: String) {
        loginError.text = message
        loginError.visibility = View.VISIBLE
    }

    /** BACK cancels a running import (decision 34); otherwise finishes. */
    override fun onAurumBack() {
        if (importJob?.isActive == true) {
            cancelImport()
            return
        }
        super.onAurumBack()
    }
}
