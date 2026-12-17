# מסך | מקלט שיקוף 3.0: בחירת תלות WebRTC לאנדרואיד

**עודכן:** 16.12.2026 · **מקור דרישות:** [SPEC §8–§10](SPEC.md#mirror) ו־[MIRRORING-TRIAL](MIRRORING-TRIAL.md) · **מצב:** מחקר ואימות ארכיונים בלבד, טרם הוטמע

**סטטוס:** נבדקו מטא־נתונים רשמיים ב־Maven Central, קובצי AAR זמניים וקבצי המקור הציבוריים ב־GitHub. לא הופעלו Gradle, build, הרצת קוד מהארכיונים, התקנה במערכת או התקנה במכשיר, לא הופנו מכשירים, לא נשמרו סודות, לא בוצעו commits או האצלה, ושום חומר מקומי או פרטי לא נשלח. כל ההורדות הזמניות מ־`repo1.maven.org` נמחקו לאחר הבדיקה. המסמך קובע **המלצה לתלות ולמבנה ניסוי**, לא אישור תמיכה בפועל ב־ABI, בקודק, בביצועים או בעמידה ב־S1/S2/QA10.

## 1. תנאי הניסוי שחייבים להישמר

| דרישה | פירוש מעשי לבחירת התלות |
|---|---|
| **מכשירים ו־ABI** | minSdk 28, targetSdk 34, compileSdk 34. LEAP-S1 הוא API 34 ו־**armeabi-v7a חובה**. ABI של MIBOX4 (API 28) עדיין לא מתועד בראיות הפרויקט; אין להניח אותו. התלות חייבת לספק ספרייה ילידית אמיתית ל־armeabi-v7a, לא רק arm64-v8a. |
| **Home לא נפגע** | שום תלות WebRTC, טעינת ספרייה ילידית או אתחול מפענח לא נכנסים ל־`:app`, ל־Home או לעליית האפליקציה הרגילה. הניסוי נשאר מודול/אפליקציית ניסוי אופציונלית ונפרדת. |
| **רשת ביתית בלבד** | מדיה ישירה בין Safari לבין הטלוויזיה ברשת הביתית, מוצפנת ב־WebRTC (DTLS-SRTP), בלי STUN/TURN ציבורי, בלי ממסר חיצוני ובלי העברת תוכן ל־hub או לשרת חוץ. |
| **בלי לכידה או הרשאות רגישות** | המקלט לא לוכד מסך, לא מבקש מיקרופון או מצלמה, לא מקליט ולא מפעיל שירות הקלטת מסך. ב־manifest של מודול הניסוי נדרשים לכל היותר `INTERNET` ו־`ACCESS_NETWORK_STATE`. |
| **עצירה עצמאית** | מקלט Android חייב להמשיך לאכוף 1 שנייה בין בדיקות ו־5 שניות בלי אישור דרך `AndroidMirroringReceiver` גם כשמדיה ישירה ממשיכה לזרום או כשה־hub נעלם. אין חידוש אוטומטי. |

## 2. שיטת הבדיקה וראיות

1. מטא־נתונים, POM, קובצי AAR וקבצי checksum (`sha256`/`sha1`) הורדו רק מ־`https://repo1.maven.org/maven2/`. אופציונלית נבדקו עמודי GitHub הציבוריים של הפרויקטים.
2. לכל מועמד נבדקו: גודל AAR, checksum מול קובץ ה־checksum הרשמי, תוכן ה־ZIP, `AndroidManifest.xml`, `classes.jar` או jars פנימיים, גרסאות class file, רשימת `jni/` וספריות `.so`, סוג ELF, `NEEDED` וחתימת license ב־POM ובמאגר.
3. לא הורצו קובצי AAR, `.so` או קוד Java מהתלויות. `unzip`, `sha256sum`, `sha1sum`, `readelf`, `strings` ו־`javap` שימשו לבדיקת תוכן בלבד. `javap` קרא bytecode ולא הפעיל אותו.
4. אומדני גודל APK מחושבים ישירות מהארכיונים (גודל `.so` גולמי ודחיסת zlib ברמה 9 כאומדן ל־deflate) ולא מבניית APK אמיתית, כי Gradle לא הורצה במשימה זו.

### 2.1 טבלת checksums מאומתת

| קובץ | גודל (bytes) | SHA-256 | SHA-1 | אימות |
|---|---:|---|---|---|
| `io.github.webrtc-sdk:android:150.7871.10` | 49,295,056 | `a7fce0bd117e52e7dcf5f89a8a706ff4b7c03fb54f496fb404a03f87b215e343` | `5c6086a978c28295ddd20dd307c73d8b71fed4ce` | תואם ל־`.sha256` ול־`.sha1` ב־Maven Central |
| `io.github.webrtc-sdk:android-prefixed-stripped:150.7871.10` | 14,340,236 | `9032a662101426b384b2a24c4badb2a6706cf53486591c6de00e0e2f033d21a6` | לא נשמר לטבלה | תואם ל־`.sha256` ב־Maven Central |
| `org.jitsi:webrtc:155.0.1` | 23,408,577 | `b686b7674fd7285ddda369e155ca9663b9787f2b2f470b76691980782e13cd26` | `b895a19a249cf6401f4dd0aa403eb1df797be118` | תואם ל־`.sha256` ול־`.sha1` |
| `com.pexip.webrtc:webrtc:146.0.0` | 33,805,523 | `79c5a3f20d78dab5e17245b59c986866dad19b7f2d4c4b8ff613ec1cc55f1402` | `ab3a7c8f5dcac734b3347a7d4ed56a9f44d42ddf` | תואם ל־`.sha256` ול־`.sha1` |
| `io.livekit:livekit-android:2.32.0` | 3,109,932 | `716cc74675800ed288a12a52e456c0773e8676a4c44cb56bd2aef29ccc178a76` | לא נשמר לטבלה | תואם ל־`.sha256` ול־`.module` |
| `io.livekit:livekit-ffi-android:0.13.2` | 3,345,556 | `609596d670d175819bdcdb4874f3281885f39b1512765399f142e68026a5b0fb` | לא נשמר לטבלה | תואם ל־`.sha256` |
| `live.100ms:webrtc:m111-hms-1.94.5` | 10,137,783 | אין קובץ `.sha256` רשמי | `77aa30125b1dc5ab41c54b7107f47bf0c5b1777e` | SHA-1 ו־MD5 תואמים; אין SHA-256 ב־Maven Central |

## 3. המועמדים שנבדקו

### 3.1 מומלץ: `io.github.webrtc-sdk:android:150.7871.10`

- **מקור רשמי:** Maven Central, artifact אחרון במטא־נתונים `150.7871.10` (עודכן 08.12.2026). המאגר הציבורי: <https://github.com/webrtc-sdk/android>, release tag `v150.7871.10` (פורסם 08.12.2026), commit מקור WebRTC לפי `CHANGES.md`: `45da21b2e48019b9b7c4ef158e73aad7cfb7793e` (WebRTC M150.7871.10).
  - POM: <https://repo1.maven.org/maven2/io/github/webrtc-sdk/android/150.7871.10/android-150.7871.10.pom>
  - AAR: <https://repo1.maven.org/maven2/io/github/webrtc-sdk/android/150.7871.10/android-150.7871.10.aar>
  - `CHANGES.md`: <https://raw.githubusercontent.com/webrtc-sdk/android/main/CHANGES.md>
- **AAR:** 49,295,056 bytes, ZIP ב־stored (ללא דחיסה פנימית). אין תלויות ב־POM. אין הרשאות ואין רכיבים ב־`AndroidManifest.xml`.
- **Manifest:** `package="org.webrtc"`, `minSdkVersion="21"`, `targetSdkVersion="23"`. אין `aar-metadata.properties` עם מגבלת `minCompileSdk`. ה־manifest מכיל רק `uses-sdk`, בלי הרשאות.
- **Java/compileSdk 34:** 441 מחלקות ב־`classes.jar`, כולן class major 61 (Java 17), תואם ל־`compileOptions` של הפרויקט (Java 17) ול־AGP 8.6.1. זו בדיקה סטטית של bytecode; צריכת AAR ב־AGP לא הורצה כאן.
- **ABI וספריות ילידיות:** קיימים ארבעת ה־ABI: `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`, כולם בקובץ `jni/<abi>/libjingle_peerconnection_so.so`:
  - `armeabi-v7a`: 6,825,452 bytes, ELF 32-bit LSB ARM EABI5, dynamically linked, built by NDK r30-beta1, stripped, "for Android 23". `NEEDED`: `libEGL.so`, `libdl.so`, `libm.so`, `liblog.so`, `libc.so`. אין תלות בספריית C++ חיצונית שצריכה להיארז.
  - `arm64-v8a`: 12,328,304 bytes; `x86`: 12,849,704 bytes; `x86_64`: 16,206,864 bytes.
- **API רלוונטי למקלט:** `org.webrtc.PeerConnectionFactory` (כולל `Builder`, `InitializationOptions`), `PeerConnection` (`RTCConfiguration`, `Observer`, `createAnswer`, `setLocalDescription`, `setRemoteDescription`, `addIceCandidate`, `setAudioPlayout`, `setAudioRecording`, `close`, `dispose`), `SdpObserver`, `SessionDescription`, `IceCandidate`, `MediaConstraints`, `DefaultVideoDecoderFactory`, `EglBase`, `SurfaceViewRenderer` (יורש `SurfaceView` ומממש `VideoSink`), `VideoTrack` (`addSink`, `removeSink`), `VideoSink`, `VideoFrame`, `RendererCommon.ScalingType`. כל אלה אומתו ב־`javap`/ZIP.
- **קודקים:** ה־AAR המלא כולל `DefaultVideoDecoderFactory` עם `HardwareVideoDecoderFactory`, `SoftwareVideoDecoderFactory`, `PlatformSoftwareVideoDecoderFactory` ו־`VideoDecoderFallback`. זו ברירת המחדל המתאימה לניסוי ראשון כי היא לא מסתמכת על קודק חומרה יחיד.
- **רישוי:** ה־POM מצהיר `The 3-Clause BSD License` עם URL של OSI. מאגר GitHub הציבורי מציג `LICENSE` מסוג MIT (Copyright 2023 WebRTC SDKs), ובנוסף קיים `Licenses/WEBRTC.md` עם רישיון WebRTC BSD-3 ורישיונות רכיבי צד שלישי (למשל abseil, libvpx, opus, protobuf). **ה־AAR עצמו אינו מכיל קבצי LICENSE/NOTICE.** לפני הפצה או שילוב יש לאמת מול בעל המוצר אילו הודעות ורישיונות חייבים להיכנס ל־assets/Credits; זו אינה חוות דעת משפטית.

### 3.2 חלופה קטנה יותר: `io.github.webrtc-sdk:android-prefixed-stripped:150.7871.10`

- אותו מאגר ו־Maven Central; POM זהה מבחינת BSD-3. ה־README הרשמי מתאר גרסה "stripped-down variant of the prefixed library (removing software video codecs and optimized for size instead of speed)".
- AAR: 14,340,236 bytes, 4 ABIs. ה־manifest: `package="com.github.webrtcsdk.androidprefixedstripped"`, minSdk 21, targetSdk 21.
- ה־API מוזז לחבילה `livekit.org.webrtc.*` (כולל `SurfaceViewRenderer`, `PeerConnectionFactory`, `DefaultVideoDecoderFactory`), והמחלקות נמצאות ב־`libs/shadow-all.jar` ולא ב־`classes.jar` הריק. המחלקות class major 61.
- הספריות: `jni/armeabi-v7a/liblkjingle_peerconnection_so.so` 4,505,352 bytes; `arm64-v8a` 7,740,832 bytes; `x86` 8,821,968 bytes; `x86_64` 8,584,008 bytes. כולן ELF32/ARM בהתאמה, `NEEDED` כמו בגרסה המלאה, NDK r30-beta1.
- **למה לא כברירת מחדל לניסוי:** חסימת קודקי וידאו תוכנתיים עלולה לצמצם את התאמת הקודקים מול Safari ולדרוש שינוי ייבוא לכל החבילה; שם הספרייה הילידית והחבילה שונים. היא מתאימה כשלב אופטימיזציה רק אם הגרסה המלאה עובדת במכשיר, וצריך לבדוק במכשיר שה־Safari וה־MediaCodec עובדים ללא קודקי תוכנה.

### 3.3 חלופה כגיבוי: `org.jitsi:webrtc:155.0.1`

- Maven Central: AAR 23,408,577 bytes, checksum מאומת. POM מצהיר `The Apache License, Version 2.0` ו־`The MIT License`. אין תלויות ב־POM.
- מאגר: <https://github.com/jitsi/webrtc>, מוגדר כ־"WebRTC mirror for building react-native-webrtc". ה־`android/build.gradle` במאגר מציין `compileSdk 34`, `minSdk 24`, Java 17, `namespace 'org.jitsi.webrtc'`, וכותב שה־AAR אורז את `libs/libwebrtc.jar`.
- ה־AAR: manifest עם `package="org.jitsi.webrtc"`, `minSdkVersion="24"`, `META-INF/.../aar-metadata.properties` עם `minCompileSdk=1`. `classes.jar` הוא stub קטן (683 bytes) והמחלקות האמיתיות ב־`libs/libwebrtc.jar` (501 מחלקות class major 61, חבילת `org.webrtc`, כולל `SurfaceViewRenderer`, `PeerConnectionFactory`, `DefaultVideoDecoderFactory`, `EglBase`).
- 4 ABIs: `armeabi-v7a` 7,068,308 bytes, `arm64-v8a` 12,551,104 bytes, `x86` 13,029,888 bytes, `x86_64` 16,565,000 bytes. הספריות ילידיות דחוסות בתוך ה־AAR, ELF 32-bit ARM EABI5, NDK r30, `NEEDED` כמו בגרסאות האחרות. אין הרשאות ב־manifest.
- **יתרון/חסרון:** יש תמיכת armeabi-v7a, minSdk 24 מתאים ל־API 28/34, ו־compileSdk 34 מוצהר במאגר. האריזה לא סטנדרטית (API תחת `libs/` ולא `classes.jar`), הבנייה ידנית לפי README, והרישוי ברמת POM/מאגר לא חד־משמעי: אין license בשורש המאגר, קיימים `android/LICENSE-APACHE` ו־`android/LICENSE-MIT`, ורכיב WebRTC עצמו נושא BSD-3 + PATENTS. מתאים כגיבוי אם `webrtc-sdk` ייחסם, לא כבחירה ראשונה.

### 3.4 נבדק ולא הומלץ: `com.pexip.webrtc:webrtc:146.0.0`

- AAR 33,805,523 bytes, checksum מאומת; POM מצהיר `The WebRTC Software License and Additional IP Rights Grant` (URL ל־LICENSE ב־webrtc.googlesource.com), בלי תלויות.
- Manifest: `package="org.webrtc"`, minSdk 21, targetSdk 23. 394 מחלקות class major 61. 4 ABIs, `armeabi-v7a` 4,734,588 bytes, `arm64-v8a` 8,760,496 bytes, `x86` 8,996,376 bytes, `x86_64` 10,333,584 bytes; ELF ARM EABI5, NDK r28, `NEEDED` סטנדרטי. אין הרשאות.
- **הסיבה לדחייה:** כתובת הפרויקט ב־POM (`https://github.com/pexip/webrtc-android`) החזירה 404 גם ל־GitHub Pages וגם ל־API בעת הבדיקה, כך שלא ניתן לאמת מקור בנייה ומדיניות עדכון ציבורית. הספרייה הקטנה יחסית אינה מפצה על חוסר מקור ציבורי ניתן לאימות.

### 3.5 נבדקו ונדחו: LiveKit ו־100ms

- **`io.livekit:livekit-android:2.32.0`:** AAR 3,109,932 bytes, Apache-2.0. ה־manifest מבקש `ACCESS_NETWORK_STATE`, `INTERNET`, `RECORD_AUDIO`, `CAMERA`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION` ומכריז על `ScreenCaptureService` (mediaProjection). ה־POM/מודול תלויים ב־`io.github.webrtc-sdk:android-prefixed:150.7871.10` (AAR כ־23.2MB לפי HEAD), ב־`livekit-ffi-android:0.13.2` (AAR 3,345,556 bytes, minSdk 21, arm64/armeabi-v7a/x86_64, 1,202,164 bytes ל־armeabi-v7a) ובעוד okhttp/JNA/coroutines/serialization/protobuf/dagger. מעבר לגודל ולהרשאות, LiveKit מניע מודל חדר/טוקן/SFU ואינו מקלט WebRTC P2P ישיר ומינימלי לרשת ביתית. **לא מתאים לניסוי.**
- **`live.100ms:webrtc:m111-hms-1.94.5`:** AAR 10,137,783 bytes, POM MIT אך `SCM is private`, גרסת WebRTC M111 ישנה (2023), חבילה `hms.webrtc`. ה־AAR כולל רק `arm64-v8a` ו־`x86_64`, **בלי `armeabi-v7a`**, ולכן נפסל מיד ל־LEAP-S1. גם אין קובץ `.sha256` רשמי, רק SHA-1/MD5.
- **`org.webrtc:google-webrtc`:** לא נמצא ב־Maven Central (`repo1.maven.org/maven2/org/webrtc/google-webrtc/maven-metadata.xml` החזיר 404) ולא ב־`maven.google.com` (404) בעת הבדיקה. אין להשתמש במראה צד שלישי לא מאומתת.

## 4. המלצה ותוספת APK

### 4.1 קואורדינטה מדויקת

```kotlin
// מודול ניסוי נפרד בלבד; לא ב־dependencies של :app
implementation("io.github.webrtc-sdk:android:150.7871.10")
```

לנעול את הגרסה במפורש. אין להשתמש ב־`+` או ב־dynamic version. אם בעתיד תוחלף הגרסה, יש לחזור על בדיקת ה־checksum, ה־manifest, ה־ABI, הרישוי וגודל ה־APK.

### 4.2 אומדן השפעה על גודל APK

הנתונים מחושבים מן ה־AAR; לא נבנה APK ולא הופעל Gradle. ה־`release` הקיים של הפרויקט הוא כ־2.1MB, ו־`:app` לא יקבל את התלות הזו לפי ההמלצה בסעיף 6.

| תלות | AAR | `.so` ל־`armeabi-v7a` (גולמי / deflate9) | `.so` ל־ARM32+ARM64 (גולמי / deflate9) |
|---|---:|---:|---:|
| `io.github.webrtc-sdk:android:150.7871.10` | 49,295,056 B | 6,825,452 / 4,178,172 B | 19,153,756 / 10,097,406 B |
| `android-prefixed-stripped:150.7871.10` | 14,340,236 B | 4,505,352 / 2,781,655 B | 12,246,184 / 6,291,036 B |
| `org.jitsi:webrtc:155.0.1` | 23,408,577 B | 7,068,308 / 4,242,052 B | 19,619,412 / 10,239,733 B |
| `com.pexip.webrtc:webrtc:146.0.0` | 33,805,523 B | 4,734,588 / 2,851,545 B | 13,495,084 / 6,850,532 B |

- ב־AGP המודרני עם minSdk 28 ספריות `.so` נארזות בדרך כלל לא־דחוסות ומיושרות, ולכן התוספת המעשית קרובה לעמודת "גולמי". אם נדחס APK, עמודת deflate9 היא אומדן שמרני. יש להוסיף לכך את ה־DEX/`classes.jar` (כ־1MB לפני R8) ואת שאר האפליקציה.
- **אם נכללים שני ה־ABI של ARM בגרסה המלאה**, התוספת נטו היא כ־18.3MiB של ספריות גולמיות (כ־9.6MiB בדחיסה), לפני DEX. אם מכלילים את ארבעת ה־ABI, הספריות מגיעות ל־48,210,324 bytes גולמיים (כ־46MiB) וזה בזבוז גדול ל־TV. יש לסנן `x86`/`x86_64` באמצעות `ndk.abiFilters`.
- **אם LEAP-S1 הוא היעד היחיד או ש־MIBOX4 מאשר armeabi-v7a**, אפשר לצמצם ל־`abiFilters += "armeabi-v7a"` ולהסתפק בכ־6.5MiB גולמיים בגרסה המלאה (כ־4.0MiB בדחיסה). אין לעשות זאת לפני אימות ABI של MIBOX4 בחלון מכשיר מאושר.
- **מודול ניסוי נפרד** משאיר את גודל ה־release של Home ללא שינוי; אם בעתיד יוחלט לשלב בתוך `:app`, התוספת תחול על כל APK של Home.

## 5. מיפוי API אפשרי ל־`AndroidMirroringReceiver`

הקוד הקיים `app/src/main/java/io/github/davidrotner/masach/remote/mirroring/AndroidMirroringReceiver.kt` ואחיו מפרידים בין בטיחות והרשאה לבין מדיה: `AndroidMirroringReceiver` מקבל `SurfaceView`, `MirroringMediaTeardown`, `onProbeRequired` ושעון. `MirroringReceiverController` מחייב שכל עצירה תסתיים ב־`main` עם `surface.maskAndClear()` ואז `media.tearDown()`, בלי לכידה, בלי הפעלה מחדש אוטומטית ובלי שפריימים מאריכים אישור. המיפוי המוצע:

| רכיב קיים | מיפוי WebRTC מוצע |
|---|---|
| `AndroidMirroringSurface` / `SurfaceView` | להשתמש ב־`org.webrtc.SurfaceViewRenderer` (הוא יורש `SurfaceView`) כ־view של הניסוי, ולהעביר אותו ל־`AndroidMirroringReceiver`. `SurfaceViewRenderer.init(eglBase.eglBaseContext, null)` ו־`setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)` לפני הצגה. מכיוון ש־`SurfaceViewRenderer` מצייר ב־EGL, אין להסתמך רק על `lockCanvas` של `AndroidMirroringSurface`; ה־mask/clear חייב להסתיר מיד את ה־view (כמו היום) ולוודא גם `pauseVideo()`/`clearImage()` בתוך ה־teardown. |
| `MirroringMediaTeardown` | לממש adapter בשם למשל `WebRtcMediaTeardown` שמחזיק `PeerConnection`, `EglBase`, `SurfaceViewRenderer`, `VideoTrack`/gated sink ו־`PeerConnectionFactory` של הסשן. `tearDown()` חייב לרוץ סינכרונית על ה־main thread (הקריאה מגיעה מ־`AndroidMirroringReceiver`), להיות idempotent, ולהסיר sink מ־`VideoTrack`, לקרוא `pauseVideo()`/`clearImage()`, לסגור ולשחרר `PeerConnection` (`close()`, `dispose()`), לשחרר `renderer`/`EglBase` ולבטל את ה־factory של הסשן. אסור ל־`tearDown()` ליצור חיבור, לכידה או חידוש. |
| `AndroidMirroringReceiver.onMediaFrame(sessionId, generation)` | אין לחבר את ה־renderer כסינק ישיר. ליצור `VideoSink` עטיפה עם `sessionId` ו־`generation` שמיישם `onFrame(frame)` ומעביר `renderer.onFrame(frame)` רק אם `receiver.onMediaFrame(sessionId, generation)` החזיר `true`. אם התשובה `false`, לא מציירים את הפריים; ה־controller כבר ביצע או יבצע mask/teardown כשעבר הזמן או כשהסשן הוחלף. אין להאריך את הדדליין בגלל פריים. |
| `MirroringReceiverDecision` / `prepareProbe` | לפני כל שליחת `mirroring.probe` דרך ערוץ ה־hub המאומת קוראים ל־`receiver.prepareProbe(probeId)` ומשתמשים ב־`MirroringProbeRequest` שחזר. תשובת decision מגיעה ל־`receiver.offerDecision(decision)`; accepted מעדכן deadline, ו־Stopped מפעיל מיד mask/clear ו־teardown. `onProbeRequired` הוא רמז לא־חוסם לשליחת probe אסינכרונית. |
| אירועי עצירה | `stopLocal()` לעצירה מהשלט/טלוויזיה; `onDeviceLocked()` לנעילה; `onPermissionRevoked()` לביטול הרשאה/הסכמה; `onAuthorizationRevoked()` לביטול מה־hub; `onDisconnected()` לניתוק ערוץ השליטה/ה־hub; `onMediaDisconnected()` ממצב ICE `DISCONNECTED`/`FAILED`/`CLOSED`, סגירת track או כשל signaling; `onLifecycleStop()` ל־`Activity` שנעצר/נהרס. כל אחד מהם עובר דרך ה־controller, שמסתיר לפני tearDown ואז מסיים. סשן שנסתר אינו ניתן להפעלה מחדש; נדרש `startSession` עם binding חדש ואישור חדש. |

### 5.1 זרימת WebRTC מוצעת למקלט (בלי שינוי קוד במשימה זו)

1. **אתחול ללא מדיה ב־Home:** מודול הניסוי יוצר `PeerConnectionFactory` רק בעת כניסה למסך הניסוי או לחיצה מפורשת על התחלה, לא ב־`Application` ולא ב־Home. `PeerConnectionFactory.initialize(InitializationOptions.builder(context)...createInitializationOptions())` ואז `PeerConnectionFactory.builder().setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext)).createPeerConnectionFactory()`. אין ליצור `VideoSource` מקומי, `AudioSource` מקומי או `addTrack` של לכידה.
2. **הגדרות LAN בלבד:** `PeerConnection.RTCConfiguration(emptyList())` או `RTCConfiguration` עם `iceServers = emptyList()`, `sdpSemantics = UNIFIED_PLAN`, `bundlePolicy = MAXBUNDLE`, `rtcpMuxPolicy = REQUIRE`, `continualGatheringPolicy = GATHER_ONCE`. **אסור** להוסיף STUN/TURN ציבורי או ממסר. `IceTransportsType.NOHOST` אינו מתאים כי הוא מבטל מועמדי host ברשת המקומית. אין להשתמש ב־`createOffer` מצד המקלט; המקלט יוצר תשובה (`createAnswer`) להצעה שמגיעה מ־Safari דרך ערוץ שליטה מאומת.
3. **קבלת track ו־ICE:** ב־`PeerConnection.Observer` מטפלים ב־`onTrack`/`onAddTrack` ומאתרים `VideoTrack` מרוחק; מוסיפים אליו את ה־gated sink. ב־`onIceCandidate` שולחים מועמד דרך ערוץ השליטה; מועמדים נכנסים מוסיפים ב־`addIceCandidate`. כל callback בודק שה־generation עדיין פעיל; callback שמגיע מסשן שעבר או אחרי stop מתעלמים ממנו ואינו יוצר חיבור מחדש.
4. **סנכרון ותוקף:** `PeerConnectionFactory`/`EglBase`/`PeerConnection` שייכים לסשן אחד. `offerDecision`, `onMediaFrame`, `prepareProbe` וכל נתיבי העצירה עוברים דרך `AndroidMirroringReceiver`; ה־controller מנהל את השעון המונוטוני, הבדיקה כל שנייה והחיתוך אחרי 5 שניות. אישור מה־hub אינו מאריך מעבר ל־`validFor` שהוגבל ל־5 שניות, ותשובה מאוחרת או probe לא תואם נדחים כבר היום.
5. **שמע:** בניסוי הראשון ב־Safari 27, `getDisplayMedia({video:true, audio:false})` אינו מבקש שמע, ו־BCD מסמן `audio_capture_support=false`; לכן אין להבטיח שמע יישום או מעבר S2 מלא מהמסלול הסטטי הזה. במקביל, אם יגיע track שמע מה־Safari, יש להפעיל playout בלבד (`PeerConnectionFactory` עם ADM) בלי בקשת `RECORD_AUDIO` ובלי לכידה מקומית; יש לאמת במכשיר שלא נפתח מיקרופון ולא מופיעה הרשאה. אם WebRTC מנסה לאתחל הקלטה באופן לא רצוי, יש לבדוק `setAudioRecording(false)` או מודול שמע לפני הסתמכות. זהו סיכון שדורש בדיקת מכשיר, לא הוכחה במסמך זה.
6. **רישוי והודעות:** לפני אריזה יש להוסיף הודעות ורישיונות מתאימים של WebRTC SDK וספריות ה־`.so` (BSD-3/MIT ורכיבי צד שלישי) ל־assets/Credits של מודול הניסוי, אחרי בדיקת הבעלים; ה־AAR עצמו אינו כולל קבצים אלה.

## 6. מודול ניסוי אופציונלי מבודד

**המלצה:** לא להוסיף את WebRTC ל־`:app`. להקים מודול Gradle נפרד, למשל `:mirroring-trial-receiver`, שמייצר אפליקציית ניסוי נפרדת עם `applicationId` נפרד (הצעה: `io.github.davidrotner.masach.trial`; השם וההתקנה דורשים אישור בעלים). המודול:

- אינו נכלל ב־`dependencies` של `:app`, אינו מיוצא ב־release של Home ואינו נבנה כברירת מחדל של CI/Release. הוא נבנה במפורש רק לצורכי הניסוי.
- אינו מכריז על `HOME`, `BOOT_COMPLETED`, `UpdateJobService` או `UpdateInstallResultReceiver`; אין לו הרשאת מיקרופון, מצלמה או הקלטת מסך. הרשאות מינימליות: `INTERNET`, ואולי `ACCESS_NETWORK_STATE` אם נדרש לניטור רשת.
- משתמש ב־`implementation("io.github.webrtc-sdk:android:150.7871.10")` וב־`ndk.abiFilters` מצומצם. התחלתי: `armeabi-v7a` + `arm64-v8a`, או `armeabi-v7a` בלבד אם הבעלים מאשר ש־MIBOX4 תומך בו; בלי `x86`/`x86_64`.
- אינו מאתחל `PeerConnectionFactory`, `EglBase` או פענוח ב־`Application`, ב־Home או ברקע; הכל נוצר רק בסשן ניסוי מפורש ומשוחרר ב־teardown. אין שירות רקע, אין wake lock ואין חידוש אוטומטי.
- **שיתוף קוד בטיחות:** כדי לא לשכפל את `AndroidMirroringReceiver`, `MirroringReceiverGuard`, `MirroringReceiverController`, `MirroringModels` ו־`MirroringWire`, מומלץ להעביר את קוד הטיהור/הבקרה המשותף (בלי WebRTC) למודול ספרייה קטן, למשל `:mirroring-core`, ש־`:app` והמודול החדש יוכלו לצרוך. זהו שינוי עתידי נפרד שדורש אישור ועדכון בדיקות; במשימה זו לא נגעתי בקוד. אם לא מעבירים קוד, אסור לשכפל לוגיקת בטיחות ידנית במודול הניסוי.
- **בדיקות קבלה לפני התקנה:** אישור בעלים ל־applicationId/התקנה נפרדת, בדיקת רישוי והודעות, build מפורש של מודול הניסוי, בדיקת תוכן APK (ABI/גודל/אין הרשאות מיותרות), ואז בדיקות מכשיר נפרדות ב־LEAP-S1 (API 34, armeabi-v7a) וב־MIBOX4 (API 28, אחרי אימות ABI). עד אז אין להצהיר על תמיכה ב־S2/QA10 או על עמידה ב־5% פריימים איטיים.

## 7. מסלול Safari ברשת הביתית בלבד

1. **הדף הקיים אינו משדר:** `scripts/mirroring-trial/safari/` הוא דף בדיקת יכולת סטטי עם CSP `connect-src 'none'`, בלי WebRTC, בלי signaling ובלי שמע; אין להציג אותו כשולח שיקוף. אפשר להשתמש בו רק כדי לאסוף ראיה על `getDisplayMedia` ב־iOS 27 לפי [MIRRORING-TRIAL §2.5 ו־§7](MIRRORING-TRIAL.md).
2. **דרישות שליחה בניסוי עתידי:** דף נפרד או מצב ניסוי מאושר יוגש ב־HTTPS (לא `http://<LAN-IP>`; `localhost` תקף רק על אותו מכשיר), ישתמש ב־`getDisplayMedia({ video: true, audio: false })` רק בתוך לחיצה מפורשת לאחר הסכמה, ויבקש הרשאת Local Network ב־iOS. יש להוסיף `NSLocalNetworkUsageDescription` וכן התאמה ל־HTTPS ולחתימה של מקור מאושר. ה־CSP חייב להיפתח רק ל־origin של ערוץ השליטה המאומת, לא ל־`*`.
3. **Signaling ו־ICE:** `new RTCPeerConnection({ iceServers: [] })` בשני הקצוות. אין STUN/TURN ציבורי ואין relay. החלפת Offer/Answer ו־ICE candidates עוברת בערוץ שליטה מאומת ל־hub/TV (שאינו קיים היום בקוד; `hub/mirroring/` הוא state machine בלבד). המדיה עצמה זורמת ישירה בין ה־iPhone לטלוויזיה ב־DTLS-SRTP ברשת הביתית, וה־hub לא מקבל מדיה. שני הקצוות אוכפים עצירה עצמאית של 5 שניות בלי אישור; ה־hub אינו מאשר חידוש אוטומטי.
4. **מועמדי mDNS ב־iOS:** ל־Safari ב־iOS יש מועמדי host מוסתרים לעיתים כ־`*.local` (mDNS). יש לבדוק במכשיר אמיתי שה־Android WebRTC מצליח לאתר מועמד כזה או שהסשן מקבל מועמד LAN ישיר. אם בגלל בידוד לקוחות/AP אין נתיב ישיר בין הטלפון ל־TV, עוצרים לפי תנאי [MIRRORING-TRIAL §5.4](MIRRORING-TRIAL.md) ואין פותחים ממסר ציבורי.
5. **מגבלות שאין להסתיר:** תמיכת `getDisplayMedia` ב־iOS 27 מבוססת על ראיות תאימות ולא על הבטחה רשמית של Apple; היקף הבורר, רקע ושמע לא מובטחים, ו־BCD מסמן `audio_capture_support=false`. לכן מסלול Safari זה הוא **ניסוי וידאו ראשוני בלבד**; הוא אינו מספק שמע יישום מלא, אינו מוכיח S2/QA10 ואינו מחליף את אפליקציית iOS/ScreenCaptureKit או תיאום השרת. תוצאות חייבות להירשם ממכשיר אמיתי, בלי תוכן אישי, ואין לטעון תמיכה לפני מדידה.

## 8. מקורות ציבוריים שנבדקו

- Maven Central:
  - <https://repo1.maven.org/maven2/io/github/webrtc-sdk/android/maven-metadata.xml> · <https://repo1.maven.org/maven2/io/github/webrtc-sdk/android/150.7871.10/android-150.7871.10.pom> · <https://repo1.maven.org/maven2/io/github/webrtc-sdk/android/150.7871.10/android-150.7871.10.aar>
  - <https://repo1.maven.org/maven2/io/github/webrtc-sdk/android-prefixed-stripped/150.7871.10/android-prefixed-stripped-150.7871.10.aar>
  - <https://repo1.maven.org/maven2/org/jitsi/webrtc/155.0.1/webrtc-155.0.1.pom> · <https://repo1.maven.org/maven2/org/jitsi/webrtc/155.0.1/webrtc-155.0.1.aar>
  - <https://repo1.maven.org/maven2/com/pexip/webrtc/webrtc/146.0.0/webrtc-146.0.0.pom> · <https://repo1.maven.org/maven2/com/pexip/webrtc/webrtc/146.0.0/webrtc-146.0.0.aar>
  - <https://repo1.maven.org/maven2/io/livekit/livekit-android/2.32.0/livekit-android-2.32.0.pom> · <https://repo1.maven.org/maven2/io/livekit/livekit-ffi-android/0.13.2/livekit-ffi-android-0.13.2.pom>
  - <https://repo1.maven.org/maven2/live/100ms/webrtc/m111-hms-1.94.5/webrtc-m111-hms-1.94.5.pom>
- מאגרים ציבוריים:
  - <https://github.com/webrtc-sdk/android> · <https://github.com/webrtc-sdk/android/releases/tag/v150.7871.10> · <https://raw.githubusercontent.com/webrtc-sdk/android/main/README.md> · <https://raw.githubusercontent.com/webrtc-sdk/android/main/CHANGES.md> · <https://raw.githubusercontent.com/webrtc-sdk/android/main/LICENSE> · <https://raw.githubusercontent.com/webrtc-sdk/android/main/Licenses/WEBRTC.md>
  - <https://github.com/jitsi/webrtc> · <https://raw.githubusercontent.com/jitsi/webrtc/master/android/build.gradle>
  - <https://github.com/livekit/client-sdk-android>
  - בדיקת 404 ל־`https://github.com/pexip/webrtc-android`, `https://repo1.maven.org/maven2/org/webrtc/google-webrtc/maven-metadata.xml`, `https://maven.google.com/org/webrtc/google-webrtc/maven-metadata.xml`.

**מגבלות פתוחות:** לא בוצעה בנייה או בדיקת מכשיר, לא אומת ABI של MIBOX4, לא אומתו קודקים/השהיה/זיכרון ב־2GB, לא נבדקה התאמת Safari 27 בפועל ולא נבנה signaling או endpoint מאומת. לפני כל מימוש יש לאשר את מודול הניסוי, ה־applicationId, הרישוי וההודעות, ואת חלון הבדיקה במכשירים.
