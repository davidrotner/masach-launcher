# Current state

**Updated:** 2026-12-12 (late)

**Phase:** 1 — the app exists and builds. The approved visual language is implemented natively in Compose.

## Done

- Repo, name, license. `io.github.davidrotner.masach`, label **מסך**, MIT.
- Design book v1.0 (`docs/design/`), three explored directions, remote map, component inventory.
- **Approved direction** imported as the contract: `docs/design/round2/` (`home.jpg`, `reference.html`, `NOTES.md`, `IMPLEMENTATION.md`).
- **Android app written from scratch**, Kotlin + Compose, SDK 28:
  - `WallpaperStage`: 520ms cross-fade, 30s drift, parallax, pre-blurred copy for the dock focus state. All animated values are read inside `graphicsLayer`, so no recomposition per frame.
  - `Rail`: five scenes, active card grows (weight 1.3), 4px champagne focus ring with glow, mirrored bottom strip as a soft reflection, page dots.
  - `Dock`: smoked-glass gradient, hairline border, warm shadow, eight slots with stroked category glyphs and a 3px inset focus ring.
  - `Chrome`: clock (Noto Sans Light, 104px/300, tabular), Hebrew-calendar date via `android.icu` with a Gregorian fallback, brand block, hero, hint bar, toast.
  - Input: state-driven D-pad model (left = next in RTL), OK applies or launches, Back restores the saved wallpaper.
  - Persistence: chosen wallpaper in SharedPreferences.
- Builds: `assembleDebug`, `assembleRelease` (R8, signed locally), `lintDebug`, `testDebugUnitTest` all green. Release APK 2.1MB.

## Control centre (round 2)

- Long-press OK (or MENU, where the remote has it) opens a glass panel: memory, storage, temperature, background motion toggle, remote key inspector.
- Memory action uses `killBackgroundProcesses` (works on Android 9; the OS limits it from 11+).
- No root, no system permissions; anything that needs them was left out on purpose.
- Screenshots: `docs/design/round2/control-center.jpg`, `remote-test.jpg`.

## Performance (round 2)

- Material3 removed; text draws on `BasicText`.
- Background motion is **off by default**: `dumpsys gfxinfo` shows **0 frames rendered in 10 seconds at rest**. The toggle in the panel restores it.
- PSS 33.2MB (was 35.9MB), APK 2.0MB.
- First paint uses the cached thumbnail, so there is no black frame while the wallpaper decodes.

## Verified on an emulator

- Ran on an Android TV API 28 emulator at 1920×1080 / 320dpi. Screenshots in `docs/design/round2/` (`app-rail.jpg`, `app-applied.jpg`, `app-dock-focus.jpg`, `compare.jpg`).
- **PSS 35.8MB** with the full UI, under the 40MB budget.
- Three real bugs found and fixed: leanback-only apps missing, a single app stretching the dock, and the card reflection rendering as a hard strip.
- Frame times are meaningless there (TCG, no KVM). Cold start and sustained fps still need the box.
- Hebrew date formatting depends on `android.icu` data on the device; a fallback is in place but untested.
- Visual parity was checked against the reference numerically (see `IMPLEMENTATION.md` §2), not on a screen.

## Next

- Install on the Mi Box, capture `dumpsys meminfo` + `gfxinfo`, screenshot, compare with `docs/design/round2/home.jpg`.
- If jank: drop the five card shadows first (keep the focus glow), then lower the drift range.
- Decide the wallpaper master quality (currently the approved 1280x720 files).

## Open questions

- More than eight apps: the design has eight slots. Options: a second row, or a long-press drawer. Not built.
- Should the launcher expose a settings screen at all? Not in this round.
