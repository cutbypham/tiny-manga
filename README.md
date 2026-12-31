<div align="center">
  <img src="docs/icon.svg" width="84" height="84" alt="tiny-manga icon" />
  <h1>tiny-manga</h1>
  <p><b>A tiny, fast, pure-black OLED Android manga reader built for one-handed reading.</b></p>
  <blockquote>~5.7 MiB. Smaller than a single chapter, and somehow still faster than waiting for weekly releases.</blockquote>
</div>

## Screenshots

<table>
  <tr>
    <td align="center"><b>Library</b></td>
    <td align="center"><b>Browse &amp; Filters</b></td>
    <td align="center"><b>Manga Detail</b></td>
    <td align="center"><b>OLED Reader</b></td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/library.png" width="210" alt="Library screen" /></td>
    <td><img src="docs/screenshots/browse_filter.png" width="210" alt="Browse and Filters screen" /></td>
    <td><img src="docs/screenshots/detail.png" width="210" alt="Manga Detail screen" /></td>
    <td><img src="docs/screenshots/reader_hud.png" width="210" alt="OLED Reader screen" /></td>
  </tr>
</table>

*Demo artwork shown in screenshots is original placeholder art created for this README. No sources or copyrighted content are bundled.*

## Why tiny-manga?

- **One-handed OLED UI:** Passive top headers, a single floating `[ 🔍 ]` thumb pill, bottom search with a unified 2-column Library + 3-column extension results grid, a sticky bottom Detail bar (`Resume | Save | Sort | ⋮`), bottom-anchored OLED filter/action sheets, pull-to-refresh, and **double-tap History** to jump straight back into your last unfinished chapter.
  *(Your thumb shouldn't need a gym membership just to reach the search bar.)*
- **Built for 3 AM reading:** Pure `#000000` black, tile-per-item 32-bit `ARGB_8888` vertical webtoon reader (no muddy color banding), seamless chapter transitions with a 2s bottom pill, pinch-to-zoom, right-edge scrubber rail, and a **0-70% OLED Night Dimmer** overlay.
  *(Zero trackers. The only thing judging your reading history at 3 AM is you.)*
- **Fast & featherweight:** Pure Kotlin + Android Views (zero Compose), touch-down chapter prefetch, zero-copy CBZ streaming, and a **576 MB split disk cache** (64 MB covers + 512 MB pages).
  *(Why did the bloated reader cross the road? It didn't, it's still compiling Compose.)*
- **Bring your own sources & sync:** Read local `.cbz` archives or image folders, load user-installed Tachiyomi/Mihon `1.6`-compatible extensions, add user-supplied `index.pb` repos, save filter presets, and sync progress via plain JSON for **Syncthing**.

## Non-goals

- No bundled manga or copyrighted content
- No built-in sources or default extension repository URLs
- No trackers (AniList/MAL), ads, or telemetry
- No automatic CAPTCHA / anti-bot bypass: Cloudflare challenges are solved via a manual, user-initiated in-app WebView prompt (never in the background, never silently).

*(If it's not in your folder or your own repo, we don't know her.)*

## Progress Sync Format (`progress.json`)

Keyed by normalized series title/ID (not tied to a single site URL) so your progress survives dead sources:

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

## Status (`v0.20.37`)

- **Library & History:** 2-column cover grid with unread badges, `44dp` quick-play hitboxes, pull-to-refresh (banner progress, no stuck spinner), bottom multi-select dock, unified bottom search grid, and History list with double-tap-to-resume last unfinished chapter
- **Browse & Filters:** 3-column thumbnail grid, bottom chip/search dock, `SAVED: DIM / HIDE` toggle, tag/genre filters, saved presets, `BrowseCache`, and combined English/Multi available extensions with `+ REPO` right below Installed
- **Local & Offline:** zero-copy CBZ streaming (`FileChannel` / `ZipFile`), SAF image folders, and offline chapter downloads with atomic validated `.cbz` writes
- **OLED Reader:** 32-bit `ARGB_8888` tile-per-item vertical webtoon reader, seamless transitions, 2s chapter pill, fling-aware prefetch, Night Dimmer (0-70%), vertical/paged modes, bottom-aligned thumb scrubber rail, and binder-safe chapter handoff (no `TransactionTooLargeException` on long series)
- **Extension host (`1.6` compat):** `PathClassLoader`, `suspend` `CatalogueSource`/`HttpSource`, `SManga`/`SChapter.memo`, `ConfigurableSource`, `OkHttp 5.3.0` + Brotli/Zstd, `Jsoup`, `RxJava 1`, user-supplied `index.pb` repos, `mihon://extension-store` deep-link support, sanitized APK installs with package verification
- **Hardening (v0.21):** API 35 edge-to-edge system-bar insets on all screens, Homework mode `FLAG_SECURE` on API 26–32, profile-isolated sync/backups with Homework excluded from external export by default, exported `auto_*` debug intents gated to debug builds

## License

MIT
