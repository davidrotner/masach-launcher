# Strict lint dependency verification evidence (2026-12-17)

This evidence covers the 23 lint-detached-configuration artifacts that previously failed strict Gradle dependency verification for `trial/mirror-receiver`. Only `gradle/verification-metadata.xml` and evidence/handoff docs were changed; no Kotlin/Java/resource code, build scripts, settings, gradle.properties, manifest, WebRTC pin, OkHttp/Okio pins, or root files were changed.

## Method

- Downloaded each artifact directly from the official public repository over HTTPS into a fresh 0700 temporary directory (`/tmp/opencode/trial-lint-verification-dcBAPA`). Requests contained only public Maven coordinates/paths; no project names, private hosts, IPs, keys, or private identifiers were sent.
  - Maven Central: `https://repo1.maven.org/maven2/...`
  - Google Maven: `https://dl.google.com/dl/android/maven2/...`
- Computed SHA-256 on the separately downloaded bytes and corroborated each artifact against the official repository sidecar hashes (`.sha256`/`.sha1`/`.md5` as published). Every artifact matched at least one official sidecar; where sidecars existed, all matched.
- Independently re-downloaded all 23 artifacts from the alternate official endpoints (Maven Central `https://repo.maven.apache.org/maven2/...`; Google Maven `https://maven.google.com/...`) and confirmed identical SHA-256.
- Verified the PGP signatures (`.asc`) of `kotlin-reflect-1.9.20.jar` and `.pom` from Maven Central using the Kotlin Release key (`2FBA 29D0 8D2E 25EE 84C1 32C3 0729 A0AF F899 9A87`, subkey `6F53 8074 CCEB F35F 28AF 9B06 6A09 75F8 B112 7B83`) fetched from keys.openpgp.org; both were good signatures. Maven Central does not publish `.sha256`/`.sha1` sidecars for these two files.
- Did not use local Gradle cache or generated/auto-approved metadata as a checksum source. Local cache was only consumed later by the strict offline build after the independently verified SHA-256 values were pinned.
- No blanket trust, trust-all, verification bypass, `--dependency-verification=lenient`, or `--write-verification-metadata` was used. Existing metadata configuration (`verify-metadata=true`, `verify-signatures=false`) and all pre-existing component pins (including `io.github.webrtc-sdk:android:150.7871.10`, `com.squareup.okhttp3:okhttp:4.12.1`, and `com.squareup.okio:okio-jvm:3.6.0`) remain unchanged.

## Pinned artifacts (23)

| Component | Artifact | Bytes | SHA-256 | Corroboration |
|---|---|---:|---|---|
| `commons-codec:commons-codec:1.10` | `commons-codec-1.10.jar` | 284184 | `4241dfa94e711d435f29a4604a3e2de5c4aa3c165e23bd066be6fc1fc4309569` | Maven Central SHA-1 + MD5 sidecars; alternate host match |
| `org.codehaus.groovy:groovy:3.0.17` | `groovy-3.0.17.jar` | 8038657 | `9ed2a565a8592a9f63f410afed892d0ca6bec1ff96277ce4cc7f3e2e366e794f` | Maven Central SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `org.codehaus.groovy:groovy:3.0.17` | `groovy-3.0.17.pom` | 23680 | `207afde880172806c0a3b20f122d9679f175f22d15b05e87f589f7255dd38362` | Maven Central SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `org.apache.httpcomponents:httpclient:4.5.6` | `httpclient-4.5.6.jar` | 767140 | `c03f813195e7a80e3608d0ddd8da80b21696a4c92a6a2298865bf149071551c7` | Maven Central SHA-1 + MD5 sidecars; alternate host match |
| `org.apache.httpcomponents:httpclient:4.5.6` | `httpclient-4.5.6.pom` | 6639 | `7efc1241e73e7fbb268bfd33242d11ebd3ca07061d7d85f2962dc32a0f0b8855` | Maven Central SHA-1 + MD5 sidecars; alternate host match |
| `org.jetbrains.kotlin:kotlin-reflect:1.9.20` | `kotlin-reflect-1.9.20.jar` | 3222056 | `49b66f9a89d50fd2954c2e8aeac80e4f488b0a09322a25efad6261576713dc0f` | Maven Central MD5 sidecar; PGP good signature; alternate host match |
| `org.jetbrains.kotlin:kotlin-reflect:1.9.20` | `kotlin-reflect-1.9.20.pom` | 1376 | `942b5e8602d317ec13652f1c0222052bb90817f28cf6fe9d47112f09b3e8e67d` | Maven Central MD5 sidecar; PGP good signature; alternate host match |
| `com.android.tools.external.com-intellij:intellij-core:31.6.1` | `intellij-core-31.6.1.jar` | 33182139 | `4805b8e2ef4ba140b7b3d77ea619a752ff112bbd88a01a59219e04c01f76365d` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools.external.com-intellij:intellij-core:31.6.1` | `intellij-core-31.6.1.pom` | 1147 | `28eb2db2a90cf4ccda8f94bb6fe3ee511ccef4e5ba58d4c1517ef90705cee01a` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools.external.com-intellij:kotlin-compiler:31.6.1` | `kotlin-compiler-31.6.1.jar` | 55863916 | `e9b4614ceddf7bad65fd547e9136f870379cf0e23be45616ca7bdebadb7702e4` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools.external.com-intellij:kotlin-compiler:31.6.1` | `kotlin-compiler-31.6.1.pom` | 919 | `a5a73457a902a7163fed09cf1ef6bfdffc23d0fbc6082dbce6c1b8e005feb71d` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools.lint:lint:31.6.1` | `lint-31.6.1.jar` | 676583 | `9b5a4f5c1c40753739f72500394d296f1142e58bd3406bd0c698ccb4b165b4b6` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools.lint:lint:31.6.1` | `lint-31.6.1.pom` | 4187 | `d2d7204a23f8737ac96f3e90d013dee633a561245a5a33df63e5a74cf1728f37` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools.lint:lint-api:31.6.1` | `lint-api-31.6.1.jar` | 1394487 | `19d0976922d5685cbdf2a8497f323823004c85d97f23807b86388e2816259083` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools.lint:lint-api:31.6.1` | `lint-api-31.6.1.pom` | 4060 | `1e13b5bf2415f3621c03d2ffd1348c4efcd7c44f17d210bd14857c627ffc62a2` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools.lint:lint-checks:31.6.1` | `lint-checks-31.6.1.jar` | 6043665 | `a173f51fb5e4f3234c0b84941b0482cd597b07a7a22e921308039c8d0cf8c69d` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools.lint:lint-checks:31.6.1` | `lint-checks-31.6.1.pom` | 3716 | `c4f48c12021433b12581c2c93db64aa8e7be8267b4c0fe4cd18340fe4d1cec53` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools.lint:lint-gradle:31.6.1` | `lint-gradle-31.6.1.jar` | 67064 | `ec188c62447a6c7cd781072577b04470d7a8c321de926a95f5c7f92342060fbe` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools.lint:lint-gradle:31.6.1` | `lint-gradle-31.6.1.pom` | 2276 | `d0e43e7096841a7bf9d0f0d8017446408317ab2cb8b7d8467bc207c2b6b466a4` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools:play-sdk-proto:31.6.1` | `play-sdk-proto-31.6.1.jar` | 144649 | `2a0ff337c71b9bfb2a8d8d4fcdf63096b0b25203f764d6143fa2c24957abba7e` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools:play-sdk-proto:31.6.1` | `play-sdk-proto-31.6.1.pom` | 1128 | `a81825cb47c6fdcfedcb8fd88cf8919b10b7a6b1f9e90369ead3ddaae345b4c5` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools.external.org-jetbrains:uast:31.6.1` | `uast-31.6.1.jar` | 2006556 | `f85e9b1673cc78353c21592407f02448dc7178b127eef2d8e1afa0addea161fb` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |
| `com.android.tools.external.org-jetbrains:uast:31.6.1` | `uast-31.6.1.pom` | 895 | `f24bd6a33c1f4e876b70ddc25ba066cc4c96c2df389e2094f50c223df2fb192e` | Google Maven SHA-256 + SHA-1 + MD5 sidecars; alternate host match |

`commons-codec:commons-codec:1.10` already had its `.pom` pinned; only the missing `.jar` artifact was added to that component. All other listed components were added in normalized XML order. Machine check confirmed all 23 added/updated artifact SHA-256 values match the independently downloaded artifacts and the XML remains well-formed.

## Strict isolated build

- Snapshot: `/tmp/opencode/masach-trial-lint-verify-0YBkdv` (0700), fresh allowlisted copy only (46 files: root wrapper + root gradle.properties, trial build/settings/properties/verification metadata/src/tests, and only the two included shared `app/.../remote/{mirroring,pairing}` `.kt` source directories). No `.git`, `local.properties`, `keystore.properties`, keys, private configs, or prior build caches; all 46 files SHA-256 matched the repo at copy time.
- Synthetic opt-in build properties: `-PmasachTrialHost=trial-host.example.test -PmasachTrialLanIp=192.168.1.50` (synthetic test-only values; no real host/IP).
- Command, serialized and resource-bounded:
  - `flock /tmp/masach-night-gradle.lock nice -n 5 ./gradlew -p trial/mirror-receiver --offline --no-daemon --max-workers=1 --console=plain -PmasachTrialHost=trial-host.example.test -PmasachTrialLanIp=192.168.1.50 testDebugUnitTest assembleDebug lintDebug`
  - `JAVA_HOME=/tmp/opencode/jdk21/usr/lib/jvm/java-21-openjdk-amd64`
  - `ANDROID_HOME=/home/david/Android/Sdk`, `ANDROID_SDK_ROOT=/home/david/Android/Sdk`
  - `JAVA_TOOL_OPTIONS=-XX:ActiveProcessorCount=2`
- Result: `BUILD SUCCESSFUL in 1m 34s`, `53 actionable tasks: 53 executed`, exit 0, strict dependency verification passed on `:lintAnalyzeDebug` with no lenient/bypass flag and no verification failure in the log (`/tmp/opencode/masach-trial-lint-verify-0YBkdv.strict-build.log`).
- `testDebugUnitTest`: 26 tests, 0 failures, 0 errors, 0 skipped (`SignalingPolicyTest` 6, `TrialBootstrapTest` 6, `TrialClientAndGuardTest` 8, `TrialLanRouteTest` 6).
- `assembleDebug`: built debug APK in the snapshot (`mirror-receiver-trial-debug.apk`, 23,877,153 bytes, SHA-256 `6aaffb3792489e4be32f1018f5cef4f876425c2363f08cdb62e3e9fa40643ab7`). Gradle still warns it cannot strip `libjingle_peerconnection_so.so` and packages it as-is.
- `lintDebug`: 0 errors, 39 warnings (35 `SetTextI18n`; 1 each `ChromeOsAbiSupport`, `DataExtractionRules`, `DiscouragedApi`, `VectorRaster`).
- Generated `BuildConfig` in the snapshot confirmed synthetic opt-in mapping only: `MASACH_TRIAL_HOST="trial-host.example.test"`, `MASACH_TRIAL_LAN_IP="192.168.1.50"`, `MASACH_TRIAL_LAN_PORT=8454`, `MASACH_TRIAL_LAN_ROUTE_ENABLED=true`, `APPLICATION_ID="io.github.davidrotner.masach.trial"`, `DEBUG=true`.
- Preserved outputs: existing private APK `/home/david/.local/share/masach/trials/1216-trial30-receiver-apk-01-YMgm8U/mirror-receiver-trial-debug.apk` unchanged (`sha256sum -c` OK, SHA-256 `aced1d4b706331296e9447123457f1b7bbcdf9a07f9ff8e9e39e33050983f6d6`); existing repo build output `trial/mirror-receiver/build/outputs/apk/debug/mirror-receiver-trial-debug.apk` unchanged (`sha256sum -c` OK, SHA-256 `cf1a432d3bde2074e3c7306c3806e4d7125264b4971cc40c2cbc43b2a63e2e92`).

## Limits

- Verification covers these 23 detached lint artifacts only; no broad trust rule or signature verification policy change was added.
- No device/emulator, live hub/TLS/mTLS, browser, service, credential, production signing, commit, or delegation action was performed; build was offline in the isolated snapshot.
- The remaining runtime/device limitations documented in `trial/mirror-receiver/README.md` and prior handoffs are unchanged.
