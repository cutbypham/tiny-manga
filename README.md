<div align="center">
  <img src="docs/icon.svg" width="84" height="84" alt="tiny-manga icon" />
  <h1>tiny-manga</h1>
  <p><b>A tiny, fast, pure-black OLED Android manga reader built for one-handed reading.</b></p>
  <blockquote>~5.7 MiB. Smaller than a single chapter, and somehow still faster than waiting for weekly releases.</blockquote>
</div>

## TL;DR Features

- **One-handed OLED UI:** Floating search thumb pill, bottom search, sticky Detail bar (`Resume | Save | Sort | ⋮`), double-tap History to jump back into your last chapter.
- **3 AM reading:** Pure `#000000` black, 32-bit `ARGB_8888` vertical webtoon reader, pinch-to-zoom, right-edge scrubber rail, 0–70% OLED Night Dimmer.
- **Fast & featherweight:** ~5.7 MiB APK, pure Kotlin + Views (zero Compose), zero-copy CBZ streaming, 576 MB split disk cache.
- **Bring your own sources:** Local `.cbz` / image folders, Tachiyomi/Mihon `1.6` extensions, user-supplied `index.pb` repos, Syncthing progress sync.
- **Homework mode:** Hidden profile — `FLAG_SECURE` blocks Recents/screenshots, auto-locks when screen turns off, excluded from backups by default.
- **Infinite scroll:** Browse tab loads more automatically as you scroll — no "Load more" button.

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

## Homework Mode (Private Profile)

A hidden reading profile for manga you don't want showing up in Recents, screenshots, or backups.

- **FLAG_SECURE** on API 26+ — Recents previews and screenshots are blocked while unlocked.
- **Auto-lock** — locks back to Main when you leave the app or turn the screen off.
- **Hidden extensions & library** — entries are stored separately (`hw:` prefix) and never mixed with your Main library.
- **Excluded from Syncthing backups** by default — your Homework progress never leaks to external sync unless you opt in.
- **Grace window** — temporary auto-lock pause when installing/uninstalling extensions in Homework mode.

### How to use Homework Mode

1. **Go to the More tab** (bottom right of the main screen).
2. **Tap the app version text** (`TINY-MANGA v0.21.x`) **3 times quickly**.
   - You'll see a toast: *"Homework mode unlocked"*
   - The app switches to the Library tab.
3. **You're now in Homework mode.** Your hidden extensions and library entries appear here.
4. **To exit:** Tap the **Homework Badge** (visible at the top of the screen while in Homework mode) — it locks back to Main. Or tap the version text 3 times again.

### To hide an extension from Main (make it Homework-only)

1. Go to **Extensions** or the source list.
2. Open the menu on an extension.
3. Tap **"Hide from Main (Homework only)"** — it moves to Homework only.
4. Tap **"Show in Main"** to bring it back.

Switch into Homework mode from Main; switch back anytime.

## Non-goals

- No bundled manga or copyrighted content
- No built-in sources or default extension repository URLs
- No trackers (AniList/MAL), ads, or telemetry
- No automatic CAPTCHA / anti-bot bypass: Cloudflare challenges are solved via a manual, user-initiated in-app WebView prompt (never in the background, never silently).

*(If it's not in your folder or your own repo, we don't know her.)*

## Progress Sync Format (`progress.json`)

Keyed by normalized series title/ID so your progress survives dead sources:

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

## Status (`v0.21.16`)

- **Library & History:** 2-column cover grid, `44dp` quick-play hitboxes, pull-to-refresh, bottom multi-select dock, double-tap History resume
- **Browse & Filters:** 3-column grid, infinite scroll (no "Load more" button), `SAVED: DIM / HIDE` toggle, tag/genre filters, saved presets
- **Local & Offline:** zero-copy CBZ streaming, SAF image folders, offline chapter downloads with atomic validated writes
- **OLED Reader:** 32-bit `ARGB_8888` tile-per-item reader, auto-detect manga (Paged RTL) vs. webtoon (Vertical), border auto-crop, Fit-Height Pan & split spreads, adaptive 2-Half / 2×2 overlap stepping, L-shaped tap zones, debounced volume keys, AGSL CAS sharpening, Night Dimmer (0–70%), and exact screen/rotation restore
- **Extension host (`1.6` compat):** Tachiyomi/Mihon extensions, user-supplied `index.pb` repos, sanitized APK installs
- **Homework mode:** `FLAG_SECURE` on API 26–32, profile-isolated sync/backups, auto-lock on screen off

## License

MIT
