# DEPS.md — Settings / Self-Test / Crash-Catcher / Update (AURUM TV)

Dependencies, manifest entries, Application wiring, and integration
contracts for the files in `com.aurumtv.app.settings`,
`com.aurumtv.app.selftest`, `com.aurumtv.app.report`,
`com.aurumtv.app.update`, and `com.aurumtv.app.AppBootstrap`.

## 1. Gradle dependencies beyond the scaffold's base set

| Dependency | Used by | Why |
|---|---|---|
| `androidx.security:security-crypto:1.1.0` (latest stable) | `KidsLock.ParentalCodeStore` | EncryptedSharedPreferences (Keystore-backed) for the parental code hash + salt (`kids-lock` §2, `mobile-security-skill`). Falls back to plain SharedPreferences only if the Keystore path fails on the device. |
| `androidx.lifecycle:lifecycle-process:2.8.7` (latest stable) | `CrashCatcher.registerBackgroundFlush` | ProcessLifecycleOwner ON_STOP drain of the report queue (`continuous-crash-catcher` §7). The call is reflection-based, so the code compiles without it — but without it the background flush silently does not run. |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` (same version as the project's coroutines) | `SelfTestRunner`, `UpdateChecker` | IO dispatch, `withTimeout` (self-test 10 s budget), download progress. If the scaffold already has it, nothing to add. |
| `androidx.room:room-runtime` | `SelfTest` (`db` check, via reflection) | Only needed at runtime by the database module itself; the self-test opens the Room DB through reflection so it compiles without Room on the classpath. No direct dependency required for these files. |

No other new dependencies. No Sentry, no Crashlytics, no third-party
cloud (rule 12-d). No xCrash, no ACRA, no Obtainium, no Play Core
in-app updates (all rejected by the skills — see below).

## 2. Manifest entries (scaffold agent — please add)

```xml
<!-- Self-update: install the downloaded APK via a PackageInstaller session. -->
<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />
<!-- Sleep timer backstop (exact alarms, API 31+) + reboot re-registration. -->
<uses-permission android:name="android.permission.SCHEDULE_EXACT_ALARM" />
<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />
<!-- Playback foreground service (type mediaPlayback, API 34 enforces it). -->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" />

<application ...>
    <!-- Install-result receiver: our own session result only. -->
    <receiver
        android:name="com.aurumtv.app.update.UpdateInstallReceiver"
        android:exported="false" />
    <!-- Sleep-timer alarm backstop + reboot re-registration. -->
    <receiver
        android:name="com.aurumtv.app.settings.SleepTimer$SleepTimerAlarmReceiver"
        android:exported="false" />
    <receiver
        android:name="com.aurumtv.app.settings.SleepTimer$BootReceiver"
        android:exported="false">
        <intent-filter>
            <action android:name="android.intent.action.BOOT_COMPLETED" />
        </intent-filter>
    </receiver>
</application>
```

`android:allowBackup`: the encrypted parental-code prefs file
(`aurum_parental.xml`) must be excluded from backup/restore to another
device (the Keystore key does not travel; a restored hash with a lost
key bricks the lock). Confirm the exclusion mechanism at integration
time (`kids-lock` §2, verify-at-use).

## 3. Application wiring (scaffold agent — one line)

```kotlin
class AurumApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppBootstrap.init(this)   // FIRST thing in onCreate
    }

    override fun attachBaseContext(base: Context) {
        // Language (FR/EN/AR): every Activity starts in the chosen locale.
        super.attachBaseContext(LocaleHelper.wrap(base))
    }
}
```

`AppBootstrap.init` runs, in order: crash handler → ANR watchdog →
ApplicationExitInfo → session markers → queue flush → background-flush
registration → self-test (async, never blocks launch) → sleep-timer
re-arm → update auto-check (1.5 s, only when setting #27 is on) →
KidsLock session reset → session-start marker.

Every Activity must call `LocaleHelper.wrap(base)` in
`attachBaseContext` (or the language setting will not apply to it).
The Settings host recreates after a language change
(`SettingsStore.SettingsHost.onLanguageChanged`).

## 4. SettingsHost contract (UI agent — SettingsActivity)

`SettingsFragment` is hosted in the FragmentContainerView
`id=settingsContainer` and talks to the host only through
`SettingsStore.SettingsHost`:
- `openEqualizer()` — show `EqualizerFragment`.
- `onManageLists()` — open add-list / refresh (plan §13 A#9).
- `onResetListsConfirmed()` — perform the list reset (order/hide/lock/
  move/rename cleared, added lists removed; the parental code stays set).
  The fragment already showed the confirmation and, when the lock is
  enabled, asked for the code first.
- `onLanguageChanged()` — recreate so the whole UI switches at once.

## 5. Settings consumers (who reads each typed getter)

| Setting (id) | Getter | Consumer |
|---|---|---|
| `engine` | `engineMode` | PlayerController / EngineRouter (4 modes: auto/exo/vlc/mpv). Applies from the next playback; never mid-playback. |
| `hw_decode` | `hwDecode` | Player engines (HW decode on/off). |
| `buffer_size` | `bufferProfile` | Player buffer profile (low/balanced/high/max). |
| `auto_reconnect`, `resume_after_network_cut`, `reconnect_attempts` | … | StabilityCoordinator / L1 retry (three-layer-recovery). |
| `skip_intro`, `skip_credits`, `autoplay_next_episode` | … | PlayerController (chapter/timing-based, never guessed). |
| `background_playback`, `pip_auto` | … | Playback service / PiP. |
| `sleep_timer` | `sleepTimerMinutes` | Playback service: `SleepTimer` deadline + end-of-episode wait (decision 42) + `AudioFxManager.fadeOutForSleep` (20 s, own gain line, restore in `finally`). The AlarmManager backstop is in `SleepTimer`. |
| `volume_boost_200` | `volumeBoost200` | Audio path: `AudioFxManager.boostFactor` (200% = +6.02 dB). |
| `equalizer_enabled` | `equalizerEnabled` | `AudioFxManager` (attach on `onAudioSessionIdChanged`, never once in `onCreate`). |
| `chromecast` | `chromecastEnabled` | Cast agent. |
| `live_latency`, `low_latency_mode`, `live_catchup`, `preload_neighbors` | … | Live player / zapping. |
| `timeshift` | `timeshiftEnabled` | Timeshift module. **Buffer = 30 min, cap = 500 MB (decision 43) — INTERNAL ONLY, never in Settings or any user-visible text.** |
| `lower_quality_after_cuts` | `lowerQualityAfterCuts` | ABR fallback. OFF by default; when the user enables it explicitly it overrides the max-quality promise for that stream. |
| `dns` | `dnsProvider` | Network agent (`DnsConfig` — DoH resolve of example.com in the self-test). |
| `audio_delay` | `audioDelayMs` | Audio path (`audio-sync` skill: AudioProcessor delay / libvlc_audio_set_delay / mpv audio-delay). |
| `dual_subtitles`, `subtitle_offset`, `online_subtitles` | … | Subtitle agent (OpenSubtitles key is user opt-in storage). |
| `adapt_refresh_rate` | `adaptRefreshRate` | Display mode switching (50/60 Hz). |
| `deinterlace` | `deinterlaceMode` | Deinterlace agent (`runtime-deinterlacing`: VLC-preferred route). |
| `parental_adult_categories`, `kids_lock`, `parental_code` | `isParentalLockActive()` | Every gate: package open, zap, Favorites open, search open, reset lists. Locking never asks for the code; unlocking always asks (decision 41). Locked search results show name + poster, synopsis hidden. |
| `new_packages_visible` | `newPackagesVisible` | List import (new provider packages stay visible). |
| `language` | `languageTag` | `LocaleHelper` (instant whole-UI switch + RTL for Arabic). |
| `gold_theme` | `goldTheme` | Theme agent. |
| `tmdb_metadata` | `tmdbMetadata` | TMDB agent (`tmdb-android`: user-key opt-in storage). |
| `error_reports` | `errorReportsEnabled` | `ErrorReporter` (ON by default; when off, nothing is enqueued or sent — the local log still records). |
| `check_updates_startup` | `checkUpdatesAtStartup` | `AppBootstrap` (auto-check gate). |
| `stats_for_nerds` | `statsForNerds` | Player HUD overlay. |

## 6. Self-test integration contracts (reflection targets)

`SelfTest` + `Contracts` probe sibling modules by reflection so this
code compiles standalone. When a contract is unmet, the check FAILS
with a precise detail (skill P-08). The PRIMARY driver is the real,
landed `StabilityCoordinator` (`com.aurumtv.app.player`):

- Coordinator: `chainFor(mode)` (AUTO = ExoPlayer→VLC→mpv, one attempt
  per engine; pinned modes never switch), `beginPlayback(item, mode):
  EngineId?`, `reportError(item, mode, currentEngine, error):
  LadderDecision` (`RetrySameEngine(delayMs)` / `TryEngine(engine)` /
  `Fail(message)`), `reportFreeze` / `reportPlaying`; constants
  `MAX_SAME_ENGINE_RETRIES = 2` (= 3 attempts), `RATE_LIMIT_DELAY_MS =
  10_000`, `RECOVERY_WALL_CAP_MS = 30_000`, `MAX_RECOVERIES_PER_10S =
  8`; messages `USER_MESSAGE_884`, `USER_MESSAGE_SOURCE_DEAD`,
  `USER_MESSAGE_UNSUPPORTED_FORMAT`, `USER_MESSAGE_NETWORK`,
  `USER_MESSAGE_DRM`, `USER_MESSAGE_GENERIC` ("Lecture impossible").
- `PlayerController` (real): `EngineMode { AUTO, EXO, VLC, MPV }`,
  `PlaybackItem(url, title, isLive)`, `engineMode` (default AUTO),
  `setEngine(mode)`, `resumePositionFor`, `recoveryJob` field.
  **No `stop()` method, no defer/offline API, no alternate-URL field
  on `PlaybackItem`** — L3 failover and the offline-defer scenario
  FAIL until those exist (see §7).
- `EngineContract` (real): `EngineId { EXO, VLC, MPV }`, `PlaybackError`
  sealed class (TransientNetwork, BehindLiveWindow, Decoder,
  EngineCrash, SourceDead, ProviderRefusal884, Permanent4xx, RateLimit429,
  Drm, EngineUnavailable, Unknown), `VLC_USER_AGENT =
  "VLC/3.7.8 LibVLC/3.7.8"` (used by ExoEngine's HTTP data sources).
  `IPlayerEngine` has NO `selectAudioTrack` / `selectSubtitleTrack` /
  `audioSessionId` — the audio/subs checks FAIL until they exist.
- LITERAL skill probes (still asserted, still FAIL with diagnostics):
  `EngineRouter.firstEngine(PlaySource, Mode, Engine)` /
  `nextEngine(Engine)`; `PlaySource(id, title, uri, isLive, subtitleUri?)`;
  `DnsConfig.resolve(host)` (diagnostic falls back to the real
  `DnsModule.buildDoh` in `com.aurumtv.app.data`); `VlcUserAgent.value`
  (diagnostic reads the real `EngineContractKt.VLC_USER_AGENT` const).
- `M3uParser` (real, `com.aurumtv.app.data`, object): `parse(text):
  ParseResult` (entries + malformedLines), `parse(reader, onProgress)`,
  `discover(reader, onProgress): Discovery`, `M3uEntry.kind` in
  CHANNEL / FILM / SERIES.
- `AppDatabase` (real, `com.aurumtv.app.data`, Room, `aurum-tv.db`) —
  the `db` check opens the existing database file and runs
  `SELECT COUNT(*) FROM sqlite_master`. Never `dao.all()`.
- `WatchdogSupervisor` with W1–W6 registered + a counters object.
- `TvRemote` (key routing + focus memory), `FocusMap.initialFocus(screen)`,
  `GestureHandler` seek method (10 dp → ±10 s),
  `UiMonitor` fault query, `UriGuard` validation method.
- Layouts/activities/strings the self-test looks up by name:
  `activity_splash`, `activity_add_list`, `activity_live_tv`,
  `activity_vod`, `activity_detail`, `activity_favorites`,
  `activity_profiles`, `activity_player`, `activity_settings`,
  `fragment_settings`, `fragment_equalizer`, `dialog_exit`,
  `dialog_manage`; activities `SplashActivity`, `AddListActivity`,
  `LiveTvActivity`, `VodActivity`, `DetailActivity`,
  `FavoritesActivity`, `ProfilesActivity`, `PlayerActivity`,
  `SettingsActivity`; strings `lecture_impossible` (must contain
  «Lecture impossible» in French), `exit_press_again`, `exit_cancel`;
  style `Theme_AurumTv` (falls back to `Theme_DeviceDefault` when absent).

## 7. Open issues (need the coordinator / parent)

1. **Crash-reporter endpoint URL** — `ErrorReporter.REPORT_ENDPOINT_URL`
   is empty. Reports go to the shared crash-reporter worker (the same
   endpoint Zeno TV uses) with `"app": "aurum-tv"`. While empty, reports
   queue locally (cap 100, fsync) and the flush is skipped; nothing is
   ever sent anywhere else. Fill in the URL — do not point it at a
   third-party cloud.
2. **`.sha256` publishing is mandatory** — `UpdateChecker` refuses to
   install when the release has no `<apk>.sha256` asset, or when the
   digest mismatches. The release process (CI) must publish the digest
   next to every APK.
3. **Exact-alarm permission** — on API 31+, if the user denies
   `SCHEDULE_EXACT_ALARM`, the sleep-timer backstop degrades to
   inexact (`setAndAllowWhileIdle`) and the UI must say so
   («Minuteur approximatif»). The setting text does not promise
   exactness; the player sheet should show the approximate note when
   `AlarmManager.canScheduleExactAlarms()` is false.
4. **Encrypted-prefs backup exclusion** — see §2 (`allowBackup`).
5. **Self-test red until siblings land** — several checks FAIL by design
   until the sibling modules exist (router, watchdogs, focus map,
   remote, search, favorites, layouts, activities). That is the check
   doing its job (P-08), not a defect in this code. The `failedIds` in
   the report name exactly what is missing. Already landed and now
   driving the coordinator/matrix/coexist/budget checks: engines,
   `StabilityCoordinator`, `PlayerController`, `M3uParser`, `AppDatabase`,
   `DnsModule`, `EngineContractKt.VLC_USER_AGENT`.
6. **Decision 38 violation in another agent's file** — the UI agent's
   `app/src/main/res/values/strings_ui.xml:124` contains
   `<string name="grid_quality">Qualité</string>`. Raised to the parent;
   that string must be renamed/removed.
7. **prototype-fidelity skill §2 inventory is stale** — it says Settings
   has "42 options"; decision 38 makes it 41.
8. **Fonts not bundled** — the prototype uses Outfit (body) + Cinzel
   (titles); neither is bundled in the native app as far as can be
   seen. Per prototype-fidelity §5.4 a missing font stops the build and
   never gets a silent substitute — the coordinator/owner must supply
   the fonts.
9. **Local screenshot verification is blocked** — no Android SDK/kotlinc
   in this VM; the emulator boots under TCG but APK install fails
   repeatedly (system_server dies, established 2026-12-01). No screen
   can be claimed 100% yet; the coach's real phone remains the final
   visual judge (prototype-fidelity §1 rule 7).
10. **18 decisions surfaced to the owner** (final report, items 1–18):
    plan-41 vs prototype-~39 Settings controls; AUTO first-engine
    routing; L3 failover (no alternate-URL field); audio/subtitle track
    selection + `audioSessionId`; live-edge seek; offline defer;
    coexist assertion count (26 achieved vs skill's 28); coexist S1
    drive reading; L1 "3 attempts" reading; pinned-mode failure
    wording («Lecture impossible» vs «تعذر التشغيل»); EQ range ±15 vs
    ±12 dB; EQ extras (preamp/bass-boost/virtualizer/curve); PIN pad vs
    password field; self-test result placement; class-name shapes
    (`EngineRouter`/`DnsConfig`/`VlcUserAgent` vs the real names);
    section title "Qualité d'image" vs "Traitement d'image"; sleep-timer
    option sets (plan 30/60/90/120 vs prototype 15/30/60).

## 8. Skills applied (see the final report for the full list)

Custom (WHAT/HOW per the owner's rules): aurum-self-test,
continuous-crash-catcher, github-self-update, kids-lock, sleep-timer,
timeshift-dvr, three-layer-recovery, multi-engine-coordination,
runtime-watchdogs, local-database (§9 scrubbing, §6 logging),
android-audio-effects, mobile-security-skill, aurum-tv-navigation
(focus map, cited by the self-test), m3u-parser (parser contract +
synthetic sample), prototype-fidelity (v47 tokens, screen spec,
validation method — Settings/EQ/PIN screens remapped to its tokens;
see §7 items 7–10 for its gaps). GitHub collections (up-to-date
general knowledge): google-anr-audit-and-fix (ANR risk rules applied
to the handler/queue code — no blocking work on Main), awesome-android-
testing (test pyramid — the pure-logic unit tests), kotlin-coroutines-
expert (structured concurrency: no GlobalScope, IO dispatcher,
per-check timeouts), android-unit-testing / testing-coroutines-with-
runtest (test shape). Rejected after reading: xCrash, ACRA,
Crashlytics/Sentry, Play Core in-app updates, Obtainium, Shizuku
silent install, lock-task / Android Management API as the parental
lock, WorkManager as the sleep-timer primary, CountDownTimer in an
Activity.

## 9. Prototype fidelity — per-screen status (honest, no rounding up)

- **Settings**: sections renamed to the prototype's card titles
  ("Tampon & stabilité du direct", "Traitement d'image"), shared
  tokens (colors, 56×30 toggle pill, 14.5/12.5/13.5sp, 9dp rows,
  22dp screen padding, gold focus gradient + dark text), single-column
  RecyclerView list instead of the prototype's 2-column card grid,
  plan's 41 controls instead of the prototype's ~39. **Not 100%** —
  layout structure + control set differ (see final report items 1, 16).
- **Equalizer**: 4 named presets + Custom, title + back button,
  segmented styling, reset as a ghost button. **Not 100%** — no preamp
  slider, no bass boost, no virtualizer, no EQ curve visualization,
  no subtitle (dB-range conflict), horizontal band rows instead of the
  prototype's vertical sliders.
- **PIN pad**: follows the kids-lock skill (3×4 D-pad pad, dots only);
  the prototype shows a password input field. **Not 100%** by the
  prototype's form (see final report item 13).
- **Self-test result**: a status row in Settings with manual re-run;
  the prototype has NO self-test screen (only the auto-test toggle).
  **Not 100%** — placement is an addition vs the prototype (item 14).
- **Update screens**: no update screen exists in the prototype; the
  auto-check runs silently 1.5 s after launch and the download uses
  PackageInstaller. **No prototype screen to match.**
- **No live screenshots exist** for any screen (see §7 item 9), so no
  screen can be claimed 100% yet even where the code follows the
  tokens.
