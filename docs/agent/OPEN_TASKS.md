# Open tasks

## Now

- [ ] Measure the same numbers on the Mi Box: PSS, idle frames, cold start.
- [ ] Check that MENU exists on the actual remote; if not, expose the panel another way.
- [ ] Verify `killBackgroundProcesses` frees anything on Android 9 with the real app set.

- [ ] Install the release APK on the Mi Box and verify the screen against `docs/design/round2/home.jpg`.
- [ ] Measure PSS and cold start (`dumpsys meminfo`, logcat `Displayed`); budget <40MB and <1.2s.
- [ ] Measure frames with `dumpsys gfxinfo` during five minutes of D-pad navigation.
- [ ] Confirm the Hebrew date renders with Hebrew numerals (ICU on Android 9).

## If the device shows problems

- [ ] Jank: remove the five card shadows, keep the focus glow. Then reduce the drift to a static scale.
- [ ] Memory: decode wallpapers at 1024x576 instead of 1280x720 (2.4MB per bitmap).
- [ ] Date: if ICU falls back, format the Hebrew date manually from `HebrewCalendar` fields.

## Product decisions still open

- [ ] More than eight launchable apps: second dock row / long-press drawer / not supported.
- [ ] Wallpaper quality: replace the 1280x720 masters with higher-resolution originals when available.
- [ ] Default-launcher onboarding: how we ask the user to pick "always".
- [ ] Release pipeline: GitHub release with the signed APK and an install guide.

## Hygiene

- [ ] Keystore: the local `masach-upload.jks` is fine for sideloading; a proper release key is needed before publishing.
- [ ] The old design book still documents the rejected directions; add one line at the top pointing to `round2/`.
