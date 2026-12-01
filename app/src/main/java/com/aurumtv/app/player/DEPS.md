# Player module — Gradle dependencies

Dependencies the files in `com.aurumtv.app.player` need **beyond the
scaffold's base set**. Versions verified 2026-12-01. Family rule: latest
**stable** only — no alpha/beta/RC/EAP.

> Note on skill pins: the `media3-*` skills in `~/workspace/custom-skills`
> pin Media3 **1.10.1** in their metadata, but the family rule (latest
> stable) wins: **1.11.1** is the current stable release
> (developer.android.com, "Latest Update November 25, 2026"). The
> `libvlc-kotlin-wrapper` skill likewise says "verify the latest stable
> 3.x at use time" — that is **3.7.8** below.

## Required

| Artifact | Version | Why |
|---|---|---|
| `androidx.media3:media3-exoplayer` | **1.11.1** | ExoPlayer — the primary engine (`ExoEngine.kt`). |
| `androidx.media3:media3-datasource` | **1.11.1** | `HttpEngineDataSource` (preferred, API 34+) + `DefaultHttpDataSource` fallback (`ExoEngine.kt`). Also pulls in `media3-common`. |
| `org.videolan.android:libvlc-all` | **3.7.8** | libVLC — the second engine (`VlcEngine.kt`). Latest stable 3.x (Nov 24, 2026). Do NOT use the 4.0.x line: it is EAP-only (`4.0.0-eap29`) and its wrapper API drifts from 3.x. |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | latest stable | `StateFlow` / scopes in `PlayerController.kt`, `VlcEngine.kt` (event Channel). Add only if the scaffold base set does not already include it. |
| `io.github.midasvo:libmpv` | **1.4.0** | mpv 0.42.0 + FFmpeg 9.1 + libplacebo, all four ABIs, min API 26, 16 KB-page aligned (NDK 30). Kotlin wrapper `dev.jdtech.mpv.MPVLib`. Owner-approved 2026-12-01. |

```kotlin
// gradle/libs.versions.toml — pin, do not float
// media3 = "1.11.1"
// libvlcAll = "3.7.8"
// libmpv = "1.4.0"
//
// app/build.gradle.kts
// implementation("androidx.media3:media3-exoplayer:${libs.versions.media3.get()}")
// implementation("androidx.media3:media3-datasource:${libs.versions.media3.get()}")
// implementation("org.videolan.android:libvlc-all:${libs.versions.libvlcAll.get()}")
// implementation("io.github.midasvo:libmpv:${libs.versions.libmpv.get()}")
```

## Deliberately NOT added

| Candidate | Why not |
|---|---|
| `androidx.media3:media3-datasource-okhttp` / Cronet | Not needed: the stack order is HttpEngine (API 34+) → `DefaultHttpDataSource`. OkHttp/Cronet only if the app standardises on them (it does not). |
| `com.google.android.exoplayer` (old ExoPlayer 2.x) | Dead: Media3 is the only ExoPlayer. |

## mpv — IMPLEMENTED (owner-approved 2026-12-01)

`MpvEngine.kt` is a real `MPVLib` implementation since 2026-12-01
(owner approved the midasvo AAR; the stub is gone). API verified with
`javap` on the 1.4.0 AAR's `classes.jar` (2026-12-01) — every member
used is confirmed present: `MPVLib.create/init/destroy/attachSurface/
detachSurface/command/commandWithResult/setOptionString/
setPropertyBoolean/setPropertyDouble/getPropertyDouble`,
`eventFlow()`, `booleanPropertyFlow` / `doublePropertyFlow` /
`stringPropertyFlow`, `setLogcatLevel`,
`MpvPlayerEvent.EndFile(reason, error)`,
`MpvEndFileReason.MPV_END_FILE_REASON_*`,
`MpvLogLevel.MPV_LOG_LEVEL_WARN`.

- Startup (README order, exact): `create` → options before `init()`
  (`gpu-context=android`, `hwdec=mediacodec`, `volume-max=200`,
  `ao=audiotrack`, `user-agent` = the VLC UA (rule 12-b),
  `network-timeout=15`) → `init()` → volume property → attach surface
  → `force-window=yes`, `vo=gpu` → `loadfile` (on a background thread;
  it can block on the network).
- `Playing` only once `time-pos` is strictly advancing (same proof as
  VLC: Playing event + advancing TimeChanged) — the preview never stays
  black after a fallback.
- `END_FILE` ERROR → `PlaybackError.Unknown` (mpv error code only, never
  a URL); EOF → `Ended` (VOD) / `SourceDead` (live); STOP → Ended.
  mpv cannot see HTTP 884 — the app's HTTP client owns 884 detection,
  as for VLC. Zero retries inside the engine; the coordinator decides.
- Min API 26 guard: on API 23–25 `prepare()` fails cleanly with
  `EngineUnavailable` — the ladder continues (Exo → VLC), never a crash.
- Logcat capped at WARN: mpv's verbose/info lines include the URLs it
  opens. Reports carry only the engine id, the mpv error code and the
  end-file reason.
- FFmpeg isolation (§6): the AAR keeps its own `.so` names
  (`libmpv.so` + FFmpeg libs, separate from libVLC's); lazy init
  (created only when mpv is actually chosen); no shared native state.
- R8: `minifyEnabled = false` in this build, so no keep rules are
  needed; if minify is ever enabled, keep `dev.jdtech.mpv.*`.
- GPL-3.0 (decision 45): licence texts are bundled in the app
  (`res/raw/gpl_3_0.txt`, `gpl_2_0.txt`, `lgpl_2_1.txt`) with the
  component list and the source offer in `res/raw/licences_notice.txt`.
  A screen to display them is a decision for the owner (no such screen
  exists in the interactive prototype).

### Verify at use (on a real device / at CI — not claims)

- HTTPS playback: mpv 0.42 sends http(s) through libcurl by default
  and the build ships no CA bundle of its own. If a stream fails with
  a TLS error, the midasvo-documented fallback is `curl-enabled=no`
  (back to FFmpeg's own networking).
- `hwdec-current` is observed (mediacodec expected on
  hardware-decodable streams); software fallback is mpv's own
  behaviour when mediacodec cannot initialise.
- Buffer-profile translation (`cache-secs` / demuxer options) is not
  wired: the Controller passes no buffer profile to any engine, so
  mpv runs on its defaults, like ExoPlayer/VLC here.
- The 200% volume boost on the mpv path is unproven on-device until
  a real device measures it (same verify-at-use as the other engines).

### How mpv became real (history — do not re-derive)

Upstream `mpv-android/mpv-android` releases publish **APKs only**
(per-ABI APKs + universal). No standalone `libmpv.so` asset exists.
Its README states: "mpv-android is not a library/module (AAR) you can
import into your app." (The GitHub API check hit the unauthenticated
rate limit on this shared IP, but the releases page itself — APKs only
— confirms the same fact.)
Extracting `.so` files out of the mpv-android APK was rejected: the
APK's `libmpv.so` ships without the JNI bridge and without the
versioned FFmpeg companions it was linked against, and an APK is not a
library distribution channel. Nothing was copied from any Zeno folder.
The midasvo AAR is the workspace's recommended route
(`libmpv-android` skill §1) — one dependency, no NDK work, no `.so`
files placed by hand. `~/workspace/apps/aurum-tv/app/src/main/jniLibs/`
does not exist and must not be created for mpv.

## Verification notes for the build agent

- `IVLCVout` method names in `VlcEngine.kt` are marked "verify at use"
  in the `libvlc-kotlin-wrapper` skill: confirm them against the pinned
  `libvlc-all` 3.7.8 AAR at compile time.
- `GainAudioProcessor` debug RMS meter is off by default
  (`debugRmsEnabled = false`); the +6 dB boost claim still needs
  real-device measurement (android-volume-boost §4) — it is **not**
  verified by this code alone.
- `VlcEngine.setVolumeGain` assumes libVLC accepts 0–200; if the linked
  build clamps at 100, the >100% boost is fake on the VLC path and must
  be reported, not hidden (android-volume-boost §13 verify-at-use).
