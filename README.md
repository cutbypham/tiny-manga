# tiny-manga

Tiny, fast, pure-black OLED Android manga reader with local CBZ/folder support, user-installed extension compatibility, and zero-server Syncthing progress sync.

> **5.67 MB.** Smaller than one chapter. #1 smallest manga reader (~2.3x smaller than Kotatsu, ~11x smaller than Mihon).

## Goals (v1)
- **Minimal & fast:** Kotlin + pure Android Views (no Compose, no trackers, no bloat)
- **Pure-black OLED UI:** distraction-free reading on a single clean interface
- **Reading modes:** vertical webtoon scroll + paged manga (RTL & LTR)
- **Local library:** read `.cbz` archives and image folders directly from storage
- **Extension host:** load user-installed Tachiyomi/Mihon-compatible extension APKs
- **Phone ↔ PC sync:** plain JSON reading progress file designed for **Syncthing** (no server/account required)

## Non-goals
- No bundled manga or copyrighted content
- No built-in sources or default extension repository URLs
- No trackers (AniList/MAL), backups, migrations, or ads
- No automatic CAPTCHA / anti-bot bypass (manual in-app WebView when needed, same model as generic readers)

## Planned Progress Sync Format (`progress.json`)
Keyed by series title/ID (not tied to a single site URL) so progress survives dead sources:

```json
{
  "version": 1,
  "items": {
    "example-series": {
      "title": "Example Series",
      "chapter": "12",
      "page": 4,
      "mode": "vertical",
      "updatedAt": "2026-12-30T18:00:00Z"
    }
  }
}
```

## Build
Requires JDK 17, Gradle 8.10+, and Android SDK 35.

```bash
gradle assembleRelease
```

## Status
**~5.67 MB** R8-shrunk release APK (`v0.2.0`), pure Kotlin `2.2.0` + Android Views (zero Compose), **verified live on device with real `1.6.x` extensions**:
- **Bottom-nav Home:** **Library** (3-column cover grid, unread badge, **Check Updates**), **History**, **Local & Sync**, **Extensions**
- **3-column thumbnail Browse grid:** live popular/search + Load More using each source's own `OkHttpClient` & `Headers`
- **Local library:** CBZ streaming (`ZipFile` random access, no full extraction) & SAF image folders
- **Cover & page disk cache:** 128 MB LRU cache for snappy repeat loads
- **Offline downloads:** long-press any chapter to save as local `.cbz` (automatically opened offline)
- **Syncthing sync:** zero-server **`progress.json` + `library.json`** (atomic writes, last-write-wins merge, pick existing or create new)
- **OLED Reader:** **Vertical / Paged RTL / Paged LTR**, **pinch-to-zoom + double-tap zoom**, left/center/right tap zones, volume-key paging, keep screen on, HUD Back, **Prev/Next Chapter + auto-advance**, bounded `RGB_565` decoder
- **Extension host (`1.6` compat):** `PathClassLoader`, `suspend` `CatalogueSource`/`HttpSource`, `SManga`/`SChapter.memo`, `ConfigurableSource`, `PreferenceSource`, `RateLimitInterceptor`, `UncaughtExceptionInterceptor`, `UserAgentInterceptor`, pass-through `CloudflareInterceptor`, `Injekt` (`InjektKt.getInjekt()` + `FullTypeReference`), `OkHttp 5.3.0` + `okhttp-brotli` + `okhttp-zstd`, `kotlinx-serialization-json 1.9.0` + `-okio`, `Jsoup`, `RxJava 1`, `androidx.preference`, plus user-supplied `index.pb` repo browser, `mihon://extension-store` deep-link support, & Android installer handoff
- Zero built-in sources, zero default repo URLs, no anti-bot bypass (manual in-app `WebView` only)

## License
MIT
