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

```kotlin
// gradle/libs.versions.toml — pin, do not float
// media3 = "1.11.1"
// libvlcAll = "3.7.8"
//
// app/build.gradle.kts
// implementation("androidx.media3:media3-exoplayer:${libs.versions.media3.get()}")
// implementation("androidx.media3:media3-datasource:${libs.versions.media3.get()}")
// implementation("org.videolan.android:libvlc-all:${libs.versions.libvlcAll.get()}")
```

## Deliberately NOT added

| Candidate | Why not |
|---|---|
| `androidx.media3:media3-datasource-okhttp` / Cronet | Not needed: the stack order is HttpEngine (API 34+) → `DefaultHttpDataSource`. OkHttp/Cronet only if the app standardises on them (it does not). |
| `com.google.android.exoplayer` (old ExoPlayer 2.x) | Dead: Media3 is the only ExoPlayer. |

## mpv — default engine (owner decision 2026-12-02)

Three user-selectable engines: **mpv (default) / VLC / ExoPlayer**.
There is NO automatic switching between engines — the switching
executor code was deleted by owner order 2026-12-02; the selected
engine alone plays and failure shows a clear error.

`MpvEngine.kt` implements `IPlayerEngine` on the midasvo AAR
`io.github.midasvo:libmpv:1.4.0` (mpv 0.42.0 + FFmpeg 9.1 +
libplacebo, GPL-3.0-or-later; licence text in `res/raw/gpl_3_0.txt`).
The AAR requires `minCompileSdk=37`, so the app compiles on
compileSdk 37 (targetSdk stays 36, minSdk stays 23; libmpv itself
needs API 26+, guarded in `MpvEngine` — on API 23-25 it reports
unavailable and VLC/ExoPlayer remain usable). Native libraries of
mpv and VLC ship under distinct names; the only shared file is the
NDK `libc++_shared.so`, resolved with `pickFirsts` in
`app/build.gradle.kts`.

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
- `IVLCVout.Callback` in libVLC 3.7.8 has ONLY `onSurfacesCreated` /
  `onSurfacesDestroyed` (verified by javap on the 3.7.8 AAR, 2026-12-02):
  the `onNewVideoLayout` override (belongs to the separate
  `IVLCVout.OnNewVideoLayoutListener`, passed to `attachViews(listener)`)
  and the `onHardwareAccelerationError` override (no such callback in
  3.7.8 — HW failures surface as generic errors, same-engine recovery handles them)
  were DELETED from `VlcEngine.kt`. The surface is wired with
  `setVideoSurface(surface, null)` + `addCallback(voutCallback)`
  (`setVideoSurface` takes a `SurfaceHolder`, not a callback), and both
  detach paths (`attachVout` with no surface, `stopPlayer`) call
  `removeCallback(voutCallback)`.
