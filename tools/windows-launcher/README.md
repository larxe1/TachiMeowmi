# TachiMeowmi Windows Desktop Launcher (`TachiMeowmi.exe`)

Single-file native Windows desktop wrapper (`.NET Framework 4.8` WinForms) for TachiMeowmi v2. Double-clicking `TachiMeowmi.exe` launches the custom editorial desktop reader directly with no control panel or terminal window.

## What It Includes

- **Reader window:** After the splash, WinForms hosts the local reader (`http://127.0.0.1:4567`) in WebView2. The launcher owns the window and tray; Suwayomi and the local sync bridge still own their data and services.
- **Single instance:** A named mutex and an activation event restore the existing reader, including from minimized. Closing the reader leaves the launcher in the tray; opening again creates a fresh window if needed. Quit the old launcher first when testing a different executable.
- **Embedded Editorial WebUI:** Packages `desktop-webui/` (excluding `tests/`) inside `TachiMeowmi.exe` as `desktop-webui.zip`. On startup, extracts it into `<suwayomiDir>\data\webUI\` (skipping unchanged builds via SHA-256 stamp), writes per-session `sync-config.json`, and starts Suwayomi-Server `v2.4.2373` silently with `webUIFlavor=CUSTOM` and `systemTrayEnabled=false`.
- **First-Run Engine Setup:** Automatically downloads and merges Suwayomi-Server `v2.4.2373` into `D:\DevTools\suwayomi` (if `D:\` exists) or `%LOCALAPPDATA%\TachiMeowmi\suwayomi` without overwriting existing `data\` or `webUI\` files.
- **System tray:** Double-click to open. Right-click for Open TachiMeowmi, Open in browser, Sync Now, Check for Updates or Quit TachiMeowmi. Quit waits for the reader to flush before stopping the local API and the engine process the launcher started.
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

## Window, profiles and rollback

The x64 build uses the installed [Evergreen WebView2 Runtime](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/distribution).
The SDK loader and notices are extracted under the launcher app directory, not installed system-wide.
Only the configured local HTTP reader on 127.0.0.1 is embedded. Off-origin navigation is canceled;
user-initiated HTTP(S) links open in the default browser. No native objects are exposed to the page.

WebView2 uses its own [user data folder](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/user-data-folder),
`%LOCALAPPDATA%\TachiMeowmi\app\webview2-profile`. Browser preferences, incognito settings and
Drive-only local resume positions are profile-specific and do not automatically transfer.
Check incognito before reading. Do not copy or delete browser profiles to migrate data.
The tray's **Open in browser** uses the old browser path. For an entire session, quit the
launcher and start `TachiMeowmi.exe --external-reader`. If WebView2 initialization fails, the
launcher tries the old Edge/Chrome app-mode path automatically. The fallback is not a second engine.

Reader positions are debounced for 450 ms. A chapter jump, route cleanup, pagehide or hidden
document flushes pending movement. Writes for one chapter run in order. Incognito movement is
never enqueued. The embedded window requests a final flush before closing or quitting, waiting
up to 1.8 seconds for a matching reply. An unconfirmed save can still be lost. External browser
close, forced termination and Windows shutdown do not have this handshake.

## Isolated local verification

Run from the repository root. Choose an unused test filename. This builds a separate entry point,
skips OAuth discovery, intercepts WebView2 requests with fixtures and uses a temporary profile
beside the test binary. It does not start the launcher services or touch the installed application.
It requires a Windows desktop session and the WebView2 Runtime. The test exits nonzero on failure.

```powershell
node --test desktop-webui/tests/test_webui.mjs desktop-webui/tests/test_reader_progress.mjs desktop-webui/tests/test_tracker_oauth.mjs desktop-webui/tests/test_nhentai_favorites.mjs desktop-webui/tests/test_chapter_groups.mjs desktop-webui/tests/test_mangadex_follows.mjs desktop-webui/tests/test_mangadex_view.mjs
$test = Join-Path 'D:\DevTools\temp' ("reader-" + [guid]::NewGuid().ToString('N') + ".test.exe")
.\tools\windows-launcher\build-exe.ps1 -DesktopTest -OutputPath $test
& $test
if ($LASTEXITCODE) { throw 'Desktop smoke test failed' }
```

Remove only the printed disposable fixture directory and test EXE after WebView2 exits.
Do not use the normal `--self-test` for isolation: it extracts into configured application paths.

## Build From Source

The build verifies the SHA-256 of [Microsoft.Web.WebView2 1.0.4402.50](https://www.nuget.org/packages/Microsoft.Web.WebView2/1.0.4402.50).
For offline builds, pass `-WebView2Package <path-to-nupkg>`. The production build below targets
the installed path by default. To compile a separate normal launcher without looking up or embedding
OAuth credentials, pass `-NoEmbeddedOAuth -OutputPath <unused-exe-path>`. Running that normal
launcher still uses the configured application data; it is not the isolated test harness.

```powershell
.\tools\windows-launcher\build-exe.ps1
```

The build script zips `desktop-webui/` (excluding `tests/`), embeds the archive alongside the 4 Python bridge scripts and multi-size app icon, compiles `D:\DevTools\suwayomi\TachiMeowmi.exe`, and removes temporary `.ico` and `.zip` artifacts automatically.
