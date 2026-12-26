# TachiMeowmi Friend Guide

TachiMeowmi is a personal manga reader for Android with optional Windows PC sync. It contains no manga, no built-in extension stores, and no ads.

## 1. Install on Android

1. Download `TachiMeowmi-arm64-v8a-release.apk` from the shared Google Drive folder.
2. Tap the downloaded APK to install. If Android asks, allow **Install unknown apps** once for your browser or Files app.
3. Launch **TachiMeowmi**. (It installs cleanly alongside stock Mihon without replacing it.)
4. For future updates, open **More -> App Updates** inside the app.

## 2. Add an Extension Store

TachiMeowmi does not bundle any stores or sources. To browse extensions:

1. Open **Browse -> Extensions -> Extension stores**.
2. Tap **Add** and paste the store URL you use, for example:
   ```text
   https://github.com/keiyoushi/extensions/raw/repo/index.pb
   ```
3. Return to **Browse -> Extensions** to install extensions privately inside TachiMeowmi.

## 3. Optional: Cloud Sync (Your Own Private Google Drive)

Each person uses their own Google account and private Google Drive hidden app folder (`appDataFolder`). Nobody else can see your library.

- Open **More -> Cloud Sync** and tap **Sign in with Google**.
- If you also read on a Windows laptop or PC, extract `TachiMeowmi-Windows-Sync-Pack.zip` from the shared Google Drive folder and double-click `Start-TachiMeowmi-Windows.bat`. It installs Suwayomi-Server and portable Python automatically and connects to your own Google Drive.
- Full setup notes: `docs/CLOUD_SYNC_SETUP.md`.

## 4. Optional: Trackers

- **MangaUpdates:** Open **More -> Settings -> Tracking -> MangaUpdates** and sign in with your username and password.
- **AniList / MyAnimeList:** Open **More -> Settings -> Tracking**, tap AniList or MyAnimeList, and follow the 2-step Client ID dialog (free, takes 1-2 minutes).

## 5. Backups & Important Warning

Private extensions and your local library are stored inside TachiMeowmi's app data. Uninstalling TachiMeowmi or clearing app storage deletes them unless you backed up first.

Always either:

- Keep **More -> Cloud Sync** enabled, or
- Export a `.tachibk` backup under **More -> Data and storage -> Create backup** before uninstalling or changing phones.
