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

## Status
Spec locked in — Android project scaffold coming next.

## License
MIT
