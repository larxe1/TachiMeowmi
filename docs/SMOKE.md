# TachiMeowmi Manual Device Smoke Checklist

Run this checklist on a physical Android device at every major stage milestone and before tagging any release.

## Pre-Flight Checks

- [ ] **Side-by-Side Install:** Install `app.tachimeowmi.dev` (debug) and/or `app.tachimeowmi` (release) on a device that also has stock `app.mihon` installed. Verify both apps appear separately in the launcher (`TachiMeowmi Dev` / `TachiMeowmi`) with distinct icons and zero package conflict.
- [ ] **No Telemetry / No Mihon Updater:** Confirm About / More settings show version `1.0.0` (or current version), no Firebase/Crashlytics opt-in prompts, and no Mihon GitHub update notifications.
- [ ] **Default Extension Installer (Contract C8):** Open Settings -> Advanced -> Extension installer. Verify it defaults to **Private** (on both debug and release builds).
- [ ] **Safe-by-Default Content Warnings (Contract C13):** Open Settings -> Browse -> Allowed content warnings. Verify only **Safe** is enabled by default and Mixed/18+ extensions are hidden until explicitly toggled on.
- [ ] **Tracker Visibility:** Open Settings -> Tracking. Verify only **AniList**, **MyAnimeList**, and **MangaUpdates** appear in the tracker list.

## Extension Host & Reading Smoke Tests

- [ ] **Add Extension Store (Manual):** Open Browse -> Extension stores -> Add repo URL:
  `https://github.com/keiyoushi/extensions/raw/repo/index.pb`
  Verify the extension list populates cleanly.
- [ ] **Deep Link Check (Contract C14):** Trigger a `tachiyomi://add-repo?url=...` and/or `mihon://extension-store?url=...` link from a browser or `adb shell am start`. Verify TachiMeowmi handles the intent cleanly.
- [ ] **MangaDex:** Install MangaDex via Private installer, browse popular/latest, open a title, and load a chapter in the reader.
- [ ] **MangaDex Settings Persistence (Contract C9):** Open MangaDex source settings (e.g., change data saver or cover quality), force-stop TachiMeowmi, relaunch, and verify the changed setting persisted.
- [ ] **Mangahere:** Install Mangahere, search a title, load chapter list and pages.
- [ ] **Madara Source:** Install a Madara-based extension (e.g., an active Madara scanlator source), browse, and verify chapter images load cleanly.
- [ ] **Cloudflare-Protected Site (Contract C10):** Open a Cloudflare-gated source, complete WebView verification if prompted, return to the app, and confirm pages load using the cleared cookies.
- [ ] **Offline Download + Airplane Mode (Contract C11):** Download at least 1 full chapter, enable Airplane Mode, open the downloaded chapter, and confirm every page renders with zero network access.
- [ ] **Extension Update Flow:** Trigger an extension repo refresh and confirm update detection and in-place private update complete without losing source settings or library entries.

## Stage 3-6 Feature Verification

- [ ] **Editorial 4-Tab UI & Sample Mangas:** Confirm Home, Updates/History, Browse, and More match the warm editorial theme across Dark, OLED, and Light modes; verify 1-tap `Clear samples` removes seeded sample titles cleanly.
- [ ] **Unified Multi-Source Manga:** Link a second source to a manga, toggle Waterfall vs Spread download mode, promote `#2` to `#1`, and confirm existing downloads, read marks, and bookmarks stay intact.
- [ ] **Hidden NSFW Vault:** Mark a category as Hidden Vault, lock it with biometric/PIN, confirm titles are excluded from Continue Reading, Search, Updates, History, notifications, and Panel Bookmarks, confirm auto-relock on background, confirm recent-apps preview is hidden on Android 13+, and confirm screenshots follow Settings > Security > Secure screen.
- [ ] **Reliable Auto-Updates & Dead Source Health:** Trigger Updates refresh, confirm live progress pill, Failed/Cloudflare retry sheet, and Browse health badges / Batch Dead-Source Migrator.
- [ ] **All 5 Reader Upgrades:** Verify frosted top/bottom HUD, Quick Controls sheet (including Warm Night-Paper Tint `0-55%`), slide-over Chapter Drawer, Webtoon Auto-Scroll with instant touch-pause (and hidden bottom page pill while scrolling), and Panel Bookmarks snapshot saving + `More -> Panel bookmarks` gallery.
- [ ] **Trackers OAuth & Import Wizard:** Confirm AniList/MAL OAuth setup dialog copies `tachimeowmi://anilist-auth` / `tachimeowmi://myanimelist-auth` cleanly, MangaUpdates logs in with username/password, and Import Wizard persists Step 1 restore, awaits Step 3 download reindex, and displays live Step 4 tracker badges.
- [ ] **Google Drive Cloud Sync:** Open `More -> Cloud Sync`, sign in with Google, confirm `Synced` status and counts, trigger `Sync now`, and verify deletion tombstones and Windows Sync Bridge interoperability when configured.
- [ ] **In-App Self-Updater:** Open `More -> App Updates`, confirm dual-source GitHub -> Google Drive fallback detects newer signed releases cleanly and installs in place with matching `CN=TachiMeowmi` certificate.

## Baseline Results Log

| Date | Commit / Tag | Variant | Device / Android | Result | Notes |
| --- | --- | --- | --- | --- | --- |
| 2026-12-26 | `v1.0.0` (build 5) | Release (`app.tachimeowmi`) | Pending user phone check | Pending | Automated gates (spotlessCheck, SQLDelight, 194 Android tests, 13 Python tests, aapt2, apksigner, Contract Guard, Secret Shield) verified before release |
