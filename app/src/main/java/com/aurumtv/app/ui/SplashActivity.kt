package com.aurumtv.app.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.aurumtv.app.R
import com.aurumtv.app.report.ErrorReporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Splash (prototype #splash): official logo, progress bar + %, status
 * line, 3 promises (plain text — no ✦ anywhere, coach rule), «Passer
 * l'intro» skip. Duration ~2.2 s (UiConstants.SPLASH_MS, prototype).
 * Then routes: stored content → Live TV, otherwise → Add list.
 * The 2.2 s is the splash screen itself (prototype-specified); no
 * other screen adds any delay (§43).
 */
class SplashActivity : AurumActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var routed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)
        FirstScreenResponsive.bindSplash(findViewById(R.id.splashRoot))
        val status = findViewById<TextView>(R.id.splashStatus)
        val pct = findViewById<TextView>(R.id.splashPct)
        val progress = findViewById<ProgressBar>(R.id.splashProgress)
        val version = findViewById<TextView>(R.id.splashVersion)
        version.text = getString(R.string.app_name)
        findViewById<Button>(R.id.btnSkip).setOnClickListener { route() }

        // Splash progress: purely cosmetic fill over the 2.2 s window.
        val steps = listOf(
            R.string.splash_step_init to 15,
            R.string.splash_step_ui to 45,
            R.string.splash_step_content to 75,
            R.string.splash_step_final to 100,
        )
        steps.forEachIndexed { index, (textRes, value) ->
            handler.postDelayed(
                {
                    status.setText(textRes)
                    progress.progress = value
                    pct.text = "$value%"
                },
                (UiConstants.SPLASH_MS * (index + 1) / (steps.size + 1)),
            )
        }
        handler.postDelayed({ route() }, UiConstants.SPLASH_MS)
    }

    private fun route() {
        if (routed) return
        routed = true
        handler.removeCallbacksAndMessages(null)
        lifecycleScope.launch {
            val hasContent = try {
                withContext(Dispatchers.IO) {
                    UiData.profiles(this@SplashActivity).hasVerifiedContent()
                }
            } catch (throwable: Throwable) {
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                ErrorReporter.reportThrowable(
                    this@SplashActivity, ErrorReporter.TYPE_UI_ERROR,
                    "splash", "verified-content-check", throwable,
                )
                false
            }
            val target = if (hasContent) LiveTvActivity::class.java else AddListActivity::class.java
            try {
                startActivity(Intent(this@SplashActivity, target))
                overridePendingTransition(0, 0)
                finish()
            } catch (throwable: Throwable) {
                ErrorReporter.reportThrowable(
                    this@SplashActivity, ErrorReporter.TYPE_NAVIGATION_ERROR,
                    "splash", "route", throwable,
                    mapOf("to" to target.simpleName),
                )
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
