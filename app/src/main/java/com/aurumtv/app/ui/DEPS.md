# UI dependencies (package `com.aurumtv.app.ui`)

Gradle dependencies the UI layer needs **beyond the scaffold's base set**.
The scaffold agent owns the Gradle files; this file is the UI agent's
request list. All of these are stable releases only (owner rule
2026-11-29: latest **stable**, no alpha/beta/RC).

## Required

| Dependency | Why the UI needs it | Used by |
|---|---|---|
| `io.coil-kt:coil:2.7.0` | Async poster/logo loading off the UI thread (§43 speed: no image decoding while scrolling; `coil.load` in row/detail binding) | `SearchRowAdapter`, `FavRowAdapter`, `MoviesActivity`, `SeriesActivity`, `DetailActivity` |
| `androidx.lifecycle:lifecycle-runtime-ktx:2.9.4` | `lifecycleScope` — every DB read in the UI runs on `Dispatchers.IO` through it | All activities, `ManagementPanel`, `AddListSheet` |
| `androidx.appcompat:appcompat:1.7.1` | `AppCompatActivity` base | `AurumActivity` |
| `androidx.recyclerview:recyclerview:1.3.2` | All lists (packages, channels, movies, series, favourites, search, settings rows, episodes, management rows) | All adapters + activities |
| `androidx.core:core-ktx:1.17.0` | `WindowInsetsControllerCompat` (fullscreen, API-safe — never direct API-30 calls) | `AurumActivity` |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2` | `StateFlow.collect` for player state, `delay` ticker | `PlayerActivity` |

## Assumed present (scaffold base set — verify, do not add twice)

- `androidx.activity:activity-ktx` (`OnBackPressedDispatcher`, `ActivityResultContracts.OpenDocument`)
- `androidx.fragment:fragment-ktx`
- `androidx.room:room-runtime` + `room-ktx` (data layer; UI only calls it)
- Kotlin stdlib

## Deliberately NOT used

- **No Compose** — the task specifies Views (`res/layout/`). The
  compose-ui / compose-animations / compose-navigation /
  awesome-compose-* / leanback-to-compose-tv-migration skills were
  consulted, but only their transferable principles were applied
  (10-foot UI, focus zoom, overscan padding, initial focus,
  focus restore by stable id); the Compose APIs themselves were not
  used.
- **No Media3 / ExoPlayer direct dependency in UI** — the player is
  consumed only through `PlayerController` (engines agent).
- **No other image loader** — if Coil is rejected, posters fall back
  to the gradient placeholder (`R.drawable.bg_art`); no other loader
  is wired.

## Notes

- `attachBaseContext` wraps the locale via `LocaleHelper.wrap`
  (settings agent) — no extra dependency.
- Fonts are bundled in `res/font/` (Outfit, Cinzel, Noto Kufi Arabic)
  — no downloadable-fonts dependency, no network font fetch.
