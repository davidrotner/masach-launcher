# מסך (Masach)

A quiet home screen for Android TV. One photograph, your apps, the time. No ads, no recommendations, no "continue watching" row. Hebrew/RTL first, built for the boxes people actually own.

**מסך** is the screen you land on. That is all it tries to be.

| | |
|---|---|
| Package | `io.github.davidrotner.masach` |
| Min SDK | 28 (Android 9) |
| Target | Xiaomi Mi Box S, 2GB RAM, 1080p |
| License | MIT |

## What it does

- Full-bleed wallpaper that cross-fades between five scenes, with a slow drift and a soft parallax.
- A frosted dock with up to eight launchable apps.
- Clock and Hebrew-calendar date.
- D-pad first: left/right moves, up/down switches between the carousel and the dock, OK selects, Back restores the saved wallpaper.
- The carousel chooses wallpapers. It is not a content row.

## Build

```bash
./gradlew :app:assembleRelease
```

The APK lands in `app/build/outputs/apk/release/app-release.apk`.

Release builds are signed locally if `keystore.properties` exists (gitignored). Without it the APK is unsigned, which is fine for CI.

Debug build:

```bash
./gradlew :app:assembleDebug
```

## Install on the Mi Box

```bash
adb connect <box-ip>:5555
adb install -r app/build/outputs/apk/release/app-release.apk
```

Then press Home and pick **מסך**. To make it the default launcher, choose "always" when Android asks.

> On some Xiaomi firmware, USB debugging cuts power to the USB port. Turn debugging off when done.

## Design

The approved visual language lives in [`docs/design/round2/`](docs/design/round2/): the reference render, the interactive prototype, the token sheet, and [`IMPLEMENTATION.md`](docs/design/round2/IMPLEMENTATION.md) which maps every value from the reference to the code.

Earlier exploration (three rejected directions, the full design book) is in [`docs/design/`](docs/design/).

## Performance budget

| Metric | Budget | Status |
|---|---|---|
| PSS | < 40MB | not measured on device |
| First frame (cold) | < 1.2s | not measured on device |
| Dropped frames | 0 in 5 min | not measured on device |
| Bitmaps held | < 10MB | 9.5MB by construction |
| APK | — | 2.1MB (release, R8) |

The measurement commands are in `docs/design/round2/IMPLEMENTATION.md` §5.

## Structure

```
app/src/main/java/io/github/davidrotner/masach/
  MainActivity.kt        Home intent, fullscreen
  ui/                    HomeScreen, WallpaperStage, Rail, Dock, Chrome, Tokens
  data/                  ImageStore, AppsRepository, Settings, Wallpapers
  util/                  HebrewDate, Glyphs
app/src/main/assets/wallpapers/
```

## License

MIT. See [LICENSE](LICENSE).
