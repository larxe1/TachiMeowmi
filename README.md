# TachiMeowmi

TachiMeowmi (`v1.0.0`) is a personal Android manga reader forked from Mihon `v0.21.3` as a strict extension-hosting engine donor, paired with an editorial 4-tab UI, unified multi-source library management, reliable background updates, zero-server Google Drive sync, and a Windows Suwayomi sync bridge.

TachiMeowmi bundles no content, no extension stores, no telemetry, and no ads.

## Key Features

- **4-Tab Editorial UI & Smart Home Shelves:** Home (Continue Reading, Status Shelves, Custom Collections, Hidden Vault), Updates + History, Browse (Sources, Extensions, Migrate), and More. Supports Charcoal Dark, OLED True-Black, and Warm Paper Light themes with adaptive phone and tablet layouts.
- **Unified Multi-Source Manga:** Link one library entry to ranked `#1/#2/#3` extensions via isolated side tables (`meowmi_meta.db`) while preserving existing downloads, read progress, and bookmarks across sources. Supports Priority Waterfall + Auto-Failover and Spread / Anti-Throttle download modes.
- **Hidden NSFW Vault:** Biometric/PIN-locked vault collections excluded from Continue Reading, Search, Updates, History, lock-screen notifications, and Panel Bookmarks, with recent-apps preview hiding on Android 13+ and auto-relock on background. Screenshots follow the Security setting.
- **Reliable Whole-Library Auto-Updates:** 12-hour background schedule on by default, stale `Reading` shelf refresh on open, scope chips, live progress pill, Failed/Cloudflare retry sheet, and multi-source update failover.
- **Dead Extension Health & Dual Migration:** Store/loader signals, passive error/speed health tracking, on-demand source check probe, Batch Dead-Source Migrator, and a 4-step Stock Mihon `.tachibk` Import Wizard.
- **Reader Upgrades:** Frosted minimal top/bottom HUD, Quick Controls sheet (brightness, warm night-paper tint, reading mode, dual-page split, cutout, tap-zone presets), slide-over Chapter Drawer, hands-free Webtoon Auto-Scroll with touch-pause, and local-snapshot Panel Bookmarks.
- **Trackers:** AniList, MyAnimeList, and MangaUpdates visible by default (with in-app `tachimeowmi://` OAuth Client ID setup for AniList and MyAnimeList). All 12 upstream tracker IDs remain registered internally for `.tachibk` compatibility.
- **Zero-Server Google Drive Sync & Windows Bridge:** Uses the non-sensitive `drive.appdata` scope with ETag (`If-Match`) conflict-safe merging to sync library, progress, shelves, Multi-Source links, Vault flags, and Panel Bookmarks privately in your own Google Drive. Includes a zero-dependency Python 3.12 bridge for local Suwayomi-Server on Windows.
- **Dual-Source In-App Self-Updater:** Checks GitHub Releases first and falls back to the Google Drive mirror with HTTPS, ZIP magic, exact byte size, SHA-256, and signing certificate verification.

## Documentation

- [Blueprint & Roadmap](docs/BLUEPRINT.md)
- [Extension Host Contract](docs/CONTRACT.md)
- [Cloud Sync & Tracker OAuth Setup Guide](docs/CLOUD_SYNC_SETUP.md)
- [Friend Install & Quick-Start Guide](docs/FRIEND_GUIDE.md)
- [Device Smoke Checklist](docs/SMOKE.md)
- [Privacy Policy](PRIVACY.md)

## Requirements & Building (Windows PowerShell)

- JDK 21 (required by Metro Gradle plugin; Kotlin/Java bytecode target remains Java 17)
- Android SDK platform `37.2`, build-tools `37.0.0`, NDK `29.0.14206865`
- Python 3.12+ for Windows Sync Bridge tests

```powershell
.\gradlew.bat clean spotlessCheck verifySqlDelightMigration testDebugUnitTest assembleDebug assembleRelease --no-daemon
python -m unittest discover -s tools/windows-sync-bridge/tests -v
```

Extension Host Contract guard (output must stay empty):

```powershell
git diff --name-only v0.21.3..HEAD -- source-api core/common/src/main/kotlin/eu/kanade/tachiyomi/network app/src/main/java/eu/kanade/tachiyomi/extension app/src/main/java/mihon/app/di/injekt app/proguard-rules.pro
```

## Attribution & License

TachiMeowmi is derived from [Mihon `v0.21.3`](https://github.com/mihonapp/mihon/tree/v0.21.3) and distributed under the [Apache License 2.0](LICENSE). All modifications are maintained in this repository with separate app identity (`app.tachimeowmi`), icons, and disabled upstream telemetry/updaters.
