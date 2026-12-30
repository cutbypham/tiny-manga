# tiny-manga

Tiny, fast, pure-black OLED Android manga reader with local CBZ/folder support, user-installed extension compatibility, and zero-server Syncthing progress sync.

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
Phase 1 + Phase 3 foundation build cleanly (**~1.31 MB** R8-shrunk release APK):
- Pure-black OLED main screen + reader (`RecyclerView`, zero Compose)
- CBZ streaming (`ZipFile` random access, no full extraction) & SAF image folder reading
- Natural page sorting + bounded `RGB_565` bitmap decoder (protects against OOM on tall webtoon strips)
- Vertical webtoon scroll + paged RTL / LTR modes
- Syncthing-friendly `progress.json` store (atomic writes, last-write-wins merge by `updatedAt`)
- Minimal extension host foundation (`ExtensionHost` via `PathClassLoader`, `AndroidCookieJar`, `NetworkHelper`, `ExtensionsActivity`, manual `WebViewActivity`) with `OkHttp` + `Jsoup` + `RxJava 1` R8 keep rules — zero built-in sources, zero default repo URLs, no anti-bot bypass

## License
MIT
