# Decisions

| # | Date | Decision | Why |
|---|---|---|---|
| 1 | 2026-12-12 | Name: Masach (מסך), repo `masach-launcher` | "screen": clear to a Hebrew speaker, short on the TV label |
| 2 | 2026-12-12 | No "Continue watching" | user explicit; state belongs to the apps |
| 3 | 2026-12-12 | Build from scratch, MIT, publish on GitHub | user wants full ownership and reuse |
| 4 | 2026-12-12 | Android TV 9 / 2GB is the primary target | that is the actual device at home |
| 5 | 2026-12-12 | Design first, code after approval | avoids building the wrong UI twice |
| 6 | 2026-12-12 | Renamed Salon -> Masach (מסך), repo `masach-launcher`, package `io.github.davidrotner.masach` | user: "Salon" describes a room, not the product; the name must say what it is |
| 7 | 2026-12-12 | Design book v1.0 with three directions; recommendation is `cinematic` (red masthead, focus by color inversion) with 3 amendments | strongest focus legibility at 3m + continues the brand language; the amendments keep it inside the 2GB budget |
| 8 | 2026-12-12 | App tiles carry the name as text only, no service logos | we do not invent or copy assets; the tile must render without any image loading |
| 9 | 2026-12-12 | Focus on a filled (accent) element uses a white ring, not the accent ring | red-on-red is invisible; found while rendering the empty-state CTA |
| 10 | 2026-12-12 | Approved language is the cinematic prototype in `docs/design/round2` (photo wallpaper, glass dock, champagne light) | user approved the mockup; it supersedes the three explored directions |
| 11 | 2026-12-12 | Implement natively in Compose, no WebView | explicit product requirement; also the only way to stay inside the 40MB / 60fps budget |
| 12 | 2026-12-12 | Dock blur is a pre-blurred 320x180 bitmap cross-faded on focus, not a live blur | API 28 has no RenderEffect; a live blur costs more than the rest of the screen combined |
| 13 | 2026-12-12 | Wallpapers stay at 1280x720 and are upscaled by the GPU | halves bitmap memory versus 1080p with no visible difference behind the scrim |
| 14 | 2026-12-13 | Background motion off by default, toggle in the control centre | 0 frames at rest versus 60fps of full-screen animation; the user asked for maximum speed |
| 15 | 2026-12-13 | No Material3 dependency | we only used Text; removing it cut classes and Dalvik heap without changing a pixel |
| 16 | 2026-12-13 | Control centre is an overlay, not a settings screen | the approved design has one screen; a modal keeps the composition intact |

