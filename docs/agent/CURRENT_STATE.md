# Current state

**Updated:** 2026-12-12 (evening)

**Phase:** 0 — design book. **No app code yet, by design.**

## Done

- Repo, name, license. Renamed Salon → **Masach (מסך)**, repo `masach-launcher`, package `io.github.davidrotner.masach`.
- **Design book v1.0** — `docs/design/DESIGN_BOOK.md` + `docs/design/design-book.html` (self-contained: fonts embedded, no network).
  - ch. 1 principles, ch. 2 brand derivation from FreeKtuviot / ScrapisTV / round-one mockups, ch. 3 three directions, ch. 4 tokens, ch. 5 full remote map, ch. 6 component inventory, ch. 7 screen matrix, ch. 8 RTL, ch. 9 perf budget, ch. 10 appendix.
- **Three visual directions**, each with a real 1920×1080 render and a states sheet:
  - `directions/quiet/` — typographic, text-only app rows, cyan focus bar.
  - `directions/cinematic/` — red masthead with the clock, poster headline, focus = full color inversion.
  - `directions/mechanical/` — blueprint grid, key-cap tiles, yellow focus frame.
- **Screen matrix** — 8 renders in `docs/design/screens/` (0 apps, 5, 20, loading, error, search, settings, wallpaper), generated from `screens.html` + `tokens.css`.
- **Remote map** — every key (D-pad, OK, Back, Home, Menu, Play/Pause, Next/Prev, CH±, volume, Netflix/YouTube, ALL_APPS, long-press OK/Back, mic) across five contexts, plus key-repeat timings and what we deliberately do not intercept.

## Waiting on

- **Approval of the direction.** Recommendation: direction B (`cinematic`) with three amendments — smaller red block (640×300), one shadow only on the focused tile, drop the meta column from the daily screen. Everything downstream depends on this one decision.

## Not started

- Android project skeleton (Gradle, Compose for TV), Home intent, app list query, focus engine, RTL layout.
- Config file format (wallpaper, accent, hidden apps, order).
- Release pipeline and install guide.

## Open questions

- Compose for TV vs classic Views: decide after PSS measurement on the device.
- Categories in the grid: v1 or v1.1.
- Wallpaper source: local file only, or also built-in gradients (proposed: both).
- Click sound: off by default; final call before 1.0.
