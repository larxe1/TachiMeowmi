# TachiMeowmi Manual Device Smoke Checklist

Run this checklist on a physical Android device (or emulator with Play-free WebView) at every major stage milestone and before tagging any release.

## Pre-Flight Checks

- [ ] **Side-by-Side Install:** Install `app.tachimeowmi.dev` (debug) and/or `app.tachimeowmi` (release) on a device that also has stock `app.mihon` installed. Verify both apps appear separately in the launcher (`TachiMeowmi Dev` / `TachiMeowmi`) with distinct icons and zero package conflict.
- [ ] **No Telemetry / No Mihon Updater:** Confirm About / More settings show version `0.1.0` (or current version), no Firebase/Crashlytics opt-in prompts, and no Mihon GitHub update notifications.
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

## Baseline Results Log

| Date | Commit / Tag | Variant | Device / Android | Result | Notes |
| --- | --- | --- | --- | --- | --- |
| YYYY-MM-DD | `feadad5e1` + Stage 1 | Debug / Release | TBD | Pending | Stage 1 baseline run |
