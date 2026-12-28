# TachiMeowmi Blueprint & Roadmap

## Product Vision

TachiMeowmi is an Android-first personal manga reader built on Mihon `v0.21.3` as a strict extension-hosting engine donor, paired with an original editorial UI, resilient multi-source library management, reliable background updates, zero-server cloud sync, and focused reading ergonomics.

## Locked Decisions

1. **Engine Donor & Compatibility:** Forked from Mihon `v0.21.3` (`feadad5e1`). All extension-host internals (`source-api`, `network`, `extension`, `injekt`, `proguard-rules.pro`, and extension-ABI dependencies) are frozen under `docs/CONTRACT.md`.
2. **App Identity & Hygiene:**
   - `applicationId = "app.tachimeowmi"` (`app.tachimeowmi.dev` for debug), `namespace = "eu.kanade.tachiyomi"`.
   - `versionCode = 5`, `versionName = "1.0.0"` (Stage 6).
   - Mihon telemetry, Crashlytics mapping upload, and Mihon's GitHub update checker are hard-disabled in `gradle/build-logic/src/main/kotlin/mihon/gradle/BuildConfig.kt`.
   - Third-party tracker User-Agents identify as `TachiMeowmi`.
   - Release signing uses an off-repo PKCS12 keystore at `D:\DevTools\keystores\tachimeowmi-release.jks` configured via gitignored `keystore.properties`.
3. **Navigation Architecture (4 Tabs):**
   - **Home** (Smart Home + Status Shelves)
   - **Updates + History** (unified activity timeline)
   - **Browse** (Sources, Extensions, Migrate)
   - **More** (Downloads, Categories/Shelves, Stats, Backup/Sync, Settings)
4. **Smart Home + Status Shelves:**
   - Status shelves (Reading, Completed, On Hold, Plan to Read, Dropped) and Custom Collections are backed by Mihon's existing category model to preserve 100% `.tachibk` backup/restore compatibility.
   - Smart Home surfaces Continue Reading, active shelves, and quick filters without clutter.
5. **Visual Direction:**
   - Editorial readability first (generous spacing, crisp cover hierarchy, warm neutral paper/ink palettes) with subtle Meowmi cat charm in iconography and micro-accents.
6. **Reader Experience (All 5 Upgrades):**
   - Refined reading progress bar and chapter HUD.
   - Seamless chapter transitions and smarter adjacent-chapter preloading.
   - Ergonomic paged + webtoon controls and edge-tap refinement.
   - Quick-access reading settings sheet (color filter, crop, orientation, webtoon padding).
   - Double-page spread, Panel Bookmarks, and zoom/pan comfort polish.
7. **Unified Multi-Source Manga (Stage 2 visual preview + Stage 3a foundational engine):**
   - One manga entry links to multiple ranked extensions (`#1 Primary`, `#2 Backup`, `#3...`) stored in TachiMeowmi side tables (`meowmi_work`, `meowmi_work_source`, `meowmi_download_policy`) without mutating Mihon's core schema incompatibly.
   - Preserves native Mihon download folder layout so switching or reprioritizing sources NEVER deletes existing downloaded chapters on disk.
   - Unifies read marks and reading progress by chapter number across all linked extensions; unmatched extra or split chapters stay visible with clear source badges.
   - Manga detail screen provides a Sources strip/sheet with live source health badges and a per-chapter source switcher.
   - Two download modes:
     - **Priority Waterfall + Auto-Failover (default):** downloads from `#1 Primary` and automatically fails over to `#2`, `#3`, etc. on HTTP 429, Cloudflare blocks, source errors, or slow/stalled transfer speeds.
     - **Spread / Anti-Throttle (opt-in toggle):** distributes batch chapter downloads across linked sources while respecting per-source rate limits.
8. **Hidden / Vault Category for NSFW (Stage 2 preview + Stage 3):**
   - Biometric/PIN-locked vault collections backed by the `meowmi_hidden_category` side table.
   - Auto-relocks immediately when the app moves to the background.
   - Leak-proofed across Continue Reading, Search and Library Filters, Updates, History, Android 13+ recent-apps switcher previews, and generic lock-screen notifications. Screenshots follow Settings > Security > Secure screen.
9. **Reliable Whole-Library Auto-Updates (Stage 3):**
   - Auto-update is ON by default (12-hour Wi-Fi schedule plus optional refresh-on-open when the `Reading` shelf is >4 hours stale) paired with a 1-tap Android battery-exemption prompt.
   - Removes Mihon's silent skips (`has unread`, `not started`, `outside release period`) on the active `Reading` shelf while keeping `Completed` and `On Hold` skipped unless the user runs **Force Check All**.
   - Transparent `Updates` tab progress bar, last-checked timestamp, and explicit **Failed / Cloudflare** retry chips.
   - Multi-source auto-failover during library update checks plus an optional per-manga **"Check all linked sources"** toggle.
   - Cross-extension parallel update checking with strict per-extension rate-limit pacing.
10. **Dead Extension Detection & Perfect Lossless Dual Migration (Stage 3):**
    - **Health tracking (`meowmi_source_health` side table):** instant store/loader flags (`Removed/Orphaned`, `Update Available`, `Missing Keiyoushi Runtime`), passive real-use classification (`Healthy`, `Needs Cloudflare`, `Throttled/Slow`, `Likely Dead`), and a safe rate-limited on-demand **"Check Installed Sources"** probe button.
    - **Perfect Stock Mihon -> TachiMeowmi Import:** 100% lossless `.tachibk` restore (all 12 tracker IDs preserved) plus a guided Import Wizard for copying and reindexing `downloads/` and `covers/`, 1-tap **"Batch Install Missing Extensions"** in Private mode, and guided tracker re-login.
    - **Perfect Lossless Source-to-Source & Batch Dead-Source Migration:** non-destructive linking + promoting a new `#1 Primary` preserves 100% of read marks, page progress, chapter and Panel Bookmarks, existing downloaded files on disk, Shelves/Vault placement, history, date added, custom cover, reader settings, and tracker bindings. Includes a batch dead-source migrator with side-by-side cover and chapter-count match previews.
11. **Trackers & OAuth:**
    - Visible trackers in UI: **AniList**, **MyAnimeList**, and **MangaUpdates**.
    - All 12 upstream `TrackerManager` IDs remain registered internally for `.tachibk` compatibility; non-primary trackers only surface if already logged in from a restored backup.
    - **OAuth Redirect Schemes (Stage 1 -> Stage 5a):** `AndroidManifest.xml` and `AnilistApi`/`MyAnimeListApi` are already wired to `tachimeowmi://anilist-auth` and `tachimeowmi://myanimelist-auth` so callbacks never collide with side-by-side stock Mihon. Custom TachiMeowmi OAuth Client IDs for AniList and MyAnimeList will be registered and plugged into `AnilistApi.CLIENT_ID` and `MyAnimeListApi.CLIENT_ID` during **Stage 5a** (until then, placeholder upstream IDs remain in place and live OAuth login awaits Stage 5a registration).
12. **Google Sign-In + Google Drive `appDataFolder` Sync (Stage 5 — replaces self-hosted SyncYomi + Tailscale):**
    - Uses Google's non-sensitive `drive.appdata` OAuth scope published to **In Production** (no CASA security review, no 7-day refresh token expiry, up to 100 users, zero servers/hosting/Tailscale, private per-user Drive app storage, 24/7 sync even when the PC is powered off).
    - Conflict-safe ETag (`If-Match`) compressed JSON/protobuf merge syncing library entries, chapter progress and history, Status Shelves, Custom Collections, Multi-Source links and priorities, Hidden Vault flags, and Panel Bookmarks.
13. **Extension Installer & Content Safety:**
    - Default extension installer is `ExtensionInstaller.PRIVATE` (Decision D9 / Contract C8), enabled in both debug and release builds.
    - Extension content warnings default to Safe-only (`setOf(ContentWarning.SAFE)`), hiding Mixed and 18+/NSFW extensions until the user explicitly enables them under Settings -> Browse -> Allowed content warnings.
14. **Multi-Device & Desktop Strategy:**
    - **v1:** Android-first TachiMeowmi with Google Drive `appDataFolder` cloud sync; Windows stock Suwayomi-Server bridges progress via AniList/MAL/MangaUpdates in v1, plus a lightweight TachiMeowmi Windows Sync Bridge (local Suwayomi GraphQL <-> Google Drive `appDataFolder`).
    - **v2:** Custom Windows desktop front end + friend distribution pack.

## 6-Stage Roadmap

- **Stage 1 — Foundation & Hygiene:** Clone Mihon `v0.21.3`, establish `app.tachimeowmi` identity, disable telemetry/updater, wire Private installer & Safe-by-default content warnings, restrict visible trackers to AniList/MAL/MangaUpdates, switch AniList/MAL OAuth schemes to `tachimeowmi://`, generate off-repo release keystore, wire TachiMeowmi icons, publish `docs/CONTRACT.md`, `docs/SMOKE.md`, `docs/BLUEPRINT.md`, `AGENTS.md`, and pass clean debug + release build verification.
- **Stage 2 — 4-Tab Shell, Editorial Theme & Smart Home:** Build the 4-tab navigation shell, editorial design tokens/themes, Smart Home Continue Reading hero, category-backed Status Shelves, and visual previews for Unified Multi-Source Manga and the Hidden/Vault Category.
- **Stage 3 — Core Engine Upgrades & Reader Experience:**
  - **Stage 3a:** Foundational side-table engine (`meowmi_work`, `meowmi_work_source`, `meowmi_download_policy`, `meowmi_hidden_category`, `meowmi_source_health`) powering Unified Multi-Source Manga (Waterfall + Auto-Failover & Spread/Anti-Throttle downloads), leak-proof Hidden/Vault Categories, Reliable Whole-Library Auto-Updates, Dead Extension Detection, Stock Mihon Import Wizard, and Lossless Source/Batch Dead-Source Migration.
  - **Stage 3b:** All 5 planned Reader Experience upgrades (HUD/progress bar, chapter transitions/preloading, paged/webtoon ergonomics, quick settings sheet, double-page/Panel Bookmarks/zoom polish).
- **Stage 4 — Updates + History & Browse Polish:** Unify Updates (with transparent progress bar, last-checked timestamp, and Failed/Cloudflare retry chips) and History cleanly, refine Browse/Extensions/Health UX, and polish More/Settings organization.
- **Stage 5 — Trackers & Google Drive Cloud Sync (`v0.3.0` / `build 3`):**
  - **Stage 5a:** User-configurable TachiMeowmi OAuth Client IDs for AniList (`tachimeowmi://anilist-auth`) and MyAnimeList (`tachimeowmi://myanimelist-auth`) via Settings -> Tracking or gitignored `oauth.properties`, MangaUpdates login, and editorial tracking/import polish.
  - **Stage 5b:** Google Sign-In + Google Drive `appDataFolder` sync (ETag `If-Match` compressed JSON merge for library, progress/history, Shelves, Collections, Multi-Source links/priorities, Vault flags, and Panel Bookmarks) and zero-dependency Python 3.12 Windows Suwayomi GraphQL <-> Drive Sync Bridge (`tools/windows-sync-bridge/`). See `docs/CLOUD_SYNC_SETUP.md` for setup instructions.
- **Stage 6 — Release Hardening & v1.0 Packaging (`v1.0.0` / `build 5`, complete):** Hardened GitHub Actions CI (`spotlessCheck`, Extension Host Contract Guard, Windows Sync Bridge tests, SQLDelight migration verification, release artifact naming aligned with Drive), replaced upstream README, added `docs/FRIEND_GUIDE.md`, expanded `docs/SMOKE.md`, verified signed release APK (`CN=TachiMeowmi`), and updated Google Drive in place. Real-device `docs/SMOKE.md` check and optional GitHub `v1.0.0` tag await user confirmation. Optional v2 next: custom matching Windows front end (restyled Suwayomi-WebUI).
