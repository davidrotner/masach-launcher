# Masach — Project brief

**Name:** Masach (מסך) · repo `masach-launcher`
**One line:** a quiet, fast, ad-free home screen for Android TV, Hebrew/RTL first.
**License:** MIT · **Owner:** David Rotner

## Goal

Replace the stock Android TV launcher on a Xiaomi Mi Box S (Android 9, 2GB RAM, 1080p) with a launcher we design and write ourselves:

- one screen: clock, apps, optional categories
- no ads, no sponsored rows, no recommendations, **no "Continue watching"**
- D-pad-first navigation, focus always visible
- RTL Hebrew by default
- lightweight: no web views, no background service, no Play Services requirement for the core screen
- fully customizable by config: wallpaper, accent color, hidden apps, order, categories

## Non-goals

- content discovery, recommendations, watch-next
- app store, downloads, media player
- multi-user profiles in v1

## Target

| Item | Value |
|---|---|
| Device | MIBOX4 / Mi Box S, Amlogic S905X |
| OS | Android 9 (SDK 28), firmware PI.3933 |
| Screen | 1920x1080 @ 320dpi, 60Hz |
| Memory budget | < 60MB PSS for the launcher process |
| Cold start | < 1.2s to first frame on the Mi Box |

## Constraints from the device

- `adb` over network is available (port 5555), but do not touch the device during design work.
- Some Xiaomi firmware re-enables PatchWall via the update service; the launcher must not depend on Xiaomi packages being present or enabled.
- Accessibility service is the only way to hold the Home key on this firmware without disabling the stock launcher.

## References

- Visual language: local brand reference files `brand-book.html`, `brand-sketches-v2.html`, `brand-sketches-v3.html` (outside this repo)
- Second reference: local `scrapis-tv` landing-page project (outside this repo)
- Mockups from the first design pass: local scratch `mockups/` directory (outside this repo; not tracked)
