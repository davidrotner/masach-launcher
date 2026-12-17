---
name: masach-design
description: Masach TV launcher design language (round 2, approved). Use before building, changing or reviewing any Masach UI — Compose screens, overlays, control centre, remote web UI — or when choosing colors, type, spacing, focus or motion for it.
---

# Masach design (round 2)

The approved language is the cinematic prototype in `docs/design/round2/` (DECISIONS #10). The round-1 directions in `docs/design/directions/` and the cinematic red-masthead recommendation in `DESIGN_BOOK.md` v1.0 are **superseded** — do not use them.

## Sources of truth (read in this order, only what you need)
1. `app/src/main/java/io/github/davidrotner/masach/ui/Tokens.kt` — canonical colors, `Design.px/sp`, `Motion`. Never hard-code a value that exists there.
2. `docs/design/design-book-r2.html` — the full round-2 book (composition, components, nav, control centre, budget).
3. `docs/design/round2/IMPLEMENTATION.md` — reference-vs-code measurements and intentional deviations.
4. `docs/design/round2/home.jpg` — visual reference; `compare.jpg` reference vs device.

## Principles
1. **Focus is the product.** Champagne ring `Palette.Focus #FFF2DC` + scale + lift + glow. Must read from 3 m on any wallpaper.
2. **The wallpaper is the mood.** Full-screen photo; everything else is translucent layers over it.
3. **Static at rest.** 0 frames when idle. Background drift is off by default; motion only in response to a key.
4. **Hebrew first.** Full RTL; arrows follow physical direction; clock and numbers stay LTR.
5. **Beauty on a budget.** No live blur (API 28, no `RenderEffect`) — use pre-blurred 320×180 bitmaps; glass = gradient + 1px hairline + shadow; no Material; UI PSS < 40 MB.

## Core tokens (from Tokens.kt)
- Colors: Base `#26242A`, Text `#FFF8F0`, Eyebrow `#E8DACB`, HeroBody `#F3E9DF`, Champagne `#E8BD90`, Focus `#FFF2DC`, ApplyBg `#F5E9D8`/ApplyFg `#2A251F`, HintText `#E3D9D1`, DockBorder `#40F6E5D4`, ToastBg `#EF292328`.
- Glass: gradient `#b7b1b431 → #b2a3a51a → #cdc3c824`, border 1px DockBorder.
- Type (px @1920×1080): clock 104/300 (Noto Sans Light), hero title 70/500, brand 46/300, body 31/400, date 27, eyebrow 26, labels/buttons/toast 25, hints 20. UI font: Noto Sans Hebrew (Light/Regular/Medium only).
- Radii: card 27, dock 48, dock item 34, toast 28, buttons pill.
- Motion: bg fade 520 ms, card focus 260, dock focus 220, rail grow 300, blur fade 320, toast 1800; easing `cubic-bezier(.2,.75,.2,1)`. Animate via `graphicsLayer` (alpha/scale/translation), never by recomposing layout.
- All sizes are written in 1920×1080 design pixels and converted with `LocalDesign.current.px()/sp()`.

## Rules for new UI
- New screens and settings are **overlays on the home composition**, not separate screens (DECISIONS #16): dark glass layer, traps focus, Back closes it and returns focus to the opener.
- Every focusable needs visible focus, pressed, disabled, loading, empty and error states.
- Reuse Palette/Motion; if a value is missing, add it to `Tokens.kt` with a comment, don't inline it.
- Text over photos gets a text shadow.
- At most two full wallpapers in memory; JPEG 1280×720.
- Don't capture Volume, Mic, Netflix/YouTube keys. Entry to the control centre: long-press OK (500 ms) or MENU.
- Not in scope, by design: search, categories, "continue watching", recommendations, ads, Play Services, WebView, network images, service logos.

## Before claiming done
- Verify key handling against `ui/HomeScreen.kt` (nav in the book was written from docs, not re-verified in code).
- Screenshot at 1920×1080 on the API 28 TV emulator and compare with `round2/home.jpg`.
- Check `dumpsys gfxinfo` shows 0 frames at rest after your change.

## Gaps
Post-round-2 screens (pairing, transfer/screenshot approval overlays, personal wallpaper, updates) are not yet documented in the book — follow the rules above and match existing overlays in `ui/`.
