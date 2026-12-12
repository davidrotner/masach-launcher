# Masach

A quiet, fast home screen for Android TV, built from scratch for the boxes people actually own.

Most Android TV launchers are ad surfaces with an app grid bolted on. Masach is the opposite: one screen, your apps, a clock, and nothing that moves unless you move it. It is designed RTL-first for Hebrew, but works for any locale.

> **סטטוס:** בשלב עיצוב. הקוד ייכתב אחרי אישור שפת העיצוב. אין עדיין APK.

## Why

- **Runs on weak hardware.** Target: Xiaomi Mi Box S / Mi Box 4 (Amlogic S905X, 2GB RAM, Android 9 / SDK 28). UI budget under ~40MB RAM, no background services, no web views.
- **No ads, no sponsored rows, no recommendations.** Ever.
- **No "Continue watching" row.** State lives in the apps, not in the launcher.
- **Honest about the remote.** Everything is reachable with D-pad and Back. Focus is always visible.
- **Hebrew first.** RTL is the default layout, not a translation pass.

## Design

The visual language follows the two most recent Stremio addons we shipped (ScrapisTV and FreeKtuviot): near-black surfaces, one saturated accent, bold Hebrew display type, generous spacing, no gradients-for-the-sake-of-it.

The full design book, three visual directions, and the complete button/state mapping live in [`docs/design/`](docs/design/).

## Roadmap

| Phase | What | Status |
|---|---|---|
| 0 | Design book: 3 directions, component inventory, button mapping | in progress |
| 1 | Launcher skeleton: Home intent, app list, focus engine, RTL | planned |
| 2 | Customization: wallpaper, categories, hidden apps, accent color | planned |
| 3 | Release APK + GitHub releases, install guide for Mi Box | planned |

## Target devices

| Device | OS | RAM | Status |
|---|---|---|---|
| Xiaomi Mi Box S / Mi Box 4 (MIBOX4) | Android 9 | 2GB | primary target |
| Android TV 9+ boxes, NVIDIA Shield | Android 9-14 | any | expected to work |
| Google TV (Chromecast, Sony, TCL) | Android 11+ | any | untested |

## Build

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

> Note: on some Xiaomi firmware, USB debugging cuts power to the USB port. Turn debugging off when done.

## License

MIT. See [LICENSE](LICENSE).
