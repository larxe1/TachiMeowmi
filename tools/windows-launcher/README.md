# TachiMeowmi Windows Desktop Launcher (`TachiMeowmi.exe`)

Single-file native Windows desktop wrapper (`.NET Framework 4.8` WinForms) for TachiMeowmi v2. Double-clicking `TachiMeowmi.exe` launches the custom editorial desktop reader directly with no control panel or terminal window.

## What It Includes

- **Instant 1-Click Startup:** Displays a compact `360x148` Charcoal Dark splash card (`#111318`) with progress feedback while preparing the runtime, then opens the standalone reader window (`http://127.0.0.1:4567`) in Edge or Chrome app mode (falling back to the default browser) and stays quietly in the Windows system tray.
- **Single-Instance Guard:** Uses a named mutex (`Local\TachiMeowmiDesktopLauncher`). Launching `TachiMeowmi.exe` while it is already running simply opens the reader window again without spawning duplicate processes.
- **Embedded Editorial WebUI:** Packages `desktop-webui/` (excluding `tests/`) inside `TachiMeowmi.exe` as `desktop-webui.zip`. On startup, extracts it into `<suwayomiDir>\data\webUI\` (skipping unchanged builds via SHA-256 stamp), writes per-session `sync-config.json`, and starts Suwayomi-Server `v2.4.2373` silently with `webUIFlavor=CUSTOM` and `systemTrayEnabled=false`.
- **First-Run Engine Setup:** Automatically downloads and merges Suwayomi-Server `v2.4.2373` into `D:\DevTools\suwayomi` (if `D:\` exists) or `%LOCALAPPDATA%\TachiMeowmi\suwayomi` without overwriting existing `data\` or `webUI\` files.
- **Quiet System Tray:** Double-clicking the tray icon opens the reader. Right-click offers three items: **Open TachiMeowmi**, **Sync Now**, and **Quit TachiMeowmi** (stops the loopback API and terminates any child Suwayomi-Server process started by the launcher).
- **Locked-Down Loopback Sync API (`http://127.0.0.1:4568/`):**
  - Allows CORS only for `Origin: http://127.0.0.1:4567` (`GET`, `POST`, `OPTIONS`).
  - Requires a per-session 32-character random hex token in `X-Meowmi-Token` on all non-`OPTIONS` requests (`403` otherwise).
  - Endpoints:
    - `GET /sync/status`
    - `POST /sync/credentials` (stores Google Desktop credentials privately in `%LOCALAPPDATA%\TachiMeowmi\sync-bridge\config.json`; never returns `clientSecret`)
    - `POST /sync/login` (downloads portable Python `3.12.10` if Python 3.12+ is missing, runs `tachimeowmi_sync_bridge.py login`)
    - `POST /sync/run` (runs `tachimeowmi_sync_bridge.py sync`)
    - `POST /sync/autosync` (toggles 15-minute background sync and persists preference in `%LOCALAPPDATA%\TachiMeowmi\sync-bridge\launcher-state.json`)
- **Headless Verification (`--self-test`):** Extracts the 4 embedded Python bridge scripts and `desktop-webui.zip`, verifies `index.html`, `styles.css`, and `js/app.js` exist under `<suwayomiDir>\data\webUI\`, writes `%LOCALAPPDATA%\TachiMeowmi\app\self-test.json`, and exits without showing any GUI.

## Build From Source

```powershell
.\tools\windows-launcher\build-exe.ps1
```

The build script zips `desktop-webui/` (excluding `tests/`), embeds the archive alongside the 4 Python bridge scripts and multi-size app icon, compiles `D:\DevTools\suwayomi\TachiMeowmi.exe`, and removes temporary `.ico` and `.zip` artifacts automatically.
