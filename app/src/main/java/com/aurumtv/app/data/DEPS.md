# Data layer — Gradle dependencies beyond the scaffold's base set

Package: `com.aurumtv.app.data` (`AppDatabase`, `M3uParser`, `SourceImport`,
`ContentStore`, `ProfileManager`).

Family pins (re-checked at every build per plan rule 13 — never pin a
library version from memory; the versions below are the ones the skills
name, to be verified against the latest **stable** at build time):
Kotlin 2.4.21, minSdk 23, targetSdk 36.

| Artifact | Version | Why |
|---|---|---|
| `androidx.room:room-runtime` | **2.8.5** | Room database (`AppDatabase`, entities, DAOs). Pinned by the `local-database` skill §0. |
| `androidx.room:room-ktx` | **2.8.5** | Coroutine support for Room — `suspend` DAO functions, `Flow` observers (`ProfileDao.observeSources`), `RoomDatabase.withTransaction`. Same version as `room-runtime`, always. |
| `androidx.room:room-compiler` (kapt / KSP) | **2.8.5** | Annotation processor that generates the `AppDatabase` implementation. KSP preferred (`claude-android-ninja` skill: Room 3 / KSP); if the scaffold uses kapt, keep kapt — do not mix. |
| `com.squareup.okhttp3:okhttp` | **5.4.0** | HTTP client for playlist download (`SourceImport`). Pinned by the `okhttp5` skill; `playlist-download` §4 builds the client on it. |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | latest stable | `Dispatchers.IO` for the import, `Flow` for observable reads, `withContext` in repositories (awesome-android-architecture: repositories are main-safe suspend functions). |

## Deliberately NOT added

- **Retrofit** (`awesome-android-retrofit` / `android-retrofit` skills):
  consulted and NOT used. The playlist download is a raw byte stream
  to a temp file (8 KiB chunks, one request, content sniffing) — a
  Retrofit converter layer would add nothing and would tempt holding
  the body in memory (`playlist-download` §2: the body is never held
  in memory). If a typed JSON API is ever added (e.g. a subscription
  metadata endpoint), Retrofit becomes the right choice then.
  filtered by some carriers; if a provider-switch fallback to plain
  DNS is ever wanted, add `dnsjava:dnsjava:<latest-stable>` then.
- **Paging 3** (`androidx.paging:paging-runtime`, `paging-compose`):
  NOT added by the data layer. `ContentStore` exposes plain
  `(limit, offset)` suspend reads (page of 200) per `local-database`
  §5 — the UI layer owns the paging window (`PagedWindow`, max 3
  pages) and adds Paging 3 if it chooses that binding. The data layer
  must not force the UI's paging library.
- **Hilt** (`awesome-android-architecture` §2): NOT added by the data
  layer. Repositories use plain constructor injection
  (`SourceImport(context, db, client)`, `ProfileManager(db)`,
  `ContentStore(db)`) so they work with any DI the scaffold chooses;
  the scaffold wires them into its Hilt modules (or manual singletons).
- **WorkManager**: NOT added. There is no server sync queue
  (offline-first skill, adapted: AURUM TV is local-first, not
  offline-first — no sync, no outbox). Imports run in the foreground
  with progress; a background re-import, if ever wanted, is a UI
  decision, not a data-layer one.

## Open items / verify-at-use

1. **OkHttp version**: the scaffold may already pin OkHttp (5.4.0 per
   match it exactly. Do NOT code against the OkHttp 5.5.0 DNS API
   (`cache(DnsCache)`, multi-record async `Dns`) until the version
   is `VLC/3.0.20 LibVLC/3.0.20` today (`playlist-download` §4.2).
   When the bundled libVLC is upgraded, update the two version
   numbers there — never send an empty UA, never the app's own UA.
3. **Expiry header name**: `ExpiryParser` reads
   `X-Subscription-Expires` / `X-Expires` / `Expires`. The exact
   header name varies per provider; if the provider uses a different
   name, add it there. A JSON metadata body hook is NOT implemented —
   providers differ, and inventing a field name would be guessing.
   blocked on a network, the app surfaces «Fournisseur DNS
   injoignable — essayez l'autre fournisseur» and the user switches
   provider — never a silent fallback to system DNS.
5. **Room 3 / KSP**: if the scaffold moves to Room 3 (KSP,
   `SQLiteDriver`), re-verify `AppDatabase.build`,
   `PRAGMA journal_mode` (WAL) and the `foreign_key_check` helpers
   against the new driver API before claiming they work.
