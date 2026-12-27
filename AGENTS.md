# TachiMeowmi Working Rules

TachiMeowmi is an Android manga reader forked from Mihon `v0.21.3`, pairing Mihon's extension-hosting engine with an original editorial UI and reading experience.

## Extension Host Contract (Non-Negotiable)

Read `docs/CONTRACT.md` before changing any build, DI, network, manifest, or extension-adjacent file.

### Forbidden Paths (DO NOT MODIFY)

- `source-api/**`
- `core/common/src/main/kotlin/eu/kanade/tachiyomi/network/**`
- `app/src/main/java/eu/kanade/tachiyomi/extension/**`
- `app/src/main/java/mihon/app/di/injekt/**`
- `app/proguard-rules.pro`
- `gradle/libs.versions.toml` — never bump, downgrade, or remove OkHttp, jsoup, `kotlinx.serialization`, `kotlinx.coroutines`, RxJava, Injekt, or QuickJS.

### Contract Guard Command

Run before every commit, review handoff, or release — output MUST be empty:

```powershell
git diff --name-only v0.21.3..HEAD -- source-api core/common/src/main/kotlin/eu/kanade/tachiyomi/network app/src/main/java/eu/kanade/tachiyomi/extension app/src/main/java/mihon/app/di/injekt app/proguard-rules.pro
```

## Build & D:\DevTools Workspace Hygiene

- **Verified JDK 21 Toolchain (Required for Gradle):** `dev.zacsweers.metro:gradle-plugin:1.4.5` requires JVM 21+ to run Gradle (even though Kotlin/Java bytecode compilation targets remain Java 17). Set `JAVA_HOME` to the portable Eclipse Temurin JDK 21 on `D:\DevTools\` before invoking `.\gradlew.bat`:
  ```powershell
  $env:JAVA_HOME="D:\DevTools\jdk-21\jdk-21.0.13.1+2"
  $env:Path="$env:JAVA_HOME\bin;$env:Path"
  ```
- Keep all Android SDK, NDK, Gradle caches, and temporary build files on `D:\DevTools\`:
  - `ANDROID_HOME=D:\DevTools\android-sdk`
  - `ANDROID_SDK_ROOT=D:\DevTools\android-sdk`
  - `ANDROID_USER_HOME=D:\DevTools\android-user`
  - `GRADLE_USER_HOME=D:\DevTools\gradle`
  - `TEMP=D:\DevTools\temp` and `TMP=D:\DevTools\temp`
- `local.properties` (`sdk.dir=D\:\\DevTools\\android-sdk`) and `keystore.properties` stay gitignored and local.
- Release keystore lives off-repo at `D:\DevTools\keystores\tachimeowmi-release.jks` (backed up in `D:\DevTools\keystores\backup\`). Never commit `*.jks`, `*.keystore`, `keystore.properties`, `local.properties`, or `.env*` files, and never paste keystore passwords into tracked files, logs, or commits.
- Keep Mihon telemetry, Crashlytics mapping upload, and Mihon's GitHub updater hard-disabled in `gradle/build-logic/src/main/kotlin/mihon/gradle/BuildConfig.kt`.

## Architecture & Code Conventions

- Stack: Kotlin coroutines and `Flow`, Jetpack Compose with Material 3, Metro DI (keep Injekt solely inside the untouched extension bridge), SQLDelight, OkHttp, `kotlinx.serialization`, `kotlinx.datetime`, Coil, and moko-resources.
- UI accesses data through domain interactors and reactive `Flow`s; keep disk and network work off the main thread (never `runBlocking` or `GlobalScope`).
- Edit base English strings only in `i18n/src/commonMain/moko-resources/base/strings.xml` (plus `app/src/debug/res/values/strings.xml` for debug-only app name). Do not hand-edit translated locale files.
- Keep `namespace = "eu.kanade.tachiyomi"` and `applicationId = "app.tachimeowmi"` (debug suffix `.dev`).
- Keep `tachiyomi://add-repo`, `mihon://extension-store`, and `eu.kanade.tachiyomi.SEARCH` deep links intact.
- Keep all 12 `TrackerManager` IDs registered for `.tachibk` backup compatibility while surfacing only AniList, MyAnimeList, and MangaUpdates by default.
- Formatting follows `.editorconfig` (4-space Kotlin/XML indent, 120-char line limit, trailing commas). Do not introduce compiler or lint warnings.

## Verification

- Before every commit or push that touches Kotlin/XML code, run `.\gradlew.bat spotlessApply spotlessCheck --no-daemon` (and verify the Contract Guard is still empty so Spotless never modifies forbidden paths), since GitHub `Build & Test` enforces `spotlessCheck`.
- Verify builds with Gradle (`.\gradlew.bat clean spotlessCheck testDebugUnitTest assembleDebug assembleRelease --no-daemon`) using JDK 21 (`D:\DevTools\jdk-21\jdk-21.0.13.1+2`) and caches pointed at `D:\DevTools\`.
- Run the Contract Guard command and confirm `git status` contains zero secrets or forbidden-path edits.
- For UI or behavior changes, validate on a real Android device or emulator against `docs/SMOKE.md`.

## Google Drive APK Distribution

- **Default Release Trigger (Always Keep Drive Updated):** Whenever user-facing app changes are finalized and pushed to `main` (unless the user explicitly says not to build/release, or the commit is docs/formatting/CI-only), bump `version.json` and `app/build.gradle.kts` in lockstep, push the commit and matching `v<version>` tag, build and `apksigner`-verify the signed release APK (`CN=TachiMeowmi`), build and self-test `TachiMeowmi.exe`, and update ALL THREE persistent Drive files below in place.
- Target Drive folder: `Games` (`1PKKE3oKSo7HeqIEW-r1VS0cbW_N9fNhI`)
- Existing persistent Android APK file ID: `1sdru2mXnHp9Yw9ztJwny8aksjxiOQBgJ`
- Existing persistent Windows EXE file ID: `1MH1-hDs30bR5xweHm5WUt0lownbTJSh5`
- Existing persistent version manifest file ID (`TachiMeowmi-version.json`): `1mb-ZMbRAxcFbGnsjV5kOXiW1695soxam`
- Required Drive filenames: `TachiMeowmi-arm64-v8a-release.apk`, `TachiMeowmi-Windows.exe` (always include the app name in Drive filenames, never generic `app-arm64-v8a-release.apk` or `app-debug.apk`), and `TachiMeowmi-version.json`.
- After verifying the signed release APK with `apksigner` (`CN=TachiMeowmi`) and compiling/self-testing the Windows EXE, update all three existing Drive files in place to keep links stable:
  ```powershell
  gdrive mutate update 1sdru2mXnHp9Yw9ztJwny8aksjxiOQBgJ app\build\outputs\apk\release\app-arm64-v8a-release.apk
  gdrive mutate update 1MH1-hDs30bR5xweHm5WUt0lownbTJSh5 D:\DevTools\suwayomi\TachiMeowmi.exe
  ```
  Then write an enriched UTF-8 (no BOM) temp manifest at `D:\DevTools\temp\TachiMeowmi-version.json` containing `version`, `build`, `releaseNotes`, `apkAssetName` (`"TachiMeowmi-arm64-v8a-release.apk"`), exact `apkSizeBytes`, lowercase `sha256`, `driveApkFileId` (`"1sdru2mXnHp9Yw9ztJwny8aksjxiOQBgJ"`), `windowsAssetName` (`"TachiMeowmi.exe"`), exact `windowsSizeBytes`, lowercase `windowsSha256`, and `driveWindowsFileId` (`"1MH1-hDs30bR5xweHm5WUt0lownbTJSh5"`), update Drive in place, and delete the temp file:
  ```powershell
  gdrive mutate update 1mb-ZMbRAxcFbGnsjV5kOXiW1695soxam D:\DevTools\temp\TachiMeowmi-version.json
  Remove-Item D:\DevTools\temp\TachiMeowmi-version.json -Force
  ```
- Ensure the Drive files are named `TachiMeowmi-arm64-v8a-release.apk`, `TachiMeowmi-Windows.exe`, and `TachiMeowmi-version.json` (use `gdrive mutate rename` if needed). Never run public sharing (`--type anyone`) or destructive Drive commands without explicit instruction.
