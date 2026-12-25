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

## D:\DevTools Workspace & Secret Hygiene

- Keep all Android SDK, NDK, Gradle caches, and temporary build files on `D:\DevTools\`:
  - `ANDROID_HOME=D:\DevTools\android-sdk`
  - `GRADLE_USER_HOME=D:\DevTools\gradle-home`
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

- Verify builds with Gradle (`assembleDebug`, `assembleRelease`, and `./gradlew check` / Spotless as applicable) with caches pointed at `D:\DevTools\`.
- Run the Contract Guard command and confirm `git status` contains zero secrets or forbidden-path edits.
- For UI or behavior changes, validate on a real Android device or emulator against `docs/SMOKE.md`.
