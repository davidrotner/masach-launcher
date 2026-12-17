# Design

> **Approved language:** [`round2/`](round2/). The directions in `directions/` below were explored earlier and rejected; they are kept for the record.

The design language for Masach, as a book plus working sources.

| File | Purpose |
|---|---|
| `design-book-r2.html` | **current book (v2.0, round 2)**. Agents: load the `masach-design` skill (`.claude/skills/masach-design/`) |
| `DESIGN_BOOK.md` | v1.0, superseded by round 2: the full text: principles, brand, directions, tokens, remote map, components, screens, RTL, perf |
| `design-book.html` | the same book as a document you open in a browser. Self-contained: fonts are embedded, no network calls |
| `directions/<slug>/` | three visual directions: `home.png`, `states.png`, `home.html`, `states.html`, `NOTES.md` |
| `screens/` | the eight-screen matrix rendered at 1920x1080 |
| `screens.html` | source for the matrix. `?s=five|twenty|empty|loading|error|search|settings|wallpaper` |
| `tokens.css` | colour, type and geometry tokens of the approved direction + embedded Heebo |

Regenerate a screen:

```bash
google-chrome --headless=new --disable-gpu --hide-scrollbars \
  --force-device-scale-factor=1 --window-size=1920,1080 \
  --screenshot=screens/search.png "file://$PWD/screens.html?s=search"
```

Rules: every screen is specified at 1920x1080, RTL first, with focus, pressed, disabled, loading, empty and error states. No service logos, no stock imagery, no network assets.
