# Masach 2.0: release acceptance

Baseline: signed public TV release 1.2.2 (code 5). Milestone 2.0 is not a release. Browser checks below were run on the milestone branch. The browser suite covers the QR route, explicit Connect, session handling, command receipts and switching rooms against a synthetic hub. It does not establish successful pairing or routing on the household devices.

## Integration pass (2026-12-18)

All nine remote-to-hub integration cases passed using the real web client, isolated HTTPS/WebSocket hub, simulated TV connections and the compiled Android command parser and gate. This includes same-session access to both rooms, correct command routing, clearing state on room switch, and preserving the unaffected room after revocation. No household devices or active service were exercised.

## Device pass (with the owner, on the approved home network)

1. Open the TV's phone-connection screen. Scan its QR in the iPhone camera and open Safari. Confirm the connection indicator only changes after tapping Connect. Confirm the code is not shown in the Safari address bar. Use the shipped approval behavior; do not bypass it.
2. Connect the second room without losing the first room's access. Select one room, then send one harmless direction command. Confirm only that TV responds, and repeat with the other room.
3. Close and reopen Safari; confirm both rooms still appear. If the selected TV is offline, confirm that the phone reports it unavailable rather than implying a command succeeded, without disturbing control of the other room.

4. **In-app navigation is required, not optional.** On each TV, with the owner opting into Masach's app-navigation service in Android TV settings, open a representative third-party app and verify D-pad movement, OK and Back from iPhone without returning to Masach Home. Repeat in a second app and verify the inactive room does not react. Test Android 14 and Android 9 separately: the former can send Android's D-pad actions; the latter currently falls back to accessible focus and click, which may not cover every app. A Home-only pass does not close this gate. Protected system and local approval screens remain local.

Household check on 2026-12-18, signed private 1.2.2 code 5 on both TVs. Mobile Chrome emulation on the NUC used real TV QR codes. Both owner grants survived tab recreation and a hub restart. Switching rooms left the other TV unaffected. System settings blocked remote commands on both. QA logged out and temporary access was removed. Real iOS Safari persistence remains unverified.

- Android 14 living room upgraded from 1.2.1 with hub connectivity preserved. Stremio arrows and Back worked in a paused player. YouTube welcome navigation worked.
- Android 9 bedroom required the private LAN route. Stremio arrows and Back worked after clock correction. Select had no confirmed visible result. YouTube profile selection did not respond to arrows. Its accessibility tree exposed no matching profile controls.

Record TV model, app version, iOS version, result and exact visible error message if any. Do not save pairing codes or private addresses. On-device signed update install and preservation of TV settings are separate acceptance checks. Screen mirroring is excluded from this 2.0 gate.

## Follow-up, 2026-12-18

Living room only. Replaced private 1.2.2 with a locally signed build of the same version and code with the clock fix and no embedded LAN route. Confirmed device APK digest, server reconnect with same device identity and profile revision, unchanged profile data digest, visible wallpaper and app order, Home default and accessibility registration. This does not test a version bump or the published binary. Bedroom offline despite directed wake attempts.

YouTube on Android 14 exposed the same 3×3 virtual grid as Android 9. ACTION_FOCUS on the lower middle node returned true without moving the selection. ACTION_ACCESSIBILITY_FOCUS returned false. Do not count virtual focus as navigation. Temporary instrumentation removed. Next evaluate paired Android TV Remote Service on the bedroom device. No real Safari device available.

## Bedroom follow-up, 2026-12-19

Mi Box returned online. Updated in place from private 1.2.2 to the same signed build without a built-in route as the living room. Verified the installed APK digest, same hub device identity, active Home, unchanged profile digest and revision, launcher default, accessibility registration, wallpaper and app order. Selection reset to the first app. No version increment tested. Google TV Remote Service is installed. Pairing requires owner consent.

Owner approved pairing the NUC to the bedroom Google TV Remote Service. Mobile Chrome emulation through the live hub launched YouTube, moved the profile highlight left, right and down, opened the gear menu with Select, closed it with Back and moved up. No account changes. Returned to Home. Temporary peer removed and both QA grants revoked. Existing personal session preserved. This is a private hub feature, not in the public APK.
