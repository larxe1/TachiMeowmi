# TachiMeowmi Extension Host Contract

TachiMeowmi uses Mihon `v0.21.3` as its extension-hosting engine donor while building an original UI and reading experience on top. Existing Tachiyomi/Mihon ecosystem extensions (e.g., Keiyoushi) load directly into TachiMeowmi's process and rely on strict binary, DI, networking, and manifest invariants.

Breaking any rule below can break extension loading, Cloudflare clearance, source settings, or backup compatibility.

## Contract Rules (C1-C15)

- **C1 (Namespace vs. Application ID):** Keep `namespace = "eu.kanade.tachiyomi"` in `app/build.gradle.kts` untouched so generated `R`, `BuildConfig`, and internal package bindings stay binary-compatible with extensions. Application identity uses `applicationId = "app.tachimeowmi"` (`app.tachimeowmi.dev` for debug) so TachiMeowmi installs side-by-side with stock `app.mihon`.
- **C2 (Source API Surface):** Never modify `source-api/**`. Extensions compile against `HttpSource`, `ParsedHttpSource`, `CatalogueSource`, `ConfigurableSource`, `SManga`, `SChapter`, `Page`, `FilterList`, and helper APIs in this module.
- **C3 (Network Stack):** Never modify `core/common/src/main/kotlin/eu/kanade/tachiyomi/network/**`. OkHttp client configuration, Cloudflare interceptor, rate limiters, `AndroidCookieJar`, Conscrypt TLS, and DoH behavior must remain intact.
- **C4 (Extension Loader & Installer Engine):** Never modify `app/src/main/java/eu/kanade/tachiyomi/extension/**`. Extension APK discovery, signature verification/trust, `PathClassLoader` loading, and private/system installation mechanics stay untouched.
- **C5 (Injekt Compatibility Bridge):** Never modify `app/src/main/java/mihon/app/di/injekt/**`. Third-party extensions still call `Injekt.get<...>()` (for `Application`, `NetworkHelper`, `Json`, etc.) even though app code uses Metro DI.
- **C6 (ProGuard / R8 Keep Rules):** Never modify `app/proguard-rules.pro`. Release minification must keep all extension-facing classes, Kotlin metadata, and reflection targets intact.
- **C7 (Extension ABI Dependencies):** Never bump, downgrade, or remove extension-ABI dependencies in `gradle/libs.versions.toml`: OkHttp, jsoup, `kotlinx.serialization`, `kotlinx.coroutines`, RxJava, Injekt, and QuickJS.
- **C8 (Private Extension Installer Default):** Keep all `BasePreferences.ExtensionInstaller` enum entries (`LEGACY`, `PACKAGEINSTALLER`, `SHIZUKU`, `PRIVATE`) intact. TachiMeowmi defaults `ExtensionInstallerPreference` to `ExtensionInstaller.PRIVATE` and exposes `PRIVATE` in release builds as well as debug builds.
- **C9 (Per-Source Preferences):** Preserve source `SharedPreferences` naming (`source_<sourceId>`) so configurable extensions (such as MangaDex) retain user settings across app restarts and extension updates.
- **C10 (WebView & Cookie Sharing):** Preserve cookie synchronization between `WebViewActivity` and `NetworkHelper`'s cookie jar so Cloudflare and login-gated sources work seamlessly.
- **C11 (Offline & Local Storage):** Preserve chapter downloads, archive reading (CBZ/ZIP/RAR/EPUB), and `source-local` behavior.
- **C12 (Backup & Tracker ID Compatibility):** Keep `.tachibk` protobuf schemas and all 12 `TrackerManager` tracker IDs (`1L..12L`) registered so Mihon backups restore cleanly. Non-primary trackers are hidden in UI pickers via `TrackerManager.visibleTrackers` / `isVisible(...)` rather than deleted.
- **C13 (Safe-by-Default Content Filtering):** `SourcePreferences.enabledContentWarnings` defaults to `setOf(ContentWarning.SAFE)`, hiding Mixed and 18+/NSFW extensions until the user explicitly enables them in Browse settings. Do not alter `ExtensionLoader`'s filtering pipeline.
- **C14 (External Deep Links & Intents):** Keep these intent filters untouched in `app/src/main/AndroidManifest.xml`:
  - `tachiyomi://add-repo`
  - `mihon://extension-store`
  - `eu.kanade.tachiyomi.SEARCH`
  - `.tachibk` backup `VIEW` intent filter
  OAuth tracker callbacks use TachiMeowmi's own scheme (`tachimeowmi://anilist-auth`, `tachimeowmi://myanimelist-auth`) to avoid colliding with side-by-side stock Mihon.
- **C15 (Automated Contract Guard):** Every PR, stage handoff, and release must pass the Contract Guard check below with zero forbidden file modifications.

## Forbidden Paths

Do NOT modify any file under:

- `source-api/**`
- `core/common/src/main/kotlin/eu/kanade/tachiyomi/network/**`
- `app/src/main/java/eu/kanade/tachiyomi/extension/**`
- `app/src/main/java/mihon/app/di/injekt/**`
- `app/proguard-rules.pro`
- `gradle/libs.versions.toml` (for OkHttp, jsoup, kotlinx.serialization, coroutines, RxJava, Injekt, QuickJS)

## Contract Guard Command

Run from `D:\Code\TachiMeowmi` (must return **empty** output):

```powershell
git diff --name-only v0.21.3..HEAD -- source-api core/common/src/main/kotlin/eu/kanade/tachiyomi/network app/src/main/java/eu/kanade/tachiyomi/extension app/src/main/java/mihon/app/di/injekt app/proguard-rules.pro
```

To also verify uncommitted working-tree changes:

```powershell
git diff --name-only v0.21.3 -- source-api core/common/src/main/kotlin/eu/kanade/tachiyomi/network app/src/main/java/eu/kanade/tachiyomi/extension app/src/main/java/mihon/app/di/injekt app/proguard-rules.pro gradle/libs.versions.toml
```
