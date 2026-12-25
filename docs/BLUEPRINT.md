# TachiMeowmi Blueprint & Roadmap

## Product Vision

TachiMeowmi is an Android-first personal manga reader built on Mihon `v0.21.3` as a strict extension-hosting engine donor, paired with an original editorial UI, cleaner library organization, and focused reading ergonomics.

## Locked Decisions

1. **Engine Donor & Compatibility:** Forked from Mihon `v0.21.3` (`feadad5e1`). All extension-host internals (`source-api`, `network`, `extension`, `injekt`, `proguard-rules.pro`, and extension-ABI dependencies) are frozen under `docs/CONTRACT.md`.
2. **App Identity & Hygiene:**
   - `applicationId = "app.tachimeowmi"` (`app.tachimeowmi.dev` for debug), `namespace = "eu.kanade.tachiyomi"`.
   - `versionCode = 1`, `versionName = "0.1.0"`.
   - Mihon telemetry, Crashlytics mapping upload, and Mihon's GitHub update checker are hard-disabled in `gradle/build-logic/src/main/kotlin/mihon/gradle/BuildConfig.kt`.
   - Third-party tracker User-Agents identify as `TachiMeowmi`.
   - Release signing uses an off-repo PKCS12 keystore at `D:\DevTools\keystores\tachimeowmi-release.jks` configured via gitignored `keystore.properties`.
3. **Navigation Architecture (4 Tabs):**
   - **Home** (Smart Home + Status Shelves)
   - **Updates + History** (unified activity timeline)
   - **Browse** (Sources, Extensions, Migrate)
   - **More** (Downloads, Categories/Shelves, Stats, Backup/Sync, Settings)
4. **Smart Home + Status Shelves:**
   - Status shelves (e.g., Reading, Completed, On Hold, Plan to Read, Dropped) are backed by Mihon's existing category model to preserve 100% `.tachibk` backup/restore compatibility.
   - Smart Home surfaces Continue Reading, active shelves, and quick filters without clutter.
5. **Visual Direction:**
   - Editorial readability first (generous spacing, crisp cover hierarchy, warm neutral paper/ink palettes) with subtle Meowmi cat charm in iconography and micro-accents.
6. **Reader Experience (All 5 Upgrades):**
   - Refined reading progress bar and chapter HUD.
   - Seamless chapter transitions and smarter adjacent-chapter preloading.
   - Ergonomic paged + webtoon controls and edge-tap refinement.
   - Quick-access reading settings sheet (color filter, crop, orientation, webtoon padding).
   - Double-page spread and zoom/pan comfort polish.
7. **Trackers & OAuth:**
   - Visible trackers in UI: **AniList**, **MyAnimeList**, and **MangaUpdates**.
   - All 12 upstream `TrackerManager` IDs remain registered internally for `.tachibk` compatibility; non-primary trackers only surface if already logged in from a restored backup.
   - **OAuth Redirect Schemes (Stage 1 -> Stage 5a):** `AndroidManifest.xml` and `AnilistApi`/`MyAnimeListApi` are already wired to `tachimeowmi://anilist-auth` and `tachimeowmi://myanimelist-auth` so callbacks never collide with side-by-side stock Mihon. Custom TachiMeowmi OAuth Client IDs for AniList and MyAnimeList will be registered and plugged into `AnilistApi.CLIENT_ID` and `MyAnimeListApi.CLIENT_ID` during **Stage 5a** (until then, placeholder upstream IDs remain in place and live OAuth login awaits Stage 5a registration).
8. **Extension Installer & Content Safety:**
   - Default extension installer is `ExtensionInstaller.PRIVATE` (Decision D9 / Contract C8), enabled in both debug and release builds.
   - Extension content warnings default to Safe-only (`setOf(ContentWarning.SAFE)`), hiding Mixed and 18+/NSFW extensions until the user explicitly enables them under Settings -> Browse -> Allowed content warnings.
9. **Multi-Device & Desktop Strategy:**
   - **v1:** Android-first TachiMeowmi + stock Suwayomi + SyncYomi v2 on Windows.
   - **v2:** Custom Windows desktop UI + friend distribution pack.

## 6-Stage Roadmap

- **Stage 1 — Foundation & Hygiene:** Clone Mihon `v0.21.3`, establish `app.tachimeowmi` identity, disable telemetry/updater, wire Private installer & Safe-by-default content warnings, restrict visible trackers to AniList/MAL/MangaUpdates, switch AniList/MAL OAuth schemes to `tachimeowmi://`, generate off-repo release keystore, wire TachiMeowmi icons, publish `docs/CONTRACT.md`, `docs/SMOKE.md`, `docs/BLUEPRINT.md`, `AGENTS.md`, and pass clean debug + release build verification.
- **Stage 2 — 4-Tab Shell, Editorial Theme & Smart Home:** Build the 4-tab navigation shell, editorial design tokens/themes, Smart Home Continue Reading hero, and category-backed Status Shelves.
- **Stage 3 — Reader Upgrades:** Deliver all 5 planned reader experience upgrades while keeping reader decoding/webtoon engines rock solid.
- **Stage 4 — Updates + History & Browse Polish:** Unify Updates and History cleanly, refine Browse/Extensions UX, and polish More/Settings organization.
- **Stage 5 — Trackers & Cross-Device Sync:**
  - **Stage 5a:** Register and wire custom TachiMeowmi OAuth Client IDs for AniList (`tachimeowmi://anilist-auth`) and MyAnimeList (`tachimeowmi://myanimelist-auth`), verify MangaUpdates login, and polish tracking sheets.
  - **Stage 5b:** Validate SyncYomi v2 / stock Suwayomi cross-device workflow with Windows.
- **Stage 6 — Release Hardening & v1.0 Packaging:** Full real-device `docs/SMOKE.md` sign-off, R8 release profiling, signed APK verification, and v1.0 release prep (followed by v2 custom Windows UI + friend pack).
