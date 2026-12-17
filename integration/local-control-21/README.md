# Local control 2.1 (D3) + image transfer overlap integration

Independent, lightweight verification for SPEC D3 local field typing / approved
Home screenshots and their overlap with 2.2 private image transfers.

## Scope / what is actually executed

- Real loopback hub (`hub/server.py`, `hub/service.py`, `hub/transfers/**`) on
  ephemeral `127.0.0.1` TLS + temporary SQLite/PKI from the existing
  `integration/remote-hub/harness.py` loopback harness.
- Actual remote JS snapshot (`remote/assets/{api,domain,media,pairing,ui}.js`)
  driven through Node over ephemeral HTTPS; no browser automation.
- Synthetic mTLS TV actor (`LocalActor`) with 2.1/2.2 capabilities, explicit
  state/channel behavior, real mTLS client certificate from real enrollment.
- Synthetic PNG images only (1x1 screenshot fixture and generated 8x6/6x5 PNG
  transfer fixtures); transfer completion uses the real hub worker sandbox
  (`magick`/`bwrap`/`prlimit` already in local dependencies).
- No Gradle/JVM, real devices, ADB, external network, production keys,
  services, commits or delegation. Android is inspected statically for wire
  parity and server-side isolation regressions; no Kotlin compilation is run here.

## Run

```sh
./integration/local-control-21/run.sh
# or
PYTHONDONTWRITEBYTECODE=1 nice -n 5 python3 integration/local-control-21/test_local_control_21.py -v
```

Local requirements: Python 3.11+ with `aiohttp`, `cryptography`, `jsonschema`;
Node 18+; `magick`, `bwrap`, `prlimit` for the real transfer validation worker.

## Asserted (all passing)

| Area | Evidence |
|---|---|
| Capabilities/UI/roles | Hub advertises `localFieldTyping/homeScreenshot/transfers`; actual remote JS `domain`/`ui` render owner-only local tools, escape draft, disable old/unsupported TVs, family/guest have no cards and get `403 forbidden`. |
| Field typing (`field.type`) | Owner `field.type` accepted by real remote `api.typeLocalField`, authenticated WSS envelope (`role=room_owner`, `grantId`), closed params, applied result `field_typed`, text absent from status/audit, params cleared from hub after terminal. Family/guest `403`; stale focus `409 field_not_active`; control/too-long rejected client-side; empty text allowed. |
| Nickname blur | In-flight `field.type` held; TV reports `localField:null`; hub immediately sends `command.cancel` reason `field_blurred`, status becomes `cancelled`, params cleared; old focus refuses `field_not_active`; new focusId accepts a fresh command and applies. |
| Screenshot physical flow | Real remote JS requests screenshot/duplicate receipt; live hub emits schema-valid `screenshot.request`; synthetic TV modal state (`approval_modal`, `kind=screenshot`, `localField:null`); during modal hub rejects screenshot/second nav/field with `409 approval_modal_active`; bad hash/protected/external upload bodies rejected `400`; valid mTLS upload `200 ready` with `Cache-Control: no-store`; other sessions same/other room get generic `404`; owner single content delivery via actual JS validator/domain, second fetch `409 conflict`, status `delivered` without bytes; memory bytes/meta cleared. |
| TTL/cancel/no-store | Short timing config: approval timeout -> `expired/approval_expired` and late upload refused; ready delivery TTL -> `expired/delivery_expired`, content refused and bytes cleared; foreground `external_app` state rejects pending and allows recovery; physical Back -> `rejected/approval_rejected`; WS disconnect after ready -> `cancelled` and bytes cleared. All remote API calls use `cache:'no-store'` and receive `Cache-Control: no-store`. |
| Owner transfer overlap | Owner image uploaded through actual `remote/assets/media.js` (`hashFileIncremental` + `runTransferUpload`) while TV is in screenshot approval modal: hub cancels the pending screenshot (`cancelled/cancelled`, bytes/meta cleared) **before** emitting schema-valid `transfer.ready`; stale upload/content return `409 conflict`; mTLS content fetch `200` (no-store/octet-stream) works only after cancel; TV Home state update is accepted. |
| Nickname focus blur | Held in-flight `field.type` + pending screenshot while nickname focused: cancel frame `command.cancel reason=field_blurred` arrives **before** `transfer.ready`; stale old focus returns `409 field_not_active`; late applied `command.result` is `out_of_order` and does not resurrect the cancelled command/params; screenshot is cancelled and stale upload/content fail `409`. |
| Guest transfer overlap | Guest `createTransfer` through actual remote JS returns `403` with `guest_approval_required`; hub cancels the pending screenshot before sending `transfer.approval_required`; a late screenshot result is `out_of_order` and stale upload/content are `409 conflict`; Android `transfer_guest` modal state is accepted by schema/validator/hub and stored as the device state (`localApproval.kind=transfer_guest`); mTLS physical guest approval still works and identical retry create succeeds `201`, cancel `200`. |
| Android wire parity (static) | Screenshot request parser required fields, upload codec fields, upload response exact keys, transfer ready/approval/approval-response strict field sets and receipt fields, guest approval decision body, capability serialization strings, and null `localField` state emission match contracts/live frames. |

## Fixed in this batch (positive regressions)

1. **`transfer_guest` local approval kind** is now in `contracts/v1/schemas/device.schema.json`, `contracts/v1/policies/constants.json`, contract validator `localApproval.kind` semantic checks, and accepted/stored by the real hub; tests prove the stored device state updates to `transfer_guest` and unknown kinds still fail closed.
2. **Stale screenshot approval vs private transfer arrival** is prevented server-side: the common outgoing dispatch hook cancels pending/undelivered screenshots and clears nickname focus (cancelling in-flight `field.type` with `command.cancel` before the transfer frame) before `transfer.ready` or `transfer.approval_required`. Stale upload/delivery/result are rejected; already `delivered` physical screenshot approval is preserved.
3. **PNG validation** now enforces bounded chunk structure, chunk CRCs, IHDR/method/color checks, required IHDR/IDAT/IEND, exact end after IEND, and rejects trailing/truncated/duplicate/unknown-critical corruption in both `hub/util.py` and `contracts/validate.py` without decoding pixels inside the hub; valid 1x1 synthetic fixtures were corrected to have valid CRCs.

## Remaining scope notes

- `app/**` and `remote/**` were intentionally not edited by this batch (concurrent work). Android-side Home/runtime screenshot-vs-transfer source gaps noted in the prior report (e.g. `AndroidRemoteRuntime.onTransferEvent` / Home modal resolver / Kotlin PNG CRC inspection) are not re-run here; hub-side isolation now blocks the overlapping stale screenshot/field state regardless. Static parity checks cover wire fields, `transfer_guest`, capability strings, and the server hook rather than locking old app bugs.
- No JVM/Kotlin compilation, Android device, PixelCopy/FLAG_SECURE/Keystore/mTLS Compose UI, real browser automation, or production service is run here.

## Limits

- Synthetic PNG fixtures are produced locally for tests; no real screenshots,
  camera images, EXIF/GPS, HEIC/video, large files, or production devices.
- Transfer overlap test uses actual remote `media.js` upload and actual hub
  worker on tiny PNGs; no real TV display/decoder/temp-store/mTLS OkHttp flow
  is executed here (covered separately in `integration/transfers-22` JVM
  harness, not rerun here).
- Timing tests use shortened local `Timing` values (500 ms approval timeout /
  0.5 s delivery TTL) only on ephemeral loopback; contract defaults remain
  30 s / 15 s.
- No real hub service, external network, production data or browser automation.
