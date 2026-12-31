# AGENTS.md — `tiny-manga`

Pure-Kotlin + Android Views minimalist OLED manga reader (`com.cutbypham.tinymanga`, `minSdk 26`, `compileSdk/targetSdk 35`, JDK 17, Gradle 8.10+, MIT).

## Hard Guardrails

- **No UI framework bloat:** Keep pure Android Views (`AppCompat`, `RecyclerView`, `SwipeRefreshLayout`, `viewBinding = false`). Never add Jetpack Compose, Material Components, Hilt/Dagger, Room, or Coil.
- **APK size budget:** Keep the minified release APK under **6.0 MiB** (`arm64-v8a` + `armeabi-v7a`, `isMinifyEnabled = true`, `isShrinkResources = true`). Check exact byte delta on every change.
- **Extension ABI (`1.6`):** Never rename, strip, or break public contracts in `eu.kanade.tachiyomi.**`, `uy.kohesive.injekt.**`, `app/proguard-rules.pro`, or shared extension libs (`okhttp 5.3.0`, `jsoup`, `rxjava 1`, `kotlinx.serialization`, `avif`).
- **BYO non-goals:** Zero bundled manga, zero hardcoded source/repo URLs, zero trackers (AniList/MAL), ads, or telemetry.
- **OLED & modal consistency:** Pure `#000000` background; use `UiSheet` for sheets/confirmations—do not add raw `AlertDialog.Builder` dialogs.
- **Privacy & threading:** Never leak Homework (`hidden = true`) entries across profiles, Recents/screenshots, or external sync without opt-in. Never run disk/network/SAF I/O on the UI thread, hold `synchronized` across I/O, or touch Views/Dialogs without `!isFinishing && !isDestroyed`.
- **Debug extras:** Gate any `auto_*` test/demo Intent extras behind `BuildConfig.DEBUG`.
- **Version bump on every change:** Before committing any code change, bump `versionCode` (+1) and `versionName` (patch/minor) in `app/build.gradle.kts` so the phone's installed version always reflects the latest code. Update `README.md` ## Status line to match. Never commit without a version bump.
- **Scope:** Keep temporary bug lists and sprints in separate handoff docs—keep this file strictly for permanent repo rules.

## Architecture Map

| Path | Responsibility |
| :--- | :--- |
| `app/src/main/java/com/cutbypham/tinymanga/` | App core (39 files): Activities (`Main`, `Browse`, `MangaDetail`, `Reader`, `SourcePreferences`, `WebView`), `PageDecoder`, `ComicSource`/`OnlineComicSource`, `ChapterDownloader`, `StorageManager`, `LibraryStore`/`ProgressStore`, caches, `ExtensionHost`/`ExtensionRepoClient`, `BackupManager`/`KomikkuBackupImporter`, `ProfileManager`, `UiSheet` |
| `app/src/main/java/eu/kanade/tachiyomi/` | Tachiyomi/Mihon `1.6` compat shims (18 files): `CatalogueSource`, `HttpSource`, `SManga`/`SChapter`/`Page`, `NetworkHelper`, `AndroidCookieJar`, `CloudflareSolver`, `RateLimitInterceptor` |
| `app/src/main/java/uy/kohesive/injekt/` | Lightweight `Injekt` singleton registry (2 files) required by loaded extension APKs |
| `app/src/main/res/layout/` & `values/themes.xml` | 15 OLED XML layouts & themes (`Theme.TinyManga`, `Theme.TinyManga.Reader`) |
| `app/build.gradle.kts` & `app/proguard-rules.pro` | SDK 35 config and R8 keep rules (`-dontobfuscate` + extension runtime keeps) |

## Build & Verification Commands

This repo uses system `gradle` (no `gradlew` wrapper). Run from the repo root before committing:

```powershell
# 1. Build debug + minified release APKs
gradle assembleDebug assembleRelease --no-daemon

# 2. Enforce 6.0 MiB release APK cap
$apk = Get-Item "app\build\outputs\apk\release\*.apk"
"{0:N0} bytes ({1:N2} MiB)" -f $apk.Length, ($apk.Length / 1MB)

# 3. Install & smoke-check on device/emulator (verify Android 13 + API 35 insets)
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb logcat -d -s AndroidRuntime:E TinyMangaPerf:I TinyMangaCover:W TinyMangaBrowse:E
adb shell dumpsys gfxinfo com.cutbypham.tinymanga | Select-String "Janky frames|90th percentile"
```

## Change Checklist

1. Verified `gradle assembleRelease --no-daemon` passes and the release APK stays under 6.0 MiB.
2. Verified edge-to-edge insets (`targetSdk 35`) and `>= 44dp` touch targets on edited screens.
3. Verified R8 kept `eu.kanade.tachiyomi.**` and at least one real extension loads cleanly.
4. No new `notifyDataSetChanged()` in hot paths or unclosed `ZipFile`/`FileChannel`/`Response`.
