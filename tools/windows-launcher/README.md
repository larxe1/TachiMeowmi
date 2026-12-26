# TachiMeowmi Windows Desktop Launcher (`TachiMeowmi.exe`)

Single-file native Windows desktop wrapper (`.NET Framework 4.8` WinForms) for TachiMeowmi PC and laptop reading with zero terminal windows or manual zip extraction.

## What It Includes

- Embedded TachiMeowmi icon and dark editorial UI matching the Android app.
- **Open Manga Reader:** Automatically downloads Suwayomi-Server `v2.4.2373` on first run (if not already present under `D:\DevTools\suwayomi` or `%LOCALAPPDATA%\TachiMeowmi\suwayomi`), launches the engine silently in the background, and opens the reader in a standalone Edge/Chrome app window.
- **Copy Extension Store URL:** One-click copy of the Keiyoushi store URL (`https://github.com/keiyoushi/extensions/raw/repo/index.pb`).
- **Google Drive Cloud Sync (optional):** Embeds the zero-dependency Python 3.12 sync bridge scripts (never embeds secrets or tokens), downloads portable Python 3.12 automatically only if needed, saves your Google Desktop OAuth credentials strictly under `%LOCALAPPDATA%\TachiMeowmi\sync-bridge\config.json`, supports one-click Sign in / Sync Now, and runs scheduled 15-minute auto-sync while open or minimized to the system tray.
- Cleanly shuts down any background Suwayomi-Server instance it started when you close or quit the launcher.

## Build From Source

```powershell
.\tools\windows-launcher\build-exe.ps1
```

Output defaults to `D:\DevTools\suwayomi\TachiMeowmi.exe` so no binary `.exe` is committed to git.
