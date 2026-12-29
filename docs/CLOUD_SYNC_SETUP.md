# TachiMeowmi Cloud Sync and Tracker OAuth Setup Guide

This guide walks through configuring:

1. AniList and MyAnimeList tracker OAuth Client IDs (optional, free, takes 3 minutes).
2. Google Cloud Drive `appDataFolder` sync for Android and Windows (free, zero servers, single Google Cloud project).
3. Local Suwayomi-Server on Windows plus the zero-dependency TachiMeowmi Windows Sync Bridge.

Never commit `oauth.properties`, `client_secret*.json`, `credentials.json`, or `tokens.json` to git. Keep all credentials local.

---

## 1. AniList and MyAnimeList Tracker OAuth Setup

MangaUpdates works with your username and password directly. AniList and MyAnimeList require your own free OAuth Client IDs so login callbacks return straight to TachiMeowmi without colliding with stock Mihon.

### AniList (`tachimeowmi://anilist-auth`)

1. Sign in at `https://anilist.co/settings/developer`.
2. Click **Create New Client**.
3. Set **Name** to `TachiMeowmi`.
4. Set **Redirect URL** to:
   ```text
   tachimeowmi://anilist-auth
   ```
5. Click **Save** and copy the numeric **Client ID**.

### MyAnimeList (`tachimeowmi://myanimelist-auth`)

1. Sign in at `https://myanimelist.net/apiconfig`.
2. Click **Create ID**.
3. Set **App Name** to `TachiMeowmi`, **App Type** to `other`, and fill in a short description.
4. Set **App Redirect URL** to:
   ```text
   tachimeowmi://myanimelist-auth
   ```
5. Click **Submit** and copy the **Client ID** (leave Client Secret unused; TachiMeowmi uses PKCE).

### Where to Enter Your Tracker Client IDs

You have two options:

- **Option A (fastest, no rebuild):** Open TachiMeowmi on Android, go to **More -> Settings -> Tracking**, tap **AniList** or **MyAnimeList**, and paste your Client ID into the setup dialog.
- **Option B (baked into local builds):** Create a gitignored file named `oauth.properties` in the repository root:
  ```properties
  anilistClientId=YOUR_ANILIST_CLIENT_ID
  malClientId=YOUR_MAL_CLIENT_ID
  ```
  Then rebuild the APK.

---

## 2. Google Cloud Console Setup (Single Project for Android and Windows)

TachiMeowmi stores your sync file (`tachimeowmi_sync_v1.json.gz`) and optional Panel Bookmark images privately inside Google Drive's hidden `appDataFolder`. It requests only the non-sensitive `https://www.googleapis.com/auth/drive.appdata` scope, so Google does not require a paid security audit.

### Step 1: Create a Project and Enable Drive API

1. Open `https://console.cloud.google.com/`.
2. Create a new project (for example, `TachiMeowmi Sync`).
3. Go to **APIs & Services -> Library**.
4. Search for **Google Drive API** and click **Enable**.

### Step 2: Configure the OAuth Consent Screen and Publish to In Production

1. Go to **Google Auth Platform** (or **APIs & Services -> OAuth consent screen**).
2. Choose **External** and set **App name** to `TachiMeowmi`. Enter your email for support and developer contact.
3. Under **Data Access / Scopes**, add only:
   ```text
   https://www.googleapis.com/auth/drive.appdata
   ```
4. Save and return to **Audience / Publishing status**.
5. Click **Publish App** to move the status from **Testing** to **In Production**.
   - Keeping it in **Testing** causes Google refresh tokens to expire every 7 days.
   - Moving to **In Production** with only the non-sensitive `drive.appdata` scope removes the 7-day expiry and supports personal use without CASA verification.

### Step 3: Create the Android OAuth Client

1. Go to **APIs & Services -> Credentials -> Create Credentials -> OAuth client ID**.
2. Choose **Android**.
3. Set **Name** to `TachiMeowmi Android`.
4. Set **Package name** to:
   ```text
   app.tachimeowmi
   ```
5. Set **SHA-1 certificate fingerprint** to the release keystore fingerprint:
   ```text
   16:CB:ED:6B:5B:3E:47:23:74:B9:EF:8C:CC:31:50:AA:9F:41:D6:66
   ```
6. Click **Create**. No client secret is needed for Android.
   - If you also want to test debug builds (`app.tachimeowmi.dev`), create a second Android OAuth client with package name `app.tachimeowmi.dev` and your local debug keystore SHA-1.

### Step 4: Create the Desktop App OAuth Client (Windows Sync Bridge)

In the **same** Google Cloud project:

1. Go to **APIs & Services -> Credentials -> Create Credentials -> OAuth client ID**.
2. Choose **Desktop app**.
3. Set **Name** to `TachiMeowmi Windows Sync Bridge`.
4. Click **Create**.
5. Copy the **Client ID** and optional **Client Secret** shown in the dialog. (Do not commit the downloaded `client_secret_*.json` file into the repository.)

### Step 5: Sign In on Android

1. Install the signed TachiMeowmi release APK (`app.tachimeowmi`).
2. Open **More -> Cloud Sync** (or **Settings -> Cloud Sync**).
3. Tap **Sign in with Google** and approve access to Google Drive app data.
4. Initial sync runs automatically and schedules background sync.

---

## 3. Windows Suwayomi-Server + Sync Bridge Setup

The Windows Sync Bridge uses only Python 3.12+ standard library modules. No `pip install` is needed.

### Step 1: Install Suwayomi-Server Under `D:\DevTools\suwayomi`

1. Download the latest Windows release zip of Suwayomi-Server from its official GitHub Releases page.
2. Extract it to:
   ```text
   D:\DevTools\suwayomi
   ```
3. Launch Suwayomi-Server and confirm it opens at `http://127.0.0.1:4567`.
4. Keep extensions and categories aligned with your Android library. The bridge matches manga by `(sourceId, url)` and categories by `name`.

### Step 2: Configure the Windows Sync Bridge

1. Confirm Python 3.12 or newer is installed:
   ```powershell
   python --version
   ```
2. From the repository root, create your local config template:
   ```powershell
   .\tools\windows-sync-bridge\start-sync-bridge.ps1 -Command setup-check -InitConfig
   ```
   This creates:
   ```text
   %LOCALAPPDATA%\TachiMeowmi\sync-bridge\config.json
   ```
3. Open `%LOCALAPPDATA%\TachiMeowmi\sync-bridge\config.json` and fill in:
   - `googleClientId`: the Desktop App OAuth Client ID from Step 4 above.
   - `googleClientSecret`: the Desktop App OAuth Client Secret from Step 4 (Google Cloud Console requires this for Desktop OAuth token exchange when issued).
   - `suwayomiUrl`: default `"http://127.0.0.1:4567"`.
   - `suwayomiAuthMode`: `"NONE"`, `"SIMPLE_LOGIN"`, or `"UI_LOGIN"`.
   - `suwayomiUsername` / `suwayomiPassword`: fill in only if `suwayomiAuthMode` is not `"NONE"`.
   - `syncIntervalMinutes`: default `15`.

All config, OAuth tokens (`tokens.json`), and local diff snapshots (`sync_snapshot.json`) stay in `%LOCALAPPDATA%\TachiMeowmi\sync-bridge\`, outside the git repo.

### Step 3: Verify, Sign In, and Sync

Run these commands from the repository root:

```powershell
# Validate Python, config.json, and Suwayomi reachability
.\tools\windows-sync-bridge\start-sync-bridge.ps1 -Command setup-check

# Sign in to Google Drive appDataFolder (opens your browser once)
.\tools\windows-sync-bridge\start-sync-bridge.ps1 -Command login

# Run one bidirectional ETag-safe sync cycle
.\tools\windows-sync-bridge\start-sync-bridge.ps1 -Command sync

# Check auth, Suwayomi status, and last sync time
.\tools\windows-sync-bridge\start-sync-bridge.ps1 -Command status

# Optional: run continuously every 15 minutes (Ctrl+C to stop)
.\tools\windows-sync-bridge\start-sync-bridge.ps1 -Command daemon -Interval 15
```

### What the Windows Bridge Preserves

Because Suwayomi-Server does not model every TachiMeowmi Android feature, the bridge preserves these fields verbatim during every merge:

- Panel Bookmarks (`panelBookmarks` and `deletedPanelBookmarks`)
- Category `shelfKind` and `isHiddenVault`
- Manga `viewerFlags`, `chapterFlags`, and `tracks`

Multi-source links (`unifiedWorks` and `deletedUnifiedWorks`) are not in that list: the desktop app can link, reorder, and unlink a title's sources too, so the bridge merges them with the phone's and the later change wins. See "Linked Sources" in `tools/windows-sync-bridge/README.md`.

---

## Troubleshooting

- **"Could not reach Suwayomi-Server":** Make sure Suwayomi-Server is running and listening on `suwayomiUrl` (default `http://127.0.0.1:4567`).
- **Google login fails with `invalid_grant` or expired session:** Re-run `.\tools\windows-sync-bridge\start-sync-bridge.ps1 -Command login`, and double-check that your OAuth consent screen is set to **In Production**.
- **Android sign-in fails with developer error (`10`):** Verify the Android OAuth client uses package name `app.tachimeowmi` and SHA-1 `16:CB:ED:6B:5B:3E:47:23:74:B9:EF:8C:CC:31:50:AA:9F:41:D6:66`, and matches the signed APK.
- **Tracker setup dialog appears when tapping Login:** Enter your AniList or MyAnimeList Client ID from Section 1.
