# Mirroring 3.0 native ARM32 smoke diagnostic

Small, isolated, test-only Android diagnostic under `integration/mirroring-30/native-smoke/**`.
It is not part of `:app`, `trial/mirror-receiver`, or any production build, and it does not
edit them. It uses the same pinned Maven Central WebRTC AAR as the trial receiver:

- dependency: `io.github.webrtc-sdk:android:150.7871.10`
- AAR SHA-256: `a7fce0bd117e52e7dcf5f89a8a706ff4b7c03fb54f496fb404a03f87b215e343`
- `gradle/verification-metadata.xml`: exact read-only copy of
  `trial/mirror-receiver/gradle/verification-metadata.xml`
  (SHA-256 `663f62c4c4d1f6283f660568141b13dc3615c865579782632608a203fba9c52c`)

## What it exercises

On a 32-bit ARM (`armeabi-v7a`) process only:

1. `PeerConnectionFactory.initialize(...)` and native library load proof
   (`/proc/self/maps` for `libjingle_peerconnection_so.so`, plus a non-zero native
   `PeerConnectionFactory` pointer).
2. `EglBase.create()` pbuffer surface, `makeCurrent()`, and GL vendor/renderer/version query.
3. `PeerConnectionFactory` creation using `DefaultVideoEncoderFactory(eglContext, true, true)`
   and `DefaultVideoDecoderFactory(eglContext)`.
4. One local synthetic I420 frame (deterministic block pattern, 320x240) through the
   Java-visible hardware MediaCodec encoder/decoder wrappers
   (`HardwareVideoEncoderFactory` / `HardwareVideoDecoderFactory`, with
   `PlatformSoftwareVideoDecoderFactory` as decode fallback). The encoded frame is decoded
   locally and the decoded I420 luma range/sum is recorded.

It creates no `PeerConnection`, ICE candidate, network socket, data channel, media track,
audio source/playout, camera/mic capture, screen capture, or UI screenshot. The manifest
requests no permissions, has no `HOME` category, and has no services, receivers, or providers.
The diagnostic package is `io.github.davidrotner.masach.diag.nativesmoke`
(debug-only build, known Android debug certificate; no production signing config or keys).
It is a synthetic codec/native smoke, not actual mirroring or a real capture/network test.

## Build (offline, isolated, debug only)

Run only when no other Gradle build is active:

```sh
rtk nice -n 5 env \
  JAVA_HOME=/tmp/opencode/jdk21/usr/lib/jvm/java-21-openjdk-amd64 \
  ANDROID_HOME=/home/david/Android/Sdk \
  ANDROID_SDK_ROOT=/home/david/Android/Sdk \
  JAVA_TOOL_OPTIONS=-XX:ActiveProcessorCount=2 \
  ./gradlew -p integration/mirroring-30/native-smoke \
  --offline --no-daemon --max-workers=1 assembleDebug
```

APK output: `integration/mirroring-30/native-smoke/build/outputs/apk/debug/mirroring-native-smoke-diag-debug.apk`.

## Runtime output

Activity: `io.github.davidrotner.masach.diag.nativesmoke/.NativeSmokeActivity`
(exported for explicit shell launch only; no launcher intent filter).

Results are flushed line-by-line to logcat tag `NativeSmokeDiag` and to private app file
`files/native-smoke-result.txt` (readable via `run-as` on a debug build). The final lines are
`SUITE_OK=<true|false>` and `STATUS=DONE`.

## Device run status (2026-12-16, living-room LEAP-S1 only)

Completed as `1216-NATIVE-ARM32-SMOKE-01` using a per-call guard locked to
`192.168.1.50:5555` and explicit `-s` on every adb call; no device enumeration or other
device access. APK verified locally and on-device: 7,421,391 bytes, SHA-256
`c6904cae0e2e0e3eab2fb43f57f520ac0a131aad18c2096b42f0160bcc8db2d9`, debug cert
`c1094f34...405a`, package `io.github.davidrotner.masach.diag.nativesmoke`, version
`0.1.0-diag` code 1, debuggable, `minSdk 28`, `targetSdk 34`, only `armeabi-v7a`, no
permissions, no HOME/launcher intent, no services/receivers/providers, `allowBackup=false`,
`usesCleartextTraffic=false`. Only packaged native library:
`lib/armeabi-v7a/libjingle_peerconnection_so.so` (6,825,452 bytes, SHA-256
`900ae2fc...efc4`, equal to the pinned AAR `a7fce0bd...e343` library).

On LEAP-S1 (`LAS`), SDK 34, device selected `armeabi-v7a` and native WebRTC logged
`NativeLibrary: Loading native library: jingle_peerconnection_so`. The run recorded:

- `EglBase.create()` = `EglBase14Impl`, 1x1 pbuffer surface active, GL vendor `ARM`,
  renderer `Mali-G31`, OpenGL ES `3.2 v1.r47p0-...`, EGL released OK.
- `PeerConnectionFactory.initialize(...)` succeeded; a `PeerConnectionFactory` created with
  `DefaultVideoEncoderFactory(eglContext, true, true)` and
  `DefaultVideoDecoderFactory(eglContext)` returned non-zero native/owned pointers and was
  disposed OK. Default factories reported VP8, VP9, H264 baseline, AV1 and H265 codecs (per
  factory as recorded in the local run result).
- Local synthetic I420 frame (320x240 deterministic block pattern, input Y sum 11,116,800)
  encoded by hardware `c2.amlogic.avc.encoder` (H264 constrained baseline) to 2,715 bytes
  (key frame, 232 distinct byte values) and decoded locally by hardware
  `c2.amlogic.avc.decoder` to I420 320x240 (Y sum 11,111,288, range 45..230, sample0 198,
  decode callback 119 ms). Encoder/decoder released OK; `SUITE_OK=true`, `STATUS=DONE`.

Caveats/limits: `/proc/self/maps` search for the literal `libjingle_peerconnection_so.so`
name returned 0 before/after init/factory and the external `run-as` maps grep was empty
(consistent with `extractNativeLibs=false` and nativeloader's APK library path
`base.apk!/lib/armeabi-v7a`). Native loading is therefore evidenced by WebRTC's own
`NativeLibrary: Loading native library: jingle_peerconnection_so` log line, non-zero native
factory pointers and successful native JNI/codec callbacks rather than a filename in maps. Only the H264 hardware
encode/decode path was exercised; VP8/VP9/AV1/H265, software codecs, EGL texture/Surface
rendering, `VideoTrack`/sink, and trial's exact decoder-only `PeerConnectionFactory` builder
configuration were not exercised. No `PeerConnection`, SDP/ICE, network peers/sockets,
capture, camera/mic/audio, credentials, pairing, settings, permissions, services or UI
screenshots were used. Synthetic codec smoke is not actual mirroring, real capture, or hub
integration.

Temporary diagnostic package was uninstalled; final state restored to `Asleep` with focus
null, production `io.github.davidrotner.masach` 1.0 default HOME resolver unchanged,
timeout 900000 unchanged, boot ID unchanged, no active playback, no diagnostic package.
Operational evidence/guard logs are local under
`/tmp/opencode/native-arm32-smoke-20261216/` (not in the repo).
