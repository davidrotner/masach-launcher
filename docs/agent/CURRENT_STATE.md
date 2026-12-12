# Current state

**Updated:** 2026-12-12

## Done

- Repo created, name chosen: **Masach**, package `io.github.davidrotner.masach`.
- Brief, license, README.
- First visual pass: 3 HTML mockups (A quiet single row, B cinematic shelf, C category collections) in the original scratch folder.
- Decision: no "Continue watching" row. User explicitly does not want it.

## In progress

- Design book: brand language derived from the last two Stremio addons, 3 directions, full button/state mapping, component inventory.

## Not started

- Android project skeleton (Gradle, Compose for TV), Home intent handling, app list query, focus engine, RTL layout.
- Config file format (wallpaper, accent, hidden apps, order).
- Release pipeline and install guide.

## Open questions

- Compose for TV (needs androidx.tv, works on SDK 28) vs classic Views + RecyclerView. Decide after memory spikes are measured.
- Wallpaper source: local file only, or also solid color / generated gradient.
- Whether categories are v1 or v1.1.
