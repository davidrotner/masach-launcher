# Open tasks

## Blocking

- [ ] **Approve a direction** (recommendation: `cinematic` + 3 amendments, see design book ch. 3). Nothing gets built before this.

## After approval

- [ ] Port the approved language to the 8 matrix screens at full geometry (`screens.html` is the source of truth).
- [ ] Scaffold Android project: Kotlin, minSdk 28, `io.github.davidrotner.masach`, label `מסך`.
- [ ] Decide Compose for TV vs Views after a PSS spike on the Mi Box (budget: <60MB, <1.2s cold).
- [ ] Home intent role + app list query (`LauncherApps` / `queryIntentActivities`) + install/uninstall broadcast receiver.
- [ ] Focus engine: index-based, RTL-aware (LEFT = next), no `nextFocusLeft`.
- [ ] Key handling per design book ch. 5, including the debug "unmapped key" toast to discover vendor keycodes on the actual remote.
- [ ] Config: wallpaper, accent, hidden apps, manual order (DataStore, no Room).
- [ ] Screen states: loading skeleton, empty, error, search overlay with Hebrew keyboard.
- [ ] Measure PSS + cold start on the Mi Box, compare against budget.
- [ ] GitHub release APK + install guide for Mi Box S.

## Design debt (small)

- [ ] `directions/*/states.html` still carry two bidi nits in numeric ranges (`RAM — 8`, `226×426`); cosmetic, fix when touched.
- [ ] Decide whether the design book ships as the public `/docs` page on Netlify or stays repo-only.
