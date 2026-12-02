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
import com.aurumtv.app.report.ErrorReporter
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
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
    private lateinit var loadServerTxt: TextView
    private lateinit var loadProgress: ProgressBar
    private lateinit var loadPct: TextView
    private lateinit var loadCountChannels: TextView
    private lateinit var loadCountMovies: TextView
    private lateinit var loadCountSeries: TextView
    private lateinit var loadStatusChannels: TextView
    private lateinit var loadStatusMovies: TextView
    private lateinit var loadStatusSeries: TextView
    private lateinit var loadBarChannels: ProgressBar
    private lateinit var loadBarMovies: ProgressBar
    private lateinit var loadBarSeries: ProgressBar
    private lateinit var loginError: TextView
    private var lastProgressUiAt: Long = 0L
    private var lastProgressStage: SourceImport.ImportStage? = null
    // Written from the import (IO) thread, read there too: gates the
    // runOnUiThread post itself, not just the render after posting.
    @Volatile private var lastProgressPostAt: Long = 0L
    @Volatile private var lastProgressPostStage: SourceImport.ImportStage? = null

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
        loadServerTxt = loadingOverlay.findViewById(R.id.loadServerTxt)
        loadProgress = loadingOverlay.findViewById(R.id.loadProgress)
        loadPct = loadingOverlay.findViewById(R.id.loadPct)
        loadCountChannels = loadingOverlay.findViewById(R.id.loadCountChannels)
        loadCountMovies = loadingOverlay.findViewById(R.id.loadCountMovies)
        loadCountSeries = loadingOverlay.findViewById(R.id.loadCountSeries)
        loadStatusChannels = loadingOverlay.findViewById(R.id.loadStatusChannels)
        loadStatusMovies = loadingOverlay.findViewById(R.id.loadStatusMovies)
        loadStatusSeries = loadingOverlay.findViewById(R.id.loadStatusSeries)
        loadBarChannels = loadingOverlay.findViewById(R.id.loadBarChannels)
        loadBarMovies = loadingOverlay.findViewById(R.id.loadBarMovies)
        loadBarSeries = loadingOverlay.findViewById(R.id.loadBarSeries)
        loadingOverlay.findViewById<Button>(R.id.btnLoadCancel).setOnClickListener { cancelImport() }

        findViewById<Button>(R.id.btnAdd).setOnClickListener {
            addFromLink(fieldUrl.text.toString().trim(), fieldName.text.toString().trim())
        }
        findViewById<Button>(R.id.btnFile).setOnClickListener {
            try {
                pickFile.launch(arrayOf("*/*"))
            } catch (throwable: Throwable) {
                ErrorReporter.reportThrowable(
                    this, ErrorReporter.TYPE_UI_ERROR,
                    "add-list", "open-file-picker", throwable,
                )
                showError(getString(R.string.list_load_error))
            }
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
                onFailure = { e ->
                    ErrorReporter.reportThrowable(
                        this@AddListActivity, ErrorReporter.TYPE_PROFILE_ERROR,
                        "add-list", "create-profile-link", e,
                        mapOf("sourceType" to type.name),
                    )
                    showError(e.message ?: getString(R.string.list_load_error))
                },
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
                onFailure = { e ->
                    ErrorReporter.reportThrowable(
                        this@AddListActivity, ErrorReporter.TYPE_PROFILE_ERROR,
                        "add-list", "create-profile-file", e,
                        mapOf("sourceType" to SourceType.FILE.name),
                    )
                    showError(e.message ?: getString(R.string.list_load_error))
                },
            )
        }
    }

    /** Runs SourceImport on IO and shows the loading overlay (prototype #loading). */
    fun startImport(profileId: String, profileName: String) {
        importingProfileId = profileId
        loadingOverlay.visibility = View.VISIBLE
        loadLead.text = getString(R.string.load_lead, profileName)
        resetLoadingUi()
        importJob = lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    UiData.importer(this@AddListActivity).import(profileId) { progress ->
                        // Throttle BEFORE posting to the UI thread: a
                        // fast download/discovery must not queue
                        // thousands of runOnUiThread calls. Stage
                        // changes and the final states always post.
                        val now = System.currentTimeMillis()
                        val terminal = progress.stage == SourceImport.ImportStage.FINALIZING ||
                            progress.stage == SourceImport.ImportStage.DONE
                        if (terminal || progress.stage != lastProgressPostStage ||
                            now - lastProgressPostAt >= 200L
                        ) {
                            lastProgressPostAt = now
                            lastProgressPostStage = progress.stage
                            runOnUiThread { renderImportProgress(progress) }
                        }
                    }
                }
                when (result) {
                    is SourceImport.ImportResult.Done -> {
                        renderImportProgress(
                            SourceImport.ImportProgress(
                                stage = SourceImport.ImportStage.DONE,
                                channels = result.channels,
                                films = result.films,
                                series = result.series,
                                totalChannels = result.channels,
                                totalFilms = result.films,
                                totalSeries = result.series,
                                entriesProcessed = result.channels + result.films,
                                totalEntries = result.channels + result.films,
                            ),
                            force = true,
                        )
                        openLiveTv()
                    }
                    is SourceImport.ImportResult.Failed -> {
                        loadingOverlay.visibility = View.GONE
                        showError(result.message)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (throwable: Throwable) {
                ErrorReporter.reportThrowable(
                    this@AddListActivity, ErrorReporter.TYPE_IMPORT_ERROR,
                    "add-list", "start-import", throwable,
                )
                loadingOverlay.visibility = View.GONE
                showError(getString(R.string.list_load_error))
            }
        }
    }

    private fun resetLoadingUi() {
        lastProgressUiAt = 0L
        lastProgressStage = null
        lastProgressPostAt = 0L
        lastProgressPostStage = null
        loadServerTxt.setText(R.string.load_srv_conn)
        loadProgress.isIndeterminate = true
        loadProgress.progress = 0
        loadPct.text = "0%"
        listOf(loadCountChannels, loadCountMovies, loadCountSeries).forEach { it.text = "0" }
        listOf(loadStatusChannels, loadStatusMovies, loadStatusSeries).forEach {
            it.setText(R.string.load_status_wait)
            it.setTextColor(ContextCompat.getColor(this, R.color.aurum_ink_faint))
        }
        listOf(loadBarChannels, loadBarMovies, loadBarSeries).forEach {
            it.isIndeterminate = false
            it.progress = 0
        }
        setSteps(activeStep = 1, completedThrough = 0)
    }

    /**
     * Renders REAL pipeline progress into the existing prototype loading
     * UI. Download bytes, discovery counts and loaded batch counts come
     * from SourceImport; no counter is advanced by a timer. UI updates
     * are throttled to at most one every 200 ms (playlist-download §7.2),
     * except stage changes and the final state.
     */
    private fun renderImportProgress(
        progress: SourceImport.ImportProgress,
        force: Boolean = false,
    ) {
        val now = System.currentTimeMillis()
        if (!force && progress.stage == lastProgressStage && now - lastProgressUiAt < 200L) return
        lastProgressUiAt = now
        lastProgressStage = progress.stage

        loadCountChannels.text = progress.channels.toString()
        loadCountMovies.text = progress.films.toString()
        loadCountSeries.text = progress.series.toString()

        when (progress.stage) {
            SourceImport.ImportStage.CONNECTING -> {
                loadServerTxt.setText(R.string.load_srv_conn)
                loadProgress.isIndeterminate = true
                loadPct.text = "0%"
                setCategoryStates(waiting = true)
                setSteps(activeStep = 1, completedThrough = 0)
            }
            SourceImport.ImportStage.DOWNLOADING -> {
                loadServerTxt.setText(R.string.load_step_dl)
                val total = progress.totalBytes
                if (total != null && total > 0L) {
                    val pct = ((progress.bytesDownloaded * 100L) / total).toInt().coerceIn(0, 100)
                    loadProgress.isIndeterminate = false
                    loadProgress.progress = pct
                    loadPct.text = "$pct%"
                } else {
                    loadProgress.isIndeterminate = true
                    loadPct.text = ""
                }
                setCategoryStates(waiting = true)
                setSteps(activeStep = 2, completedThrough = 1)
            }
            SourceImport.ImportStage.DISCOVERING -> {
                loadServerTxt.setText(R.string.load_step_ui)
                loadProgress.isIndeterminate = true
                loadPct.text = ""
                setCategoryProgress(progress, discovering = true)
                setSteps(activeStep = 3, completedThrough = 2)
            }
            SourceImport.ImportStage.LOADING -> {
                loadServerTxt.setText(R.string.load_step_ui)
                val total = progress.totalEntries
                if (total != null && total > 0) {
                    val pct = ((progress.entriesProcessed * 100L) / total).toInt().coerceIn(0, 100)
                    loadProgress.isIndeterminate = false
                    loadProgress.progress = pct
                    loadPct.text = "$pct%"
                } else {
                    loadProgress.isIndeterminate = true
                    loadPct.text = ""
                }
                setCategoryProgress(progress, discovering = false)
                setSteps(activeStep = 3, completedThrough = 2)
            }
            SourceImport.ImportStage.FINALIZING -> {
                loadServerTxt.setText(R.string.load_srv_final)
                loadProgress.isIndeterminate = false
                loadProgress.progress = 100
                loadPct.text = "100%"
                setCategoryProgress(progress, discovering = false)
                setSteps(activeStep = 4, completedThrough = 3)
            }
            SourceImport.ImportStage.DONE -> {
                loadServerTxt.setText(R.string.load_srv_done)
                loadProgress.isIndeterminate = false
                loadProgress.progress = 100
                loadPct.text = "100%"
                setCategoryProgress(progress, discovering = false)
                setSteps(activeStep = 0, completedThrough = 4)
            }
        }
    }

    private fun setCategoryStates(waiting: Boolean) {
        val status = if (waiting) R.string.load_status_wait else R.string.load_status_doing
        listOf(loadStatusChannels, loadStatusMovies, loadStatusSeries).forEach {
            it.setText(status)
            it.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (waiting) R.color.aurum_ink_faint else R.color.aurum_gold2,
                ),
            )
        }
        listOf(loadBarChannels, loadBarMovies, loadBarSeries).forEach {
            it.isIndeterminate = false
            it.progress = 0
        }
    }

    private fun setCategoryProgress(
        progress: SourceImport.ImportProgress,
        discovering: Boolean,
    ) {
        setOneCategory(
            loadStatusChannels, loadBarChannels,
            progress.channels, progress.totalChannels, discovering,
        )
        setOneCategory(
            loadStatusMovies, loadBarMovies,
            progress.films, progress.totalFilms, discovering,
        )
        setOneCategory(
            loadStatusSeries, loadBarSeries,
            progress.series, progress.totalSeries, discovering,
        )
    }

    private fun setOneCategory(
        statusView: TextView,
        bar: ProgressBar,
        count: Int,
        total: Int?,
        discovering: Boolean,
    ) {
        when {
            discovering -> {
                statusView.setText(R.string.load_status_doing)
                statusView.setTextColor(ContextCompat.getColor(this, R.color.aurum_gold2))
                bar.isIndeterminate = true
            }
            total != null && count >= total -> {
                statusView.setText(R.string.load_status_done)
                statusView.setTextColor(ContextCompat.getColor(this, R.color.aurum_gold2))
                bar.isIndeterminate = false
                bar.progress = 100
            }
            else -> {
                statusView.setText(R.string.load_status_doing)
                statusView.setTextColor(ContextCompat.getColor(this, R.color.aurum_gold2))
                bar.isIndeterminate = false
                bar.progress = if (total != null && total > 0) {
                    ((count * 100L) / total).toInt().coerceIn(0, 100)
                } else {
                    0
                }
            }
        }
    }

    private fun setSteps(activeStep: Int, completedThrough: Int) {
        for (i in 1..4) {
            val icon = loadingOverlay.findViewById<TextView>(
                resources.getIdentifier("loadStepIcon$i", "id", packageName),
            ) ?: continue
            val label = loadingOverlay.findViewById<TextView>(
                resources.getIdentifier("loadStep$i", "id", packageName),
            ) ?: continue
            when {
                i <= completedThrough -> {
                    icon.text = "✔"
                    icon.setTextColor(ContextCompat.getColor(this, R.color.aurum_gold2))
                    label.setTextColor(ContextCompat.getColor(this, R.color.aurum_gold2))
                }
                i == activeStep -> {
                    icon.text = "◐"
                    icon.setTextColor(ContextCompat.getColor(this, R.color.aurum_gold2))
                    label.setTextColor(ContextCompat.getColor(this, R.color.aurum_ink))
                }
                else -> {
                    icon.text = "◌"
                    icon.setTextColor(ContextCompat.getColor(this, R.color.aurum_ink_faint))
                    label.setTextColor(ContextCompat.getColor(this, R.color.aurum_ink_faint))
                }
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
