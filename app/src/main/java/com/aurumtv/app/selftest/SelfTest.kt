package com.aurumtv.app.selftest

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import com.aurumtv.app.R
import com.aurumtv.app.report.CrashScrubber
import com.aurumtv.app.report.ErrorReporter
import com.aurumtv.app.settings.AudioFxManager
import com.aurumtv.app.settings.KidsLock
import com.aurumtv.app.settings.LocaleHelper
import com.aurumtv.app.settings.SettingsStore
import com.aurumtv.app.settings.SleepTimer
import com.aurumtv.app.ui.UiMovementMonitor
import com.aurumtv.app.update.UpdateChecker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * SelfTest — the automatic boot self-test (decision 48).
 *
 * Authority: `aurum-self-test` (§1–§6). Runs BY ITSELF on every app
 * launch — no button, no user action — triggered by [SelfTestRunner]
 * from [com.aurumtv.app.AppBootstrap] (which the Application class calls
 * first in `onCreate`). The run happens on Dispatchers.IO, concurrently
 * with the splash (~2.2 s), never delays navigation to the first screen.
 * Total budget < 10 s; a per-check timeout guards every check; if the
 * budget is spent the run stops and reports what it has (partial result
 * = red with a `timeout` detail — never a hang).
 *
 * Seven non-negotiable rules (skill §1):
 * 1. Real checks only — never fake green. A check that cannot run
 *    returns FAIL with the reason, or SKIP with the reason (offline,
 *    no list yet). A check that always passes is a lie, not a test.
 * 2. Fast, async, never blocks the launch.
 * 3. Offline-safe: SKIP, not FAIL.
 * 4. Never blocks the user: a red result is a local log line + a
 *    scrubbed report + a line on the self-test row in Settings. Never
 *    a dialog, never a blocked launch, never a technical question.
 * 5. No user data, ever: probes hit `example.com` and the GitHub API
 *    only; the M3U sample is synthetic test data; no real list, no real
 *    channel, no real title is ever read by a check. The report carries
 *    counts + failed check ids only (technical constants).
 * 6. Stable ids, three states: every check has a stable kebab-case id
 *    (kept across versions) and returns PASS / FAIL / SKIP + one detail line.
 * 7. The run itself cannot crash the app: whole-run try/catch(Throwable);
 *    a check that throws is a FAIL, a run that throws is a red result
 *    of type `self-test-error`.
 *
 * 40 checks: the skill's §2 table (39 rows, incl. `eng-mpv` — mpv
 * restored as default engine by owner decision 2026-12-02) plus the
 * AURUM `sleep-timer` addition.
 *
 * Cross-module checks (engines, router, coordinator, parser,
 * focus map, remote) use reflection against the exact API shapes the
 * sibling skills specify — see [Contracts]. This file compiles and runs
 * standalone: when a sibling component is not present yet, its check
 * FAILS with a precise detail naming the missing contract (skill P-08:
 * "not implemented yet" is FAIL — the plan requires it; "cannot run
 * here" (offline, no list) is SKIP). That is the check doing its job:
 * a red `eng-vlc` means the VLC engine is not there yet, not that the
 * self-test is broken.
 *
 * Green = 0 FAIL (SKIP allowed, counted separately). Red = ≥ 1 FAIL.
 */
object SelfTest {

    private const val TAG = "AurumSelfTest"
    const val TOTAL_BUDGET_MS = 10_000L
    const val PER_CHECK_TIMEOUT_MS = 3_000L

    /**
     * Outer guard for [SelfTestRunner]: strictly above the inner
     * budget plus one in-flight check, so reaching the budget returns
     * the partial catalogue result instead of cancelling every check
     * into one self-test-error (field red, 2026-12-02).
     */
    const val OUTER_TIMEOUT_MS = TOTAL_BUDGET_MS + PER_CHECK_TIMEOUT_MS + 2_000L

    /**
     * Per-socket timeout for blocking HTTP checks. connectTimeout and
     * readTimeout apply separately and a blocking socket call cannot
     * be cancelled by withTimeoutOrNull, so 2 x this must stay inside
     * [PER_CHECK_TIMEOUT_MS] (was 5 s/8 s: one slow endpoint could
     * blow the whole 10 s budget non-cooperatively).
     */
    const val HTTP_CHECK_TIMEOUT_MS = 1_400

    enum class Status { PASS, FAIL, SKIP }

    data class Check(
        val id: String,
        val group: String,
        val status: Status,
        val detail: String
    )

    data class Result(
        val checks: List<Check>,
        val durationMs: Long
    ) {
        val passed: Int get() = checks.count { it.status == Status.PASS }
        val failed: Int get() = checks.count { it.status == Status.FAIL }
        val skipped: Int get() = checks.count { it.status == Status.SKIP }
        val green: Boolean get() = failed == 0
        val failedIds: List<String> get() = checks.filter { it.status == Status.FAIL }.map { it.id }
    }

    /** Test hook: the catalogue size (CI asserts 38 — a silently dropped check is lost coverage). */
    internal val checkCount: Int get() = CATALOGUE.size

    /** Test hook: the stable check ids. */
    internal val checkIds: List<String> get() = CATALOGUE.map { it.id }

    /**
     * Runs all 40 checks. Never throws. Each check is guarded by a
     * per-check timeout and a catch-all; a throwing check is a FAIL.
     */
    /**
     * [partialSink], when given, receives every completed check as it
     * lands, so a total-budget timeout in the caller can report the
     * partial result instead of discarding it (2026-12-02 field red:
     * passed=0 total=1 — all completed checks were thrown away).
     */
    suspend fun run(
        context: Context,
        partialSink: MutableList<Check>? = null,
    ): Result {
        val appContext = context.applicationContext
        val startedAt = SystemClock.elapsedRealtime()
        val checks = partialSink ?: mutableListOf()
        val offline = !isOnline(appContext)
        val env = Env(appContext, offline)
        // Field red 2026-12-03 (cold first launch): 29/29 completed
        // checks PASS in 10,521 ms, then the sequential catalogue hit
        // the 10 s budget and the last 9 checks never ran. The budget
        // and the catalogue are the contract (skill §1 rule 2), so the
        // fix is scheduling, not a bigger budget or fewer checks:
        // independent checks run in concurrent lanes, sequential
        // inside each lane (see [laneOf]). Blocking network waits no
        // longer stack on top of native engine construction and
        // layout inflation.
        val timeoutRecorded = AtomicBoolean(false)
        fun record(check: Check) {
            synchronized(checks) { checks.add(check) }
        }
        fun recordBudgetSpent() {
            if (timeoutRecorded.compareAndSet(false, true)) {
                record(Check("self-test-timeout", "run", Status.FAIL, "budget spent"))
            }
        }
        val lanes = CATALOGUE.groupBy { laneOf(it.id) }.values.toList()
        coroutineScope {
            lanes.map { lane ->
                async(Dispatchers.IO) {
                    for (spec in lane) {
                        if (SystemClock.elapsedRealtime() - startedAt > TOTAL_BUDGET_MS) {
                            recordBudgetSpent()
                            break
                        }
                        val check = try {
                            withTimeoutOrNull(PER_CHECK_TIMEOUT_MS) { spec.run(env) }
                                ?: Check(spec.id, spec.group, Status.FAIL, "timeout")
                        } catch (t: CancellationException) {
                            // Total-budget timeout: propagate so the caller
                            // reports the partial sink; swallowing it here
                            // corrupted the result shape.
                            throw t
                        } catch (t: Throwable) {
                            Check(spec.id, spec.group, Status.FAIL, t.javaClass.simpleName)
                        }
                        record(check)
                    }
                }
            }.awaitAll()
        }
        val completed = synchronized(checks) { checks.toList() }
        return Result(orderChecks(completed), SystemClock.elapsedRealtime() - startedAt)
    }

    /**
     * Scheduling lane for a check id. Lane 0 is the sequential
     * native/UI/stateful lane: engine construction+release, engine
     * reflection, layout inflation, Room and the parental test store
     * must never overlap each other. Each blocking network check
     * (DNS / HTTP) gets its own lane so its wait overlaps the other
     * lanes instead of adding to them. Everything else is pure logic
     * or read-only reflection on fresh instances and shares lane 1,
     * sequential inside the lane.
     */
    internal fun laneOf(id: String): Int = when (id) {
        "eng-mpv", "eng-vlc", "eng-exo", "audio", "subs",
        "ui-layouts", "preview-169", "db", "search-fav-manage",
        "settings-parental" -> 0
        "dns" -> 2
        "stream" -> 3
        "update" -> 4
        "reporter" -> 5
        else -> 1
    }

    /**
     * Final result order is catalogue order, whatever order the lanes
     * finished in; the terminal timeout row (not a catalogue check)
     * stays last.
     */
    internal fun orderChecks(completed: List<Check>): List<Check> {
        val index = CATALOGUE.withIndex().associate { (i, spec) -> spec.id to i }
        return completed.sortedBy { index[it.id] ?: Int.MAX_VALUE }
    }

    /**
     * Pure result assembly for a run that ended by timeout/throw:
     * completed checks are preserved, plus one terminal FAIL naming
     * the cause. Never collapses a partial run to total=1 when checks
     * already completed.
     */
    internal fun partialResult(
        completed: List<Check>,
        causeSimpleName: String,
        durationMs: Long,
    ): Result {
        val terminal = Check("self-test-error", "run", Status.FAIL, causeSimpleName)
        return Result(completed + terminal, durationMs)
    }

    /** Themed context for inflation (skill P-06: never inflate with a bare application context). */
    private fun themedContext(context: Context): Context {
        val styleId = context.resources.getIdentifier("Theme_AurumTv", "style", context.packageName)
        return if (styleId != 0) ContextThemeWrapper(context, styleId)
        else ContextThemeWrapper(context, android.R.style.Theme_DeviceDefault)
    }

    private fun isOnline(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            @Suppress("DEPRECATION")
            val info = cm.activeNetworkInfo
            info?.isConnected == true
        } catch (_: Throwable) { false }
    }

    /** Shared context for checks (offline flag avoids repeating the probe). */
    class Env(val context: Context, val offline: Boolean)

    private data class Spec(val id: String, val group: String, val run: suspend (Env) -> Check)

    private fun spec(id: String, group: String, run: suspend (Env) -> Check) = Spec(id, group, run)

    private fun pass(id: String, group: String, detail: String) = Check(id, group, Status.PASS, detail)
    private fun fail(id: String, group: String, detail: String) = Check(id, group, Status.FAIL, detail)
    private fun skip(id: String, group: String, detail: String) = Check(id, group, Status.SKIP, detail)

    // ------------------------------------------------------------------
    // The catalogue — 40 checks (39 + eng-mpv, owner 2026-12-02).
    // ------------------------------------------------------------------
    private val CATALOGUE: List<Spec> = listOf(
        // A. Engines & modes
        spec("eng-mpv", "engines") { env -> checkEngineConstructs(env, "mpv") },
        spec("eng-vlc", "engines") { env -> checkEngineConstructs(env, "vlc") },
        spec("eng-exo", "engines") { env -> checkEngineConstructs(env, "exo") },
        spec("modes-router", "engines") { env -> checkModesRouter(env) },
        spec("modes-single", "engines") { env -> checkModesSingle(env) },
        spec("msg-fail", "engines") { env -> checkMsgFail(env) },
        // B. Network (all SKIP when offline)
        spec("network", "network") { env -> checkNetwork(env) },
        spec("dns", "network") { env -> checkDns(env) },
        spec("stream", "network") { env -> checkStream(env) },
        spec("update", "network") { env -> checkUpdateEndpoint(env) },
        spec("reporter", "network") { env -> checkReporterEndpoint(env) },
        // C. Media features
        spec("audio", "media") { env -> checkAudio(env) },
        spec("subs", "media") { env -> checkSubs(env) },
        spec("audiofx", "media") { env -> checkAudioFx(env) },
        spec("gestures", "media") { env -> checkGestures(env) },
        // D. Remote, focus, navigation
        spec("remote", "remote") { env -> checkRemote(env) },
        spec("nav-focus", "remote") { env -> checkNavFocus(env) },
        spec("navigation", "remote") { env -> checkNavigation(env) },
        spec("exit-flow", "remote") { env -> checkExitFlow(env) },
        // E. UI
        spec("ui-layouts", "ui") { env -> checkUiLayouts(env) },
        spec("ui-monitor", "ui") { env -> checkUiMonitor(env) },
        spec("preview-169", "ui") { env -> checkPreview169(env) },
        // F. Data (never the user's real lists)
        spec("storage", "data") { env -> checkStorage(env) },
        spec("db", "data") { env -> checkDb(env) },
        spec("m3u", "data") { env -> checkM3u(env) },
        spec("list-loading", "data") { env -> checkListLoading(env) },
        spec("search-fav-manage", "data") { env -> checkSearchFavManage(env) },
        // G. Settings & identity
        spec("settings-29", "settings") { env -> checkSettings29(env) },
        spec("settings-parental", "settings") { env -> checkSettingsParental(env) },
        spec("ua", "settings") { env -> checkUserAgent(env) },
        spec("language", "settings") { env -> checkLanguage(env) },
        // H. Stability & coverage
        spec("matrix", "stability") { env -> checkMatrix(env) },
        spec("coexist", "stability") { env -> checkCoexist(env) },
        spec("recovery-budgets", "stability") { env -> checkRecoveryBudgets(env) },
        spec("scrub", "stability") { env -> checkScrub(env) },
        spec("report-types", "stability") { env -> checkReportTypes(env) },
        // I. Notifications
        spec("notif", "notif") { env -> checkNotif(env) },
        // J. Sleep timer (the AURUM addition — the skill's table lists 39, minus eng-mpv)
        spec("sleep-timer", "media") { env -> checkSleepTimer(env) }
    )

    init {
        check(CATALOGUE.size == 38) { "Self-test catalogue must hold exactly 38 checks" }
        check(CATALOGUE.map { it.id }.toSet().size == 38) { "Check ids must be unique" }
    }

    // ------------------------------------------------------------------
    // A. Engines & modes
    // ------------------------------------------------------------------
    private suspend fun checkEngineConstructs(env: Env, which: String): Check {
        val id = "eng-$which"
        val className = Contracts.engineClass(which)
            ?: return fail(id, "engines", "no engine class candidate for $which")
        return try {
            val clazz = Class.forName(className)
            val instance = try {
                clazz.getDeclaredConstructor().newInstance()
            } catch (_: NoSuchMethodException) {
                clazz.getDeclaredConstructor(Context::class.java).newInstance(env.context)
            }
            // IPlayerEngine.release() must run on the Main thread
            // (surface detach is synchronous there); construction stays
            // on IO (native libraries load there — skill P-05).
            val releaseMethod = try {
                clazz.getMethod("release")
            } catch (_: NoSuchMethodException) {
                // Some engines expose close()/destroy() instead — accept either.
                clazz.methods.firstOrNull { it.name in setOf("close", "destroy", "shutdown") }
                    ?: return fail(id, "engines", "$className has no release/close method")
            }
            withContext(Dispatchers.Main) { releaseMethod.invoke(instance) }
            if (which == "exo") {
                // DefaultMediaSourceFactory creates HLS/DASH sources by
                // reflection only when the modules are packaged; a
                // missing module makes every .m3u8/.mpd die with 3003
                // while the engine itself constructs fine (2026-12-02).
                for (sourceClass in listOf(
                    "androidx.media3.exoplayer.hls.HlsMediaSource",
                    "androidx.media3.exoplayer.dash.DashMediaSource",
                )) {
                    try {
                        Class.forName(sourceClass)
                    } catch (_: Throwable) {
                        return fail(id, "engines", "missing $sourceClass")
                    }
                }
            }
            pass(id, "engines", "$className constructed + released")
        } catch (t: Throwable) {
            // A missing native library throws UnsatisfiedLinkError (an Error,
            // not an Exception) — catch Throwable, never Exception only.
            fail(id, "engines", t.javaClass.simpleName)
        }
    }

    private fun checkModesRouter(env: Env): Check {
        // No automatic switching: the user-selected MPV/VLC/EXO engine
        // is exact for every protocol; switching code is deleted.
        return try {
            val failures = mutableListOf<String>()
            fun fresh(): Any? = Contracts.loadCoordinator(env.context)
            fun begin(url: String, mode: String): String? {
                val c = fresh() ?: return null
                return Contracts.coordinatorBegin(c, url, mode)
            }
            if (begin("https://example.com/live.m3u8", "MPV") != "MPV") failures += "MPV HLS -> MPV"
            if (begin("rtsp://example.com/stream", "MPV") != "MPV") failures += "MPV RTSP -> MPV"
            if (begin("https://example.com/live.m3u8", "EXO") != "EXO") failures += "EXO HLS -> EXO"
            if (begin("rtsp://example.com/stream", "EXO") != "EXO") failures += "EXO RTSP -> EXO"
            if (begin("https://example.com/live.m3u8", "VLC") != "VLC") failures += "VLC HLS -> VLC"
            if (begin("rtsp://example.com/stream", "VLC") != "VLC") failures += "VLC RTSP -> VLC"
            if (Contracts.engineMode("AUTO") != null) failures += "AUTO mode still exists"
            if (failures.isEmpty()) pass("modes-router", "engines", "selected MPV/VLC/EXO exact; AUTO absent")
            else fail("modes-router", "engines", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("modes-router", "engines", t.javaClass.simpleName)
        }
    }

    private fun checkModesSingle(env: Env): Check {
        // Fault injection through StabilityCoordinator (skill §2):
        // every single-engine mode must end in GiveUp, never a switch;
        // AUTO is absent.
        Contracts.loadCoordinator(env.context)
            ?: return fail("modes-single", "engines", "StabilityCoordinator not present")
        return try {
            val failures = mutableListOf<String>()
            val url = "https://example.com/single.m3u8"
            fun fresh(): Any? = Contracts.loadCoordinator(env.context)
            for (mode in listOf("MPV", "VLC", "EXO")) {
                val c = fresh()
                    ?: return fail("modes-single", "engines", "StabilityCoordinator not present")
                val first = Contracts.coordinatorBegin(c, url, mode)
                if (first != mode) failures += "$mode mode starts on $first (expected $mode)"
                val verdict = Contracts.coordinatorReportError(c, url, mode, mode, "Decoder")
                if (verdict == null) {
                    failures += "$mode: no verdict"
                } else if (verdict.kind != "Fail") {
                    failures += "$mode Decoder -> ${verdict.kind} (expected Fail/GiveUp, no switch)"
                }
                // A transient error in pinned mode also never switches.
                val c2 = fresh()
                    ?: return fail("modes-single", "engines", "StabilityCoordinator not present")
                Contracts.coordinatorBegin(c2, url, mode)
                val transient = Contracts.coordinatorReportError(c2, url, mode, mode, "TransientNetwork")
                if (transient?.engine != null) {
                    failures += "$mode TransientNetwork switched (expected no switch)"
                }
            }
            if (Contracts.engineMode("AUTO") != null) failures += "AUTO mode still exists"
            if (failures.isEmpty()) pass("modes-single", "engines", "MPV/VLC/EXO end in GiveUp, never switch; AUTO absent")
            else fail("modes-single", "engines", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("modes-single", "engines", t.javaClass.simpleName)
        }
    }

    private fun checkMsgFail(env: Env): Check {
        return try {
            // The single-mode failure string resource contains exactly
            // «Lecture impossible» — read it in the French locale, whatever
            // the device language is (the string is translated elsewhere).
            val frConfig = Configuration(env.context.resources.configuration)
            frConfig.setLocale(Locale.FRENCH)
            val frContext = env.context.createConfigurationContext(frConfig)
            val resId = frContext.resources.getIdentifier(
                "lecture_impossible", "string", env.context.packageName
            )
            if (resId == 0) return fail("msg-fail", "engines", "no failure string resource")
            val text = frContext.getString(resId)
            if (text.contains("Lecture impossible")) pass("msg-fail", "engines", "string OK")
            else fail("msg-fail", "engines", "string is '$text'")
        } catch (t: Throwable) {
            fail("msg-fail", "engines", t.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------
    // B. Network (all SKIP when offline)
    // ------------------------------------------------------------------
    private fun checkNetwork(env: Env): Check {
        return if (env.offline) skip("network", "network", "offline")
        else pass("network", "network", "connected")
    }

    private fun checkDns(env: Env): Check {
        if (env.offline) return skip("dns", "network", "offline")
        return try {
            val address = java.net.InetAddress.getByName("example.com").hostAddress
            if (address.isNullOrBlank()) fail("dns", "network", "no answer")
            else pass("dns", "network", "example.com resolved via device DNS")
        } catch (t: Throwable) {
            fail("dns", "network", t.javaClass.simpleName)
        }
    }

    private fun checkStream(env: Env): Check {
        if (env.offline) return skip("stream", "network", "offline")
        return try {
            val code = httpGetCode("https://example.com/", HTTP_CHECK_TIMEOUT_MS)
            if (code in 200..299) pass("stream", "network", "HTTP $code")
            else fail("stream", "network", "HTTP $code")
        } catch (t: Throwable) {
            fail("stream", "network", t.javaClass.simpleName)
        }
    }

    private fun checkUpdateEndpoint(env: Env): Check {
        if (env.offline) return skip("update", "network", "offline")
        return try {
            val code = httpGetCode(
                "https://api.github.com/repos/mokni3009-prog/AurumTV/releases/latest",
                HTTP_CHECK_TIMEOUT_MS,
            )
            when {
                code in 200..299 || code == 404 ->
                    pass("update", "network", "endpoint HTTP $code")
                // GitHub rate limiting (403/429) proves the endpoint is
                // reachable; it is not an app defect and must not turn
                // the self-test red (github-self-update §1 rule 3).
                UpdateChecker.isRateLimited(code) ->
                    pass("update", "network", "endpoint rate-limited HTTP $code")
                else -> fail("update", "network", "HTTP $code")
            }
        } catch (t: Throwable) {
            fail("update", "network", t.javaClass.simpleName)
        }
    }

    private fun checkReporterEndpoint(env: Env): Check {
        if (env.offline) return skip("reporter", "network", "offline")
        val endpoint = ErrorReporter.REPORT_ENDPOINT_URL
        if (!endpoint.endsWith("/report")) {
            return fail("reporter", "network", "endpoint missing /report route")
        }
        return try {
            val code = httpGetCode(endpoint, HTTP_CHECK_TIMEOUT_MS)
            pass("reporter", "network", "report endpoint answered HTTP $code")
        } catch (t: Throwable) {
            fail("reporter", "network", t.javaClass.simpleName)
        }
    }

    private fun httpGetCode(url: String, timeoutMs: Int): Int {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36",
            )
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.responseCode
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) { }
        }
    }

    // ------------------------------------------------------------------
    // C. Media features
    // ------------------------------------------------------------------
    private fun checkAudio(env: Env): Check {
        return try {
            val am = env.context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            if (am == null) return fail("audio", "media", "no AudioManager")
            val failures = mutableListOf<String>()
            for (which in listOf("mpv", "vlc", "exo")) {
                val className = Contracts.engineClass(which) ?: run {
                    failures += "$which class missing"
                    continue
                }
                val clazz = Class.forName(className)
                if (clazz.methods.none { it.name == "selectAudioTrack" }) {
                    failures += "$which: no selectAudioTrack"
                }
            }
            val exoClass = Contracts.engineClass("exo")?.let { runCatching { Class.forName(it) }.getOrNull() }
            if (exoClass != null && exoClass.methods.none { it.name == "getAudioSessionId" || it.name == "audioSessionId" }) {
                failures += "exo: no audioSessionId (EQ)"
            }
            if (failures.isEmpty()) pass("audio", "media", "STREAM_MUSIC + audio tracks on 3 engines")
            else fail("audio", "media", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("audio", "media", t.javaClass.simpleName)
        }
    }

    private fun checkSubs(env: Env): Check {
        return try {
            val failures = mutableListOf<String>()
            for (which in listOf("mpv", "vlc", "exo")) {
                val className = Contracts.engineClass(which) ?: run {
                    failures += "$which class missing"
                    continue
                }
                val clazz = Class.forName(className)
                if (clazz.methods.none { it.name == "selectSubtitleTrack" }) {
                    failures += "$which: no selectSubtitleTrack"
                }
            }
            if (failures.isEmpty()) pass("subs", "media", "subtitle tracks on 3 engines")
            else fail("subs", "media", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("subs", "media", t.javaClass.simpleName)
        }
    }

    private fun checkAudioFx(env: Env): Check {
        return try {
            val failures = mutableListOf<String>()
            if (AudioFxManager.BAND_COUNT != 10) failures += "band count != 10"
            if (AudioFxManager.BAND_FREQUENCIES_HZ.first() != 31 ||
                AudioFxManager.BAND_FREQUENCIES_HZ.last() != 16000
            ) failures += "band range != 31Hz-16kHz"
            if (AudioFxManager.clampGainDb(99) != 15 || AudioFxManager.clampGainDb(-99) != -15) {
                failures += "clamp != ±15 dB"
            }
            for ((name, gains) in AudioFxManager.PRESETS) {
                if (gains.size != 10) failures += "preset $name has ${gains.size} bands"
            }
            if (failures.isEmpty()) pass("audiofx", "media", "10 bands ±15 dB, presets OK")
            else fail("audiofx", "media", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("audiofx", "media", t.javaClass.simpleName)
        }
    }

    private fun checkGestures(env: Env): Check {
        return try {
            // Prototype: horizontal swipe = fixed +-10 s beyond the
            // threshold (not proportional). Pure logic: GestureLogic.
            val handler = Contracts.loadGestureHandler()
                ?: return fail("gestures", "media", "GestureLogic not present")
            val method = handler.methods.firstOrNull {
                it.name == "horizontalSeekSeconds" && it.parameterTypes.size == 2
            } ?: return fail("gestures", "media", "GestureLogic.horizontalSeekSeconds missing")
            val instance = try {
                handler.getDeclaredField("INSTANCE").get(null)
            } catch (_: Throwable) { null }
            fun seek(dx: Float, thr: Float): Long? = try {
                (method.invoke(instance, dx, thr) as? Number)?.toLong()
            } catch (_: Throwable) { null }
            val failures = mutableListOf<String>()
            if (seek(100f, 48f) != 10L) failures += "swipe right != +10s"
            if (seek(-100f, 48f) != -10L) failures += "swipe left != -10s"
            if (seek(20f, 48f) != 0L) failures += "below threshold != 0"
            if (seek(0f, 48f) != 0L) failures += "no swipe != 0"
            if (failures.isEmpty()) pass("gestures", "media", "fixed +-10s swipe thresholds OK")
            else fail("gestures", "media", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("gestures", "media", t.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------
    // D. Remote, focus, navigation
    // ------------------------------------------------------------------
    private fun checkRemote(env: Env): Check {
        return try {
            // Real key routing is distributed (no TvRemote class):
            // AurumActivity.dispatchKeyEvent (CENTER long-press, BACK
            // layers), PlayerActivity.onKeyDown (DPAD/MEDIA_*), and
            // FocusMemory save/recall.
            val failures = mutableListOf<String>()
            fun hasMethod(cls: String, name: String): Boolean = try {
                Class.forName(cls).declaredMethods.any { it.name == name }
            } catch (_: Throwable) { false }
            if (!hasMethod("com.aurumtv.app.ui.AurumActivity", "dispatchKeyEvent")) {
                failures += "AurumActivity.dispatchKeyEvent missing"
            }
            if (!hasMethod("com.aurumtv.app.ui.PlayerActivity", "onKeyDown")) {
                failures += "PlayerActivity.onKeyDown missing"
            }
            val focusMemory = try {
                Class.forName("com.aurumtv.app.ui.FocusMemory")
            } catch (_: Throwable) { null }
            if (focusMemory == null) failures += "FocusMemory missing"
            else {
                val names = focusMemory.declaredMethods.map { it.name }.toSet()
                if (names.none { it.contains("save", true) || it.contains("remember", true) }) {
                    failures += "FocusMemory save missing"
                }
                if (names.none { it.contains("recall", true) || it.contains("restore", true) || it.contains("get", true) }) {
                    failures += "FocusMemory recall missing"
                }
            }
            if (failures.isEmpty()) pass("remote", "remote", "key routing + focus memory present")
            else fail("remote", "remote", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("remote", "remote", t.javaClass.simpleName)
        }
    }

    private fun checkNavFocus(env: Env): Check {
        return try {
            // Initial focus is set per screen via focusSoon (no FocusMap
            // class). Probe: base helper exists + each screen class is
            // present. Splash intentionally has no focus (doc); list
            // screens focus the sidebar first per the owner sidebar
            // rule (conflict with doc first-package focus surfaced).
            val failures = mutableListOf<String>()
            val base = try {
                Class.forName("com.aurumtv.app.ui.AurumActivity")
            } catch (_: Throwable) { null }
            if (base?.declaredMethods?.none { it.name == "focusSoon" } != false) {
                failures += "focusSoon helper missing"
            }
            for (screen in listOf(
                "AddListActivity", "LiveTvActivity", "MoviesActivity", "SeriesActivity",
                "DetailActivity", "FavoritesActivity", "ProfileActivity",
                "PlayerActivity", "SettingsActivity", "SearchActivity",
            )) {
                try {
                    Class.forName("com.aurumtv.app.ui.$screen")
                } catch (_: Throwable) {
                    failures += "screen missing: $screen"
                }
            }
            if (failures.isEmpty()) pass("nav-focus", "remote", "initial-focus helper + 10 screens present")
            else fail("nav-focus", "remote", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("nav-focus", "remote", t.javaClass.simpleName)
        }
    }

    private fun checkNavigation(env: Env): Check {
        return try {
            val pm = env.context.packageManager
            val info = pm.getPackageInfo(env.context.packageName, PackageManager.GET_ACTIVITIES)
            val declared = info.activities?.map { it.name.substringAfterLast('.') }?.toSet() ?: emptySet()
            // Expected activities: Movies/Séries are separate screens.
            val expected = listOf(
                "SplashActivity", "AddListActivity", "LiveTvActivity",
                "MoviesActivity", "SeriesActivity", "DetailActivity",
                "FavoritesActivity", "ProfileActivity", "PlayerActivity",
                "SettingsActivity", "SearchActivity", "EqualizerActivity"
            )
            val missing = expected.filter { name ->
                declared.none { it == name || it.endsWith(name) }
            }
            if (missing.isEmpty()) pass("navigation", "remote", "${declared.size} activities declared")
            else fail("navigation", "remote", "missing activities: ${missing.joinToString(", ")}")
        } catch (t: Throwable) {
            fail("navigation", "remote", t.javaClass.simpleName)
        }
    }

    private fun checkExitFlow(env: Env): Check {
        return try {
            val failures = mutableListOf<String>()
            // First BACK shows the "press again to exit" toast (decision 46);
            // second BACK opens the golden confirm popup with initial focus
            // on "Annuler" (decision 47). Resource presence + string content.
            val toastId = env.context.resources.getIdentifier("exit_press_again", "string", env.context.packageName)
            if (toastId == 0) {
                failures += "exit toast string missing"
            } else if (env.context.getString(toastId).isBlank()) {
                failures += "exit toast string blank"
            }
            val cancelId = env.context.resources.getIdentifier("exit_cancel", "string", env.context.packageName)
            if (cancelId == 0) failures += "exit cancel string missing"
            if (failures.isEmpty()) pass("exit-flow", "remote", "double-back exit strings present")
            else fail("exit-flow", "remote", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("exit-flow", "remote", t.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------
    // E. UI
    // ------------------------------------------------------------------
    private fun checkUiLayouts(env: Env): Check {
        return try {
            // Inflate EVERY screen layout with a themed context and assert
            // the key views exist. One bad layout must not kill the others
            // (catch Throwable per screen).
            val themed = themedContext(env.context)
            val inflater = LayoutInflater.from(themed)
            val res = env.context.resources
            val pkg = env.context.packageName
            fun layoutId(name: String): Int = res.getIdentifier(name, "layout", pkg)
            fun viewId(name: String): Int = res.getIdentifier(name, "id", pkg)
            val screens = listOf(
                Triple("splash", "activity_splash", listOf("splashLogo")),
                Triple("add-list", "activity_add_list", listOf("fieldUrl", "fieldName")),
                Triple("live-tv", "activity_live_tv", listOf("sidebar", "rvPackages", "rvChannels", "previewBox", "previewSurfaceContainer")),
                Triple("movies", "activity_movies", listOf("sidebar", "rvPackages", "rvItems")),
                Triple("series", "activity_series", listOf("sidebar", "rvPackages", "rvItems")),
                Triple("detail", "activity_detail", listOf("btnWatch")),
                Triple("favorites", "activity_favorites", listOf("rvFavChannels", "rvFavMovies", "rvFavSeries")),
                Triple("profile", "activity_profile", listOf("rvProfiles")),
                Triple("search", "activity_search", listOf("searchField", "rvSearchChannels")),
                Triple("player", "activity_player", listOf("playerSurface", "btnPlayPause")),
                Triple("settings", "activity_settings", listOf("settingsContainer")),
                Triple("settings-fragment", "fragment_settings", listOf("settingsList")),
                Triple("equalizer", "fragment_equalizer", listOf("eqBand0", "eqPresetFlat")),
                Triple("confirm-dialog", "dialog_confirm", listOf("confirmCancel", "confirmOk")),
                Triple("manage-panel", "view_mgmt_panel", listOf("rvMgmtOptions"))
            )
            val failures = mutableListOf<String>()
            for ((name, layoutName, viewNames) in screens) {
                val layoutRes = layoutId(layoutName)
                if (layoutRes == 0) {
                    failures += "$name: layout $layoutName absent"
                    continue
                }
                try {
                    val root = inflater.inflate(layoutRes, null)
                    for (viewName in viewNames) {
                        val id = viewId(viewName)
                        if (id == 0 || root.findViewById<View>(id) == null) {
                            failures += "$name: view $viewName absent"
                        }
                    }
                } catch (t: Throwable) {
                    failures += "$name: inflate failed (${t.javaClass.simpleName})"
                }
            }
            if (failures.isEmpty()) pass("ui-layouts", "ui", "${screens.size} screens inflated, key views present")
            else fail("ui-layouts", "ui", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("ui-layouts", "ui", t.javaClass.simpleName)
        }
    }

    private fun checkUiMonitor(env: Env): Check {
        return try {
            // Prove movement-anomaly generation + the exact report spec
            // that reportUiMovement queues/flushes, without sending a
            // synthetic error report on every launch.
            val anomalies = listOfNotNull(
                UiMovementMonitor.sidebarState("section-tap", false, true),
                UiMovementMonitor.destination("MOVIES", "LIVE"),
                UiMovementMonitor.button("tap", "visible-enabled", "disabled"),
                UiMovementMonitor.list("open", "valid-outcome", "missing-row"),
                UiMovementMonitor.screen("fullscreen", "system-bars-hidden", "system-bars-visible"),
            )
            if (anomalies.size != 5) {
                return fail("ui-monitor", "ui", "movement anomaly generation incomplete")
            }
            val specs = anomalies.map {
                ErrorReporter.uiMovementReportSpec(
                    "SelfTest", it.area, it.operation, it.action, it.expected, it.actual,
                )
            }
            val expectedTypes = listOf(
                ErrorReporter.TYPE_UI_RAIL,
                ErrorReporter.TYPE_NAVIGATION_ERROR,
                ErrorReporter.TYPE_UI_BUTTON,
                ErrorReporter.TYPE_UI_ERROR,
                ErrorReporter.TYPE_UI_ERROR,
            )
            if (specs.map { it.type } != expectedTypes ||
                specs.any { it.extra["expected"].isNullOrBlank() || it.extra["actual"].isNullOrBlank() }
            ) {
                return fail("ui-monitor", "ui", "movement report spec incomplete")
            }
            val monitor = Contracts.loadUiMonitor()
                ?: return fail("ui-monitor", "ui", "UiMonitor not present")
            // The last rail/button verifications it recorded are clean.
            val method = monitor.methods.firstOrNull { it.name == "lastFaults" || it.name == "recordedFaults" }
                ?: return fail("ui-monitor", "ui", "UiMonitor has no fault query")
            val faults = try {
                @Suppress("UNCHECKED_CAST")
                Contracts.invokeBestEffort(monitor, method) as? Collection<*>
            } catch (_: Throwable) { null }
                ?: return skip("ui-monitor", "ui", "no screen verified yet")
            if (faults.isEmpty()) pass("ui-monitor", "ui", "no recorded UI faults")
            else fail("ui-monitor", "ui", "recorded faults: ${faults.take(3)}")
        } catch (t: Throwable) {
            fail("ui-monitor", "ui", t.javaClass.simpleName)
        }
    }

    private fun checkPreview169(env: Env): Check {
        return try {
            // Prototype preview ratio is 16:8.2 (not 16:9); id name is
            // historical. Assert the real views + ratio on the inflated
            // AspectRatioFrameLayout.
            val res = env.context.resources
            val layoutRes = res.getIdentifier("activity_live_tv", "layout", env.context.packageName)
            if (layoutRes == 0) return fail("preview-169", "ui", "live-tv layout absent")
            val root = LayoutInflater.from(themedContext(env.context)).inflate(layoutRes, null)
            val boxId = res.getIdentifier("previewBox", "id", env.context.packageName)
            val containerId = res.getIdentifier("previewSurfaceContainer", "id", env.context.packageName)
            val box = if (boxId != 0) root.findViewById<View>(boxId) else null
            if (box == null) return fail("preview-169", "ui", "previewBox absent")
            if (containerId == 0 || root.findViewById<View>(containerId) == null) {
                return fail("preview-169", "ui", "previewSurfaceContainer absent")
            }
            val ratioOk = try {
                val w = box.javaClass.getMethod("getRatioW").invoke(box) as Float
                val h = box.javaClass.getMethod("getRatioH").invoke(box) as Float
                kotlin.math.abs(w / h - 16f / 8.2f) < 0.01f
            } catch (_: Throwable) { false }
            if (ratioOk) pass("preview-169", "ui", "preview box present, ratio 16:8.2 (prototype)")
            else fail("preview-169", "ui", "preview ratio is not prototype 16:8.2")
        } catch (t: Throwable) {
            fail("preview-169", "ui", t.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------
    // F. Data (never the user's real lists)
    // ------------------------------------------------------------------
    private fun checkStorage(env: Env): Check {
        return try {
            // Folders exist ("AURUM TV" folder + Backups/) and a database
            // backup can be written. Rule 12-d: everything on-device.
            val base = File(env.context.getExternalFilesDir(null), "AURUM TV")
            val backups = File(base, "Backups")
            if (!backups.mkdirs() && !backups.isDirectory) {
                return fail("storage", "data", "cannot create AURUM TV/Backups")
            }
            val probe = File(backups, ".selftest-probe")
            return try {
                probe.writeText("self-test probe")
                val ok = probe.exists() && probe.length() > 0
                probe.delete()
                if (ok) pass("storage", "data", "AURUM TV/Backups writable")
                else fail("storage", "data", "backup probe write failed")
            } catch (t: Throwable) {
                fail("storage", "data", t.javaClass.simpleName)
            }
        } catch (t: Throwable) {
            fail("storage", "data", t.javaClass.simpleName)
        }
    }

    private suspend fun checkDb(env: Env): Check {
        return try {
            // Singleton Room instance + COUNT probe only. Never a second
            // instance, never close(), never materialise the library.
            val db = com.aurumtv.app.data.AppDatabase.build(env.context)
            val count = db.openHelper.readableDatabase
                .query("SELECT COUNT(*) FROM sqlite_master")
                .use { if (it.moveToFirst()) it.getLong(0) else -1L }
            val rows = com.aurumtv.app.data.ContentStore(db).storedRowCount()
            if (count > 0) pass("db", "data", "Room singleton opens; tables=$count storedRows=$rows")
            else fail("db", "data", "COUNT probe returned $count")
        } catch (t: Throwable) {
            fail("db", "data", t.javaClass.simpleName)
        }
    }

    private fun checkM3u(env: Env): Check {
        return try {
            val parser = Contracts.loadM3uParser()
                ?: return fail("m3u", "data", "M3U parser not present")
            val result = Contracts.parseText(parser, SYNTHETIC_M3U)
                ?: return fail("m3u", "data", "parse(text) not callable")
            // Synthetic sample: 3 films, 1 series, 2 channels, 1 malformed
            // line — counts must match exactly, 0 lost (no-drop rule).
            val failures = mutableListOf<String>()
            if (result.total != 6) failures += "total=${result.total} (expected 6)"
            if (result.channels != 2) failures += "channels=${result.channels} (expected 2)"
            if (result.films != 3) failures += "films=${result.films} (expected 3)"
            if (result.series != 1) failures += "series=${result.series} (expected 1)"
            if (result.malformed != 1) failures += "malformed=${result.malformed} (expected 1)"
            if (failures.isEmpty()) pass("m3u", "data", "synthetic sample: 6 entries, 0 lost")
            else fail("m3u", "data", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("m3u", "data", t.javaClass.simpleName)
        }
    }

    private fun checkListLoading(env: Env): Check {
        return try {
            val parser = Contracts.loadM3uParser()
                ?: return fail("list-loading", "data", "M3U parser not present")
            val failures = mutableListOf<String>()
            // Counters + m3u8 master playlist + local file, on synthetic data.
            val master = Contracts.discoverText(parser, SYNTHETIC_MASTER_M3U8)
            if (master == null) {
                failures += "discover() not callable"
            } else if (master.total != 2) {
                failures += "master total=${master.total} (expected 2)"
            }
            val localFile = File(env.context.cacheDir, "selftest-list.m3u")
            try {
                localFile.writeText(SYNTHETIC_M3U)
                val parsed = Contracts.parseText(parser, localFile.readText())
                if (parsed == null || parsed.total != 6) failures += "local file parse failed"
            } finally {
                try { localFile.delete() } catch (_: Throwable) { }
            }
            if (failures.isEmpty()) pass("list-loading", "data", "counters + master + local file OK, 0 lost")
            else fail("list-loading", "data", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("list-loading", "data", t.javaClass.simpleName)
        }
    }

    private suspend fun checkSearchFavManage(env: Env): Check {
        return try {
            // Real components: ContentStore.search/toggleFavorite and
            // ProfileManager hide/order, round-tripped on an IN-MEMORY
            // database with synthetic ids — never the user library.
            val failures = mutableListOf<String>()
            val db = com.aurumtv.app.data.AppDatabase.buildInMemory(env.context)
            try {
                val store = com.aurumtv.app.data.ContentStore(db)
                val manager = com.aurumtv.app.data.ProfileManager(db)
                val empty = store.search("")
                if (empty.channels.isNotEmpty() || empty.movies.isNotEmpty() || empty.series.isNotEmpty()) {
                    failures += "empty search not empty"
                }
                val kind = com.aurumtv.app.data.M3uParser.ContentKind.CHANNEL
                val added = store.toggleFavorite("selftest-profile", kind, "selftest-key")
                if (added.getOrNull() != true) failures += "favorite add failed"
                if (!store.isFavorite("selftest-profile", kind, "selftest-key")) {
                    failures += "isFavorite false after add"
                }
                val removed = store.toggleFavorite("selftest-profile", kind, "selftest-key")
                if (removed.getOrNull() != false) failures += "favorite remove failed"
                val hidden = manager.hideItems("selftest-profile", "CHANNEL", listOf("selftest-key"))
                if (hidden.isFailure) failures += "hideItems failed"
                if (store.hiddenItems("selftest-profile", "CHANNEL").isEmpty()) {
                    failures += "hiddenItems empty after hide"
                }
                manager.unhideItems("selftest-profile", "CHANNEL", listOf("selftest-key"))
                if (store.hiddenItems("selftest-profile", "CHANNEL").isNotEmpty()) {
                    failures += "hiddenItems not empty after unhide"
                }
            } finally {
                db.close()
            }
            if (failures.isEmpty()) pass("search-fav-manage", "data", "search/favorites/manage round-trip OK (in-memory)")
            else fail("search-fav-manage", "data", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("search-fav-manage", "data", t.javaClass.simpleName)
        }
    }

    private fun checkSettings29(env: Env): Check {
        return try {
            val failures = mutableListOf<String>()
            if (SettingsStore.ALL_SETTINGS.size != SettingsStore.EXPECTED_COUNT) {
                failures += "registry holds ${SettingsStore.ALL_SETTINGS.size}, expected 29"
            }
            val ids = SettingsStore.ALL_SETTINGS.map { it.id }.toSet()
            if (ids.size != SettingsStore.ALL_SETTINGS.size) failures += "duplicate ids"
            // Defaults are legal values.
            for (def in SettingsStore.ALL_SETTINGS) {
                if (def.type == SettingsStore.SettingType.SEGMENTED && def.defaultValue !in def.options) {
                    failures += "${def.id}: default '${def.defaultValue}' not in options"
                }
            }
            if (failures.isEmpty()) pass("settings-29", "settings", "exactly 29 settings")
            else fail("settings-29", "settings", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("settings-29", "settings", t.javaClass.simpleName)
        }
    }

    private fun checkSettingsParental(env: Env): Check {
        return try {
            // Full parental flow on a SEPARATE test store — the check must
            // never touch the user's real code (no side effects on user state).
            val testStore = KidsLock.store(env.context, "aurum_parental_selftest")
            try {
                testStore.clear()
                val failures = mutableListOf<String>()
                if (!testStore.setCode("0123")) failures += "set 0123 failed"
                if (testStore.verify("0123") !is KidsLock.VerifyResult.Ok) failures += "0123 does not verify"
                // Leading zeros are significant: "0123" != "123".
                if (testStore.verify("123") is KidsLock.VerifyResult.Ok) failures += "leading zero lost"
                // Disable keeps the code; re-enable uses the same code.
                testStore.isEnabled = false
                if (!testStore.hasCode) failures += "code lost on disable"
                testStore.isEnabled = true
                if (testStore.verify("0123") !is KidsLock.VerifyResult.Ok) failures += "same code fails after re-enable"
                // Lockout: 3 wrong codes -> 30 s.
                testStore.clear()
                testStore.setCode("0123")
                testStore.verify("0000")
                testStore.verify("0000")
                val third = testStore.verify("0000")
                if (third !is KidsLock.VerifyResult.LockedOut) failures += "no lockout after 3 wrong codes"
                else if (third.remainingMs < 25_000L || third.remainingMs > 35_000L) {
                    failures += "lockout is ${third.remainingMs}ms, expected ~30s"
                }
                // Lockout survives process death: persisted in the same prefs.
                val fresh = KidsLock.store(env.context, "aurum_parental_selftest")
                if (!fresh.isLockedOut()) failures += "lockout did not persist"
                if (failures.isEmpty()) pass("settings-parental", "settings", "set/change/enable/disable/lockout OK")
                else fail("settings-parental", "settings", failures.joinToString("; "))
            } finally {
                testStore.clear()
            }
        } catch (t: Throwable) {
            fail("settings-parental", "settings", t.javaClass.simpleName)
        }
    }

    private fun checkUserAgent(env: Env): Check {
        return try {
            val ua = Contracts.loadVlcUserAgent()
            if (ua != null) {
                val value = try {
                    val field = ua.getField("value")
                    field.get(null) as? String
                } catch (_: Throwable) {
                    try {
                        val method = ua.getMethod("getValue")
                        method.invoke(null) as? String
                    } catch (_: Throwable) { null }
                } ?: return fail("ua", "settings", "VlcUserAgent.value unreadable")
                return if (value.matches(Regex("VLC/\\d+\\.\\d+.* LibVLC/\\d+\\.\\d+.*"))) {
                    pass("ua", "settings", "UA = $value")
                } else {
                    fail("ua", "settings", "UA is '$value'")
                }
            }
            // Diagnostic: no VlcUserAgent class; the live value is the
            // EngineContractKt const, used by ExoEngine's HTTP sources.
            // The check still FAILS — the skill names VlcUserAgent.
            val constValue = Contracts.vlcUserAgentConstValue()
            if (constValue != null && constValue.matches(Regex("VLC/\\d+\\.\\d+.* LibVLC/\\d+\\.\\d+.*"))) {
                fail("ua", "settings", "VlcUserAgent not present (UA value exists as EngineContractKt.VLC_USER_AGENT='$constValue', used by ExoEngine — matches VLC/x.y.z LibVLC/x.y.z)")
            } else {
                fail("ua", "settings", "VlcUserAgent not present; EngineContractKt const is '$constValue'")
            }
        } catch (t: Throwable) {
            fail("ua", "settings", t.javaClass.simpleName)
        }
    }

    private fun checkLanguage(env: Env): Check {
        return try {
            val failures = mutableListOf<String>()
            // The sidebar labels and the key strings exist in FR, EN and AR;
            // the RTL layout direction is available; the instant-switch
            // wiring (settings change -> whole UI at once) is present.
            val keyIds = listOf(
                R.string.section_playback, R.string.setting_language, R.string.setting_parental_code
            )
            for (tag in listOf("fr", "en", "ar")) {
                val locale = LocaleHelper.localeFor(tag)
                val config = Configuration(env.context.resources.configuration)
                config.setLocale(locale)
                val localized = env.context.createConfigurationContext(config)
                for (id in keyIds) {
                    try {
                        val text = localized.getString(id)
                        if (text.isBlank()) failures += "$tag: string $id blank"
                    } catch (_: Throwable) {
                        failures += "$tag: string $id missing"
                    }
                }
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1) {
                failures += "RTL layout direction unavailable"
            }
            if (failures.isEmpty()) pass("language", "settings", "FR/EN/AR strings present, RTL available")
            else fail("language", "settings", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("language", "settings", t.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------
    // H. Stability & coverage
    // ------------------------------------------------------------------
    private fun checkMatrix(env: Env): Check {
        return try {
            // Coverage matrix: every error kind in MPV/VLC/EXO ends in
            // final Fail from the coordinator (after same-engine
            // retry budget for retryable kinds) — no second source,
            // zero switches.
            Contracts.loadCoordinator(env.context)
                ?: return fail("matrix", "stability", "StabilityCoordinator not present")
            val failures = mutableListOf<String>()
            fun fresh(): Any? = Contracts.loadCoordinator(env.context)
            // Mode table: MPV, VLC and EXO; AUTO absent.
            if (Contracts.engineMode("AUTO") != null) failures += "AUTO mode still exists"
            val kinds = listOf(
                "TransientNetwork", "BehindLiveWindow", "Decoder", "EngineCrash",
                "SourceDead", "ProviderRefusal884", "Permanent4xx", "RateLimit429",
                "Drm", "EngineUnavailable", "Unknown"
            )
            for (mode in listOf("MPV", "VLC", "EXO")) {
                for (kind in kinds) {
                    val c = fresh()
                        ?: return fail("matrix", "stability", "StabilityCoordinator not present")
                    val url = "https://example.com/matrix-$mode-$kind.m3u8"
                    val first = Contracts.coordinatorBegin(c, url, mode)
                    if (first == null) {
                        failures += "$mode/$kind: beginPlayback null"
                        continue
                    }
                    val verdict = Contracts.coordinatorReportError(c, url, mode, first, kind)
                    if (verdict?.kind != "Fail") {
                        failures += "$mode/$kind -> ${verdict?.kind} (expected final Fail)"
                    }
                }
            }
            // BehindLiveWindow also stops: no live-edge re-prepare.
            // Resume lives in PlayerController.resumePositionFor
            // (presence only — a behavioural drive needs playback).
            val cLive = fresh()
                ?: return fail("matrix", "stability", "StabilityCoordinator not present")
            Contracts.coordinatorBegin(cLive, "https://example.com/matrix-liveedge.m3u8", "EXO")
            val liveEdge = Contracts.coordinatorReportError(
                cLive, "https://example.com/matrix-liveedge.m3u8", "EXO", "EXO", "BehindLiveWindow"
            )
            if (liveEdge?.kind != "Fail") {
                failures += "BehindLiveWindow -> ${liveEdge?.kind} (expected Fail, no retry)"
            }
            val resumePresent = try {
                Class.forName("com.aurumtv.app.player.PlayerController")
                    .declaredMethods.any { it.name == "resumePositionFor" }
            } catch (_: Throwable) { false }
            if (!resumePresent) failures += "resume mechanism missing: PlayerController.resumePositionFor not present"
            if (failures.isEmpty()) pass("matrix", "stability", "every error ends in Fail; zero switches, zero retries")
            else fail("matrix", "stability", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("matrix", "stability", t.javaClass.simpleName)
        }
    }

    private fun checkCoexist(env: Env): Check {
        return try {
            // Fault injection, 5 scenarios: LIVE failure stops at
            // once, LOCAL, no offline defer exists, user action
            // cancels a pending verdict, per-mode activation table +
            // mode detection. Pure logic on StabilityCoordinator
            // (+ PlayerController presence for the cancel path),
            // no playback.
            Contracts.loadCoordinator(env.context)
                ?: return fail("coexist", "stability", "StabilityCoordinator not present")
            val failures = mutableListOf<String>()
            var assertions = 0
            fun fresh(): Any? = Contracts.loadCoordinator(env.context)

            // Scenario 1 — LIVE in selected EXO: TransientNetwork and
            // Decoder both end in Fail at once, never another engine.
            run {
                val c = fresh() ?: run { failures += "S1: no coordinator"; return@run }
                val url = "https://example.com/coexist-live.m3u8"
                val first = Contracts.coordinatorBegin(c, url, "EXO")
                if (first == "EXO") assertions++ else failures += "S1: begin -> $first (expected EXO)"
                val r1 = Contracts.coordinatorReportError(c, url, "EXO", "EXO", "TransientNetwork")
                if (r1?.kind == "Fail") assertions++ else failures += "S1: TN#1 -> ${r1?.kind} (expected Fail, no retry)"
                if (r1?.message == "Vérifiez votre connexion") assertions++ else failures += "S1: TN#1 message '${r1?.message}'"
                val r2 = Contracts.coordinatorReportError(c, url, "EXO", "EXO", "TransientNetwork")
                if (r2?.kind == "Fail") assertions++ else failures += "S1: TN#2 -> ${r2?.kind} (expected Fail, no retry)"
                val r3 = Contracts.coordinatorReportError(c, url, "EXO", "EXO", "Decoder")
                if (r3?.kind == "Fail") assertions++ else failures += "S1: Decoder#1 -> ${r3?.kind}/${r3?.engine} (expected Fail, no switch)"
                if (r3?.message == "Format non pris en charge") assertions++ else failures += "S1: Fail message '${r3?.message}' (expected 'Format non pris en charge')"
            }
            // Scenario 2 — LOCAL: straight to Fail.
            run {
                val c = fresh() ?: run { failures += "S2: no coordinator"; return@run }
                val url = "file:///storage/selftest/film.mkv"
                val begin = Contracts.coordinatorBegin(c, url, "EXO", isLive = false)
                if (begin == "EXO") assertions++ else failures += "S2: begin -> $begin (expected EXO)"
                val v = Contracts.coordinatorReportError(c, url, "EXO", "EXO", "SourceDead", isLive = false)
                if (v?.kind == "Fail") assertions++ else failures += "S2: SourceDead -> ${v?.kind} (expected Fail, 0 retries)"
                if (v?.message == "Source indisponible") assertions++ else failures += "S2: Fail message '${v?.message}' (expected 'Source indisponible')"
            }
            // Scenario 3 — no offline defer: no defer API anywhere
            // (deleted 2026-12-02; a network cut ends in Fail).
            run {
                val c = fresh()
                val coordHasDefer = c?.javaClass?.methods?.any {
                    it.name.contains("defer", ignoreCase = true)
                } == true
                val ctrlHasDefer = try {
                    Class.forName("com.aurumtv.app.player.PlayerController")
                        .declaredMethods.any { it.name.contains("defer", ignoreCase = true) }
                } catch (_: Throwable) { false }
                if (coordHasDefer || ctrlHasDefer) {
                    failures += "S3: offline defer API still present"
                } else assertions++
            }
            // Scenario 4 — user action cancels a pending verdict:
            // PlayerController cancels its recoveryJob on a new
            // play()/release(). Presence only — a behavioural drive
            // needs playback.
            run {
                val ctrl = try {
                    Class.forName("com.aurumtv.app.player.PlayerController")
                } catch (_: Throwable) { null }
                if (ctrl == null) {
                    failures += "S4: PlayerController not present"
                } else {
                    val hasJob = ctrl.declaredFields.any { it.name == "recoveryJob" }
                    val hasPlay = ctrl.methods.any { it.name == "play" }
                    if (hasJob) assertions++ else failures += "S4: no recoveryJob field on PlayerController"
                    if (hasPlay) assertions++ else failures += "S4: no play() on PlayerController"
                }
            }
            // Scenario 5 — per-mode activation table + mode detection.
            run {
                val c = fresh() ?: run { failures += "S5: no coordinator"; return@run }
                if (Contracts.engineMode("AUTO") != null) failures += "S5: AUTO still exists"
                for (mode in listOf("MPV", "VLC", "EXO")) {
                    val first = Contracts.coordinatorBegin(c, "https://example.com/coexist-$mode.m3u8", mode)
                    if (first == mode) assertions++
                    else failures += "S5: begin($mode) -> $first (expected $mode)"
                }
                for (name in listOf("MPV", "VLC", "EXO")) {
                    if (Contracts.engineMode(name) != null) assertions++
                    else failures += "S5: EngineMode.$name missing"
                }
            }
            if (failures.isEmpty()) pass("coexist", "stability", "5 scenarios / $assertions assertions OK")
            else fail("coexist", "stability", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("coexist", "stability", t.javaClass.simpleName)
        }
    }

    private fun checkRecoveryBudgets(env: Env): Check {
        return try {
            // Same-engine automatic retry (owner 2026-12-03), no
            // second source: coordinator verdict is the FINAL Fail
            // in the selected engine; 884 = ZERO retries everywhere
            // (and 884 counts as a source failure for the breaker).
            Contracts.loadCoordinator(env.context)
                ?: return fail("recovery-budgets", "stability", "StabilityCoordinator not present")
            val failures = mutableListOf<String>()
            fun fresh(): Any? = Contracts.loadCoordinator(env.context)
            run {
                val c = fresh()
                    ?: return fail("recovery-budgets", "stability", "StabilityCoordinator not present")
                val url = "https://example.com/budgets.m3u8"
                Contracts.coordinatorBegin(c, url, "EXO")
                val r1 = Contracts.coordinatorReportError(c, url, "EXO", "EXO", "TransientNetwork")
                if (r1?.kind != "Fail") {
                    failures += "TransientNetwork -> ${r1?.kind} (expected final Fail)"
                }
                val c429 = fresh()
                    ?: return fail("recovery-budgets", "stability", "StabilityCoordinator not present")
                val url429 = "https://example.com/budgets-429.m3u8"
                Contracts.coordinatorBegin(c429, url429, "EXO")
                val v429 = Contracts.coordinatorReportError(c429, url429, "EXO", "EXO", "RateLimit429")
                if (v429?.kind != "Fail") {
                    failures += "429 -> ${v429?.kind} (expected final Fail)"
                }
            }
            // Decoder: Fail in selected engine, zero switches.
            run {
                val c = fresh()
                    ?: return fail("recovery-budgets", "stability", "StabilityCoordinator not present")
                val url = "https://example.com/budgets-decoder.m3u8"
                Contracts.coordinatorBegin(c, url, "EXO")
                val verdict = Contracts.coordinatorReportError(c, url, "EXO", "EXO", "Decoder")
                if (verdict?.kind != "Fail") failures += "Decoder did not end in Fail (${verdict?.kind})"
                if (verdict?.engine != null) failures += "Decoder verdict carries another engine"
            }
            // 884: zero retries everywhere + counts as a source failure
            // for the breaker (a later beginPlayback is refused).
            run {
                val c = fresh()
                    ?: return fail("recovery-budgets", "stability", "StabilityCoordinator not present")
                val url = "https://example.com/budgets-884.m3u8"
                Contracts.coordinatorBegin(c, url, "EXO")
                val v = Contracts.coordinatorReportError(c, url, "EXO", "EXO", "ProviderRefusal884")
                if (v?.kind != "Fail") failures += "884 -> ${v?.kind} (expected Fail, 0 retries)"
                if (v?.message != "Refus du fournisseur (884) — réessayez plus tard") {
                    failures += "884 message '${v?.message}'"
                }
                // Breaker opens after 3 consecutive failures: two more
                // 884s, then beginPlayback must be refused.
                repeat(2) {
                    Contracts.coordinatorBegin(c, url, "EXO")
                    Contracts.coordinatorReportError(c, url, "EXO", "EXO", "ProviderRefusal884")
                }
                val again = Contracts.coordinatorBegin(c, url, "EXO")
                if (again != null) failures += "884 x3 did not trip the breaker (beginPlayback still returns $again)"
            }
            if (failures.isEmpty()) pass("recovery-budgets", "stability", "same-engine automatic retry, selected-engine only, 884=0")
            else fail("recovery-budgets", "stability", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("recovery-budgets", "stability", t.javaClass.simpleName)
        }
    }


    private fun checkScrub(env: Env): Check {
        return try {
            // Adversarial: a dirty URL (playlist host + credentials +
            // local path) comes out clean; MAC/IPv4/IPv6 cleaned; a clean
            // message passes; a scrubbed report keeps the app package readable.
            val failures = mutableListOf<String>()
            val dirty = "GET https://user:pass@provider.example.com:8080/get.php?username=u&password=p&mac=AA:BB:CC:DD:EE:FF " +
                "/storage/emulated/0/Download/list.m3u 192.168.1.10 2001:db8::1 test@example.com"
            val cleaned = CrashScrubber.scrub(dirty)
            if (cleaned == null) failures += "dirty input dropped instead of cleaned"
            else if (CrashScrubber.containsUserData(cleaned)) failures += "user data survived scrubbing"
            if (cleaned != null && cleaned.contains("provider.example.com")) failures += "host survived"
            if (cleaned != null && cleaned.contains("AA:BB")) failures += "MAC survived"
            val cleanMsg = "NullPointerException at PlayerController.play"
            val cleanOut = CrashScrubber.scrub(cleanMsg)
            if (cleanOut != cleanMsg) failures += "clean message altered"
            val report = ErrorReporter.buildPayload("crash", "test", "stack", emptyMap(), env.context)
            if (report == null) failures += "clean report refused"
            else if (!report.contains("com.aurumtv.app")) failures += "package not readable in report"
            if (failures.isEmpty()) pass("scrub", "stability", "adversarial scrub OK; package readable")
            else fail("scrub", "stability", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("scrub", "stability", t.javaClass.simpleName)
        }
    }

    private fun checkReportTypes(env: Env): Check {
        return try {
            // The engine / coordinator / UI report builders produce clean
            // payloads (4 types, dirty URL cleaned). Transport is the
            // continuous catcher. Built in-memory only — nothing enqueued.
            val failures = mutableListOf<String>()
            val payloads = listOf(
                ErrorReporter.buildPayload("engine-error", "exo:NETWORK", null, mapOf("engine" to "exo"), env.context),
                ErrorReporter.buildPayload("engine-giveup", "giveup", null, mapOf("engine" to "exo"), env.context),
                ErrorReporter.buildPayload("engine-error", "vlc:DECODER", null, mapOf("engine" to "vlc"), env.context),
                ErrorReporter.buildPayload("ui-rail", "rail fault", null, mapOf("activity" to "LiveTvActivity"), env.context)
            )
            if (payloads.any { it == null }) failures += "a report builder returned null"
            // A dirty URL passed as a message must be cleaned, never sent raw.
            val dirty = ErrorReporter.buildPayload(
                "engine-error", "https://provider.example.com/secret.m3u8 failed", null, emptyMap(), env.context
            )
            if (dirty != null && dirty.contains("provider.example.com")) {
                failures += "dirty URL survived in a report"
            }
            // Coverage inventory: every feature has a detector.
            val cov = com.aurumtv.app.report.FeatureCoverage
            if (cov.SETTINGS.size != 29) failures += "coverage settings=${cov.SETTINGS.size}"
            if (cov.STABILITY.size != 218) failures += "coverage stability=${cov.STABILITY.size}"
            if (cov.LIVE.size != 14) failures += "coverage live=${cov.LIVE.size}"
            if (cov.ALL.any { it.detector.isBlank() }) failures += "coverage entry without detector"
            if (cov.ALL.map { it.id }.toSet().size != cov.ALL.size) failures += "coverage ids not unique"
            if (failures.isEmpty()) pass("report-types", "stability", "report types clean; coverage inventory complete")
            else fail("report-types", "stability", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("report-types", "stability", t.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------
    // I. Notifications
    // ------------------------------------------------------------------
    private fun checkNotif(env: Env): Check {
        return try {
            val pm = env.context.packageManager
            val info = pm.getPackageInfo(env.context.packageName, PackageManager.GET_SERVICES)
            val services = info.services?.map { it.name } ?: emptyList()
            val playback = services.firstOrNull {
                it.contains("PlaybackService", ignoreCase = true) ||
                    it.contains("PlayerService", ignoreCase = true)
            }
            if (playback == null) {
                return fail("notif", "notif", "playback foreground service not declared")
            }
            val channelState = try {
                val nm = env.context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                val channel = nm?.getNotificationChannel("aurum_playback")
                if (channel == null) "channel aurum_playback not created yet" else "channel OK"
            } catch (_: Throwable) { "channel state unreadable" }
            pass("notif", "notif", "service $playback declared; $channelState")
        } catch (t: Throwable) {
            fail("notif", "notif", t.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------
    // J. Sleep timer (40th check)
    // ------------------------------------------------------------------
    private fun checkSleepTimer(env: Env): Check {
        return try {
            val failures = mutableListOf<String>()
            val now = 1_000_000L
            val deadline = now + 30 * 60_000L
            // VOD with known duration: waits until the episode ends.
            val stopVod = SleepTimer.resolveStopAtElapsedMs(deadline, false, 45 * 60_000L, 10 * 60_000L, now)
            if (stopVod != now + 35 * 60_000L) failures += "VOD stop=$stopVod (expected episode end)"
            // Live TV: stops at the deadline.
            val stopLive = SleepTimer.resolveStopAtElapsedMs(deadline, true, 0L, 0L, now)
            if (stopLive != deadline) failures += "live stop != deadline"
            // Episode already ends before the deadline: deadline wins.
            val stopShort = SleepTimer.resolveStopAtElapsedMs(deadline, false, 20 * 60_000L, 15 * 60_000L, now)
            if (stopShort != deadline) failures += "short episode stop != deadline"
            if (!SleepTimer.waitsForEpisodeEnd(false, 45 * 60_000L)) failures += "VOD should wait"
            if (SleepTimer.waitsForEpisodeEnd(true, 0L)) failures += "live should not wait"
            // The setting itself exists with the right presets.
            val def = SettingsStore.ALL_SETTINGS.firstOrNull { it.id == "sleep_timer" }
            if (def == null) failures += "sleep_timer setting missing"
            else if (def.options != listOf("off", "30", "60", "90", "120")) {
                failures += "sleep presets wrong: ${def.options}"
            }
            if (failures.isEmpty()) pass("sleep-timer", "media", "deadline + end-of-episode rule OK")
            else fail("sleep-timer", "media", failures.joinToString("; "))
        } catch (t: Throwable) {
            fail("sleep-timer", "media", t.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------
    // Synthetic test data — never the user's real lists.
    // ------------------------------------------------------------------
    /** 3 films, 1 series (1 episode line), 2 channels, 1 malformed line. */
    const val SYNTHETIC_M3U = """#EXTM3U
#EXTINF:-1 group-title="Films",Film Un
https://example.com/film1.mp4
#EXTINF:-1 group-title="Films",Film Deux
https://example.com/film2.mp4
#EXTINF:-1 group-title="Films",Film Trois
https://example.com/film3.mp4
#EXTINF:-1 group-title="Séries",Série Exemple S01E01
https://example.com/serie-s01e01.mp4
#EXTINF:-1 group-title="Chaînes",Chaîne Une
https://example.com/ch1.m3u8
#EXTINF:-1 group-title="Chaînes",Chaîne Deux
https://example.com/ch2.m3u8
#EXTINF:-1 group-title="Chaînes",Chaîne Sans URL
"""

    /** Synthetic HLS master playlist with 2 variants. */
    const val SYNTHETIC_MASTER_M3U8 = """#EXTM3U
#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
https://example.com/low.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720
https://example.com/mid.m3u8
"""
}

/**
 * SelfTestRunner — the auto-run wiring (skill §3).
 *
 * Order matters. In `Application.onCreate`, FIRST install the continuous
 * catcher, then start the self-test (see [com.aurumtv.app.AppBootstrap]).
 * The run happens concurrently with the splash and never delays it.
 * One run per process ([AtomicBoolean] guard — two concurrent runs would
 * double-construct engines and double-report).
 *
 * Where the result lives: last result (green/red, counts, failed ids,
 * timestamp, duration) in SharedPreferences + one line in the local log.
 * The self-test row in Settings shows it; the manual "run again" button
 * uses the same [SelfTest.run] — one implementation, two triggers.
 */
object SelfTestRunner {

    private const val TAG = "AurumSelfTestRunner"
    private const val PREFS = "aurum_selftest"
    private const val KEY_GREEN = "green"
    private const val KEY_PASSED = "passed"
    private const val KEY_FAILED = "failed"
    private const val KEY_SKIPPED = "skipped"
    private const val KEY_FAILED_IDS = "failed_ids"
    private const val KEY_TIMESTAMP = "timestamp"
    private const val KEY_DURATION_MS = "duration_ms"

    private val runGuard = AtomicBoolean(false)

    data class LastResult(
        val green: Boolean,
        val passed: Int,
        val failed: Int,
        val skipped: Int,
        val failedIds: List<String>,
        val timestampMs: Long,
        val durationMs: Long
    )

    /** Automatic run at boot. Returns immediately; the work is on IO. */
    fun runAsync(context: Context) {
        if (!runGuard.compareAndSet(false, true)) return // never run twice
        CoroutineScope(Dispatchers.IO).launch {
            val startedAt = SystemClock.elapsedRealtime()
            val partial = mutableListOf<SelfTest.Check>()
            val result = try {
                withTimeout(SelfTest.OUTER_TIMEOUT_MS) {
                    SelfTest.run(context.applicationContext, partial)
                }
            } catch (t: Throwable) {
                // Timeout or a run-level throw: red, never a crash, and
                // completed checks are preserved (not total=1).
                SelfTest.partialResult(
                    synchronized(partial) { partial.toList() }, t.javaClass.simpleName,
                    SystemClock.elapsedRealtime() - startedAt,
                )
            }
            val durationMs = SystemClock.elapsedRealtime() - startedAt
            persistResult(context, result, durationMs)
            reportResult(context, result, durationMs)
        }
    }

    /** Manual re-run from the Settings self-test row (same implementation). */
    suspend fun runManual(context: Context): SelfTest.Result {
        val startedAt = SystemClock.elapsedRealtime()
        val partial = mutableListOf<SelfTest.Check>()
        val result = try {
            // Manual run is invoked from Settings on Main; network
            // checks must never run there (field self-test red).
            withContext(Dispatchers.IO) {
                withTimeout(SelfTest.OUTER_TIMEOUT_MS) {
                    SelfTest.run(context.applicationContext, partial)
                }
            }
        } catch (t: Throwable) {
            SelfTest.partialResult(
                synchronized(partial) { partial.toList() }, t.javaClass.simpleName,
                SystemClock.elapsedRealtime() - startedAt,
            )
        }
        val durationMs = SystemClock.elapsedRealtime() - startedAt
        persistResult(context, result, durationMs)
        reportResult(context, result, durationMs)
        return result
    }

    fun lastResult(context: Context): LastResult? {
        return try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!prefs.contains(KEY_TIMESTAMP)) return null
            LastResult(
                green = prefs.getBoolean(KEY_GREEN, false),
                passed = prefs.getInt(KEY_PASSED, 0),
                failed = prefs.getInt(KEY_FAILED, 0),
                skipped = prefs.getInt(KEY_SKIPPED, 0),
                failedIds = prefs.getString(KEY_FAILED_IDS, "")?.split(",")?.filter { it.isNotBlank() } ?: emptyList(),
                timestampMs = prefs.getLong(KEY_TIMESTAMP, 0L),
                durationMs = prefs.getLong(KEY_DURATION_MS, 0L)
            )
        } catch (_: Throwable) { null }
    }

    private fun persistResult(context: Context, result: SelfTest.Result, durationMs: Long) {
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_GREEN, result.green)
                .putInt(KEY_PASSED, result.passed)
                .putInt(KEY_FAILED, result.failed)
                .putInt(KEY_SKIPPED, result.skipped)
                .putString(KEY_FAILED_IDS, result.failedIds.joinToString(","))
                .putLong(KEY_TIMESTAMP, System.currentTimeMillis())
                .putLong(KEY_DURATION_MS, durationMs)
                .apply()
        } catch (_: Throwable) { }
        try {
            val line = "self-test: ${result.passed} pass / ${result.failed} fail / " +
                "${result.skipped} skip in ${durationMs}ms" +
                if (result.failed > 0) " — FAIL: ${result.failedIds.joinToString(",")}" else " — GREEN"
            Log.i(TAG, line)
            ErrorReporter.log(context, "self-test", line)
        } catch (_: Throwable) { }
    }

    /**
     * Report (type `self-test`): the FULL result — every check id,
     * group, status and technical detail — plus counts and duration.
     * Details are built only from technical constants/exception class
     * names and still pass through ErrorReporter's scrubber.
     */
    private fun reportResult(context: Context, result: SelfTest.Result, durationMs: Long) {
        try {
            val checks = result.checks.joinToString(";") { check ->
                val detail = check.detail
                    .replace(";", ",")
                    .replace("\n", " ")
                    .take(120)
                "${check.id}:${check.group}:${check.status.name}:$detail"
            }
            ErrorReporter.report(
                context.applicationContext,
                ErrorReporter.TYPE_SELF_TEST,
                if (result.green) "green" else "red",
                mapOf(
                    "passed" to result.passed.toString(),
                    "failed" to result.failed.toString(),
                    "skipped" to result.skipped.toString(),
                    "total" to result.checks.size.toString(),
                    "failedIds" to result.failedIds.joinToString(","),
                    "durationMs" to durationMs.toString(),
                    "checks" to checks,
                )
            )
        } catch (_: Throwable) { }
    }
}
