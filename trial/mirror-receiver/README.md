# מסך — מקלט שיקוף Android TV (אפליקציית ניסוי נפרדת)

אפליקציית ניסוי אופציונלית בלבד תחת `trial/mirror-receiver/**`. היא אינה מודול של `:app`, אינה נכללת ב־release של Home, אינה משנה את `settings.gradle.kts`, `build.gradle.kts` או `gradle.properties` בשורש, ואין לה קטגוריית `HOME`, `BOOT_COMPLETED`, שירות רקע, wake lock, הקלטה, מצלמה, מיקרופון או שמע.

## מבנה ובנייה

- פרויקט Gradle עצמאי עם ה־wrapper הקיים: `./gradlew -p trial/mirror-receiver ...`
- `applicationId`: `io.github.davidrotner.masach.trial` (נפרד מ־`io.github.davidrotner.masach`; דורש אישור בעלים לפני התקנה/הפצה).
- `minSdk = 28`, `targetSdk = 34`, `compileSdk = 34`, Java/Kotlin 17.
- תלות מדויקת מ־Maven Central: `io.github.webrtc-sdk:android:150.7871.10`; ה־AAR מוצמד ב־`gradle/verification-metadata.xml` עם SHA-256 `a7fce0bd117e52e7dcf5f89a8a706ff4b7c03fb54f496fb404a03f87b215e343`.
- `ndk.abiFilters = armeabi-v7a, arm64-v8a` בלבד; אין `x86`/`x86_64` ב־APK.
- אין `signingConfig` ל־release ואין שימוש ב־`keystore.properties` או במפתחות פרודקשן. build רגיל מייצר debug APK בחתימת debug בלבד.
- שיתוף קוד הבטיחות: `sourceSets.main` כולל רק את חבילות המקור הקיימות `app/src/main/java/.../remote/mirroring` (`MirroringModels`, `MirroringReceiverGuard`, `MirroringReceiverController`, `MirroringWire`, `AndroidMirroringReceiver`) ו־`app/src/main/java/.../remote/pairing` (`TvPairingClient`, `TvPairingSessions`, `TvPairingRepository`, `TvPairingStorage`, `PairingTransport`, `PairingIdentity`, `PairingCrypto` ועוד), ואינו תלוי ב־`:app` או בקוד Home. קוד ה־pairing נכלל כקריאה-בלבד; לא בוצעו שינויים ב־`app/**`.
- פקודת בנייה/בדיקה מוגבלת משאבים (בוצעה בסביבה עם 13GiB RAM ו־swap כמעט מלא, ללא builds מקבילים). כדי לא לדרוס APK/פלט קיים שמשמש לבדיקת smoke, יש לבנות **עותק מבודד ומותר בלבד** (ללא `.git`, `local.properties`, `keystore.properties`, מפתחות/סודות, קבצי אפליקציה אישיים ופלטי build קיימים), עם `--offline`:

```sh
rtk nice -n 5 env \
  JAVA_HOME=/tmp/opencode/jdk21/usr/lib/jvm/java-21-openjdk-amd64 \
  ANDROID_HOME=/home/david/Android/Sdk \
  ANDROID_SDK_ROOT=/home/david/Android/Sdk \
  JAVA_TOOL_OPTIONS=-XX:ActiveProcessorCount=2 \
  ./gradlew -p trial/mirror-receiver --offline --no-daemon --max-workers=1 \
  testDebugUnitTest assembleDebug
```

## מסלול LAN אופציונלי למארח מדויק (ללא Tailscale)

ברירת המחדל נשארת ללא שינוי: בלי מאפיינים מיוחדים האפליקציה משתמשת ב־DNS הרגיל של הפלטפורמה. כדי לאפשר לטלוויזיה בלי Tailscale להגיע לאותו `https://<host>:8454` שמשמש את הטלפון, מגדירים בזמן בנייה **שני** מאפייני Gradle יחד:

```sh
./gradlew -p trial/mirror-receiver \
  -PmasachTrialHost=<verified-hostname> \
  -PmasachTrialLanIp=<single-rfc1918-ipv4> \
  --offline --no-daemon --max-workers=1 testDebugUnitTest assembleDebug
```

- `masachTrialHost` חייב להיות שם DNS מדויק בלי סכימה, פורט, נתיב או כתובת IP (למשל `nuc.example.test`). `masachTrialLanIp` חייב להיות כתובת IPv4 יחידה מתוך RFC1918 (`10/8`, `172.16/12`, `192.168/16`) בלי פורט, CIDR או רשימה. אם חסר אחד המאפיינים, הוא ריק או לא תקין, הבנייה נעצרת סגור. הפורט קבוע `8454`.
- כשהמסלול פעיל, שדה השרת בטלוויזיה מומלא מראש ב־`https://<host>:8454`. ה־URL נשאר תמיד עם שם המארח, גם ב־`ServerOrigin`, גם ב־OkHttp `Request` וגם ב־Host header. הכתובת הפרטית משמשת רק כיעד החיבור ב־DNS.
- ה־DNS המותאם (`TrialLanRouteDns`) מחליף רק את המארח המדויק והפורט המדויק. מארח אחר, תת־מארח, סיומת, קידומת, wildcard או אותו מארח בפורט אחר אינם מוחלפים וממשיכים ל־DNS הרגיל. אין wildcard ואין התאמת סיומת.
- כל הלקוחות של הניסוי משתמשים ב־OkHttp עם אותם כללים: צימוד TV (bootstrap), צימוד טלפון בעלים (mTLS), רשימת סשנים, סטטוס, אישור פיזי, signaling, מועמדות, probe ועצירה. ה־SNI ואימות שם המארח נשארים לפי שם המארח ב־URL, האמון הוא trust store הרגיל של הפלטפורמה, תעודת הלקוח של TV mTLS נשארת פעילה, ואין proxy, redirect, cache, cookies או ניסיון חוזר אוטומטי. אין CA פרטי, אין `TrustAll` ואין `HostnameVerifier` מותאם.
- API פנימי: `TrialLanRoute.fromOptionalProperties(host, lanIp)`, `TrialLanRoute.fromBuildConfig()`, `TrialLanRouteDns`, `TrialOkHttpRouting`, `TrialPairingTransport`, `AndroidTrialHubTransport(..., route)` ו־`TrialMtlsClientFactory.create(identity, config, route)`. שדות ה־`BuildConfig`: `MASACH_TRIAL_LAN_ROUTE_ENABLED`, `MASACH_TRIAL_HOST`, `MASACH_TRIAL_LAN_IP`, `MASACH_TRIAL_LAN_PORT`.
- לא נבדק במכשיר, ב־NUC חי, ב־Tailscale או מול תעודות אמיתיות. הבדיקות סינתטיות בלבד (כתובות RFC1918 וכתובות בדיקה ללא רשת). המסלול הוא IPv4 בלבד, קבוע לפורט `8454`, ונקבע בזמן בנייה; אין שינוי ב־`:app` ואין שינוי ב־PKCS#12 או באמון המערכת.

## צימוד TV נפרד (Bootstrap boundary)

הייבוא הידני של PKCS#12, הסיסמה ובורר הקבצים הוסרו. הצימוד משתמש בקוד `remote/pairing` הקיים של האפליקציה, ללא שינוי בו, ועם זהות נפרדת לחלוטין:

- האפליקציה אינה קוראת ואינה שואלת זהות, מפתחות, pairing או session cookies של אפליקציית מסך הראשית. ה־`applicationId`, האחסון הפרטי (`noBackupFilesDir/mirroring-trial-pairing/identity.json`) וה־AndroidKeyStore הם של אפליקציית הניסוי בלבד (UID נפרד). תיקיית ה־PKCS#12 הישנה `noBackupFilesDir/mirroring-trial-enrollment` נמחקת ואינה נקראת או מועברת לזהות חדשה.
- **מפתח מקומי:** `AndroidKeystorePairingKeyStore` (מתוך `remote/pairing`) מייצר מפתח EC P-256 ב־`AndroidKeyStore` (`PURPOSE_SIGN`, SHA-256, `secp256r1`, API 28–34) שאינו ניתן לחילוץ; המפתח הפרטי אינו נשמר בקובץ ואינו עוזב את המכשיר. הרשומה המקומית נשמרת ב־`FilePairingStorage` (JSON, הרשאות owner-only) ורק אחרי אישור הקונסולה ואימות שרשרת התעודה מול המפתח הציבורי המדויק.
- **מארח מאומת בלבד:** כתובת ה־hub חייבת לעבור `ServerOrigin.parse` — `https://<hostname>[:port]` בלי userinfo/path/query/fragment, בלי `localhost` ובלי כתובת IP מפורשת. `TrialPairingTransport` משתמש ב־OkHttp עם trust store ובאימות hostname של הפלטפורמה, ללא proxy/redirect/cache/TrustAll/verifier מותאם; במצב ברירת מחדל הוא משתמש ב־DNS הרגיל, ובמסלול LAN האופציונלי רק ב־DNS המדויק שהוגדר. כתובת לא חוקית נדחית לפני יצירת מפתח או בקשת רשת.
- **זרימת הצימוד:** המנהל יוצר הזמנה קצרת-מועד בקונסולה המקומית (`python3 -m hub console invitation --room-name ...`, קוד 8 ספרות, תוקף 120 שנ׳, עד 5 ניסיונות). בטלוויזיה מזינים host מאומת + קוד הזמנה; האפליקציה יוצרת מפתח P-256, מבקשת אתגר `tv_claim`, חותמת ES256 על התמליל הקנוני, שולחת `/v1/pairings/claim`, מציגה מספר אימות בן 6 ספרות ומבצעת polling מוגבל ל־`/v1/pairings/claims/{claimId}/status`. האישור הוא בקונסולה המקומית בלבד לפי מספר האימות; אחרי `approved` נבדקת התעודה/השרשרת/המפתח והצימוד נשמר.
- **ניקוי ו־Fail-closed:** ביטול, פקיעת קוד/בקשה, דחייה, `consumed`, תשובה לא תקינה או כשל צימוד מוחקים את המפתח הזמני מ־AndroidKeyStore ואינם שומרים זהות. בעת עלייה/אחרי צימוד נמחקים מפתחות `masach-tv-*` יתומים באותו אפליקציית trial (למעט ה־alias הפעיל). תעודה שפגה ב־`loadState`/`createMtlsIdentity` גורמת ל־unpair מקומי; unpair ידני מוחק מפתח ורשומה. דחיית אימות מהשרת (HTTP 401/403) ב־mTLS מפסיקה מקלט פעיל, מנקה סשן/מצב טלפון ומוחקת את הזהות המקומית; כשל רשת/TLS/5xx אינו מוחק זהות.
- **חיבור mTLS אמיתי:** אחרי צימוד, `TrialMtlsClientFactory` בונה `TrialHubClient` עם `TvClientIdentity.createMtlsSslContext()` (cert/key manager מתוך AndroidKeyStore של האפליקציה) מול `ServerOrigin` השמור. `AndroidTrialHubTransport` ללא redirects/proxy/cache/cookies, בודק `Content-Type: application/json`, גוף תשובה חסום, ואימות hostname/תעודה של הפלטפורמה נשאר פעיל. אין שימוש ב־`TrialHubOrigin`/PKCS#12/`TrustAll`.
- **צימוד טלפון בעלים:** אחרי צימוד TV, מסך המקלט יכול ליצור סשן `TvPairingSessions` בתפקיד `room_owner` מעל mTLS, להציג קוד 8 ספרות, מספר התאמה 6 ספרות וכתובת `/pair` קבועה, לעקוב אחרי סטטוס ולפתוח מודאל אישור פיזי מקומי כברירת מחדל דחייה. אישור/דחייה נשלחים ל־`/v1/tv/pairing-claims/{claimId}/decision` רק בלחיצה מפורשת; סגירה/ביטול שולחים `dismissLocalModal` בלי החלטה. פקיעת סשן/קוד/ביטול מנקים מצב מקומי; לשרת אין endpoint לביטול סשן TV וסשן השרת פג מעצמו תוך 120 שנ׳.

### מיפוי hub וחדר/מכשיר (בדיקת מקור)

- `hub/service.py`: `console_create_invitation` יוצר **חדר חדש** (`room_id`) והזמנה; `claim_pairing(kind=tv)` קושר את הבקשה להזמנה/לחדר; `console_decide_claim` צורך את ההזמנה, מייצר `device_id` חדש ותעודת mTLS חדשה לאותו JWK, יוצר פרופיל חדר ומחזיר enrollment. זהו מכשיר נפרד עם חדר נפרד — לא זהות ה־TV הראשית ולא החדר הראשי.
- `tv_create_pairing_session` ו־`tv_decide_pairing_claim` קושרים סשן טלפון ל־`device_id`/`room_id` של המקלט הנפרד; אישור פיזי יוצר grant `room_owner` (כולל `device.read`) עבור אותו מכשיר/חדר. נתיבי הטלפון של mirroring דורשים grant פעיל `room_owner` על המכשיר והחדר המדויקים (`_resolve_phone_owner` / `_phone_owner_active_locked`), ונתיבי TV מאמתים לפי טביעת התעודה החדשה. לכן המיפוי מאפשר צימוד והצמדת טלפון בעלים למקלט הניסוי הנפרד, אך תמיד כחדר/מכשיר חדשים שנוצרו מהזמנת קונסולה.

### חסמים פתוחים (ללא הסתרת זהות/אמון)

1. **שם מארח ואמון TLS בפועל:** `ServerOrigin` דוחה IP/`localhost`; לכן `public_origin` של ה־hub והתעודה חייבים שם DNS התואם לאימות hostname של הפלטפורמה, וה־CA הפרטי (אם קיים) חייב להיות מהימן במכשיר. אין עקיפת אמון ואין הצמדת CA בשימוש הניסוי; hub שמזהה את עצמו רק לפי IP לא יעבוד.
2. **אין חידוש תעודה ב־UI הניסוי:** למרות שקיים מימוש renewal ב־`remote/pairing`, מסך הניסוי אינו מפעיל `renewCurrent`; תוקף ברירת מחדל ב־hub הוא 86400 שנ׳, ואחרי פקיעה הזהות נמחקת/נכשלת סגור ודורשת צימוד חדש מקונסולה.
3. **נתיבי mirroring כבויים כברירת מחדל:** `mirroring_trial_enabled=false`; הבעלים צריך להפעיל במפורש את `install_mirroring_trial`/config ב־hub. אין הפעלה או שירות שהופעלו כאן.
4. **ביטול בצד השרת:** אין API לביטול בקשת TV ממתינה או סשן צימוד טלפון של TV; ביטול מקומי מוחק את המפתח וסוגר את הסשן המקומי, והשרת פג מעצמו (120 שנ׳) או לפי דחיית קונסולה.
5. **לא נבדק במכשיר:** אין הרצת AndroidKeyStore אמיתי, mTLS מול hub חי, WebRTC/MediaCodec, Safari או UI על LEAP-S1/MIBOX4 בעבודה זו. המפתחות/תעודות בבדיקות הם סינתטיים (keytool מקומי בזמן בדיקה) בלבד.

## API signaling וסנכרון מול ה־hub הנוכחי

המקלט מיושר ל־`hub/mirroring/ROUTES.md`, `hub/mirroring/signaling.py`, `hub/mirroring/routes.py` ול־`scripts/mirroring-trial/safari/sender-api.mjs` (ה־sender משתמש ב־cookie+CSRF לנתיבי הטלפון; המקלט משתמש בנתיבי TV עם mTLS, בלי שאילת credentials):

- `GET /v1/tv/mirroring/sessions` — רשימת סשנים משויכים ל־TV המאומת.
- `GET /v1/tv/mirroring/sessions/{sessionId}` — סטטוס מדויק לפני התחלה; נדרשים `state=active`, `mediaAllowed=true`, `stopRequired=false`, `autoRestart=false`, `identity.party=tv` והתאמת `sessionId`/`tvDeviceId`.
- `POST /v1/tv/mirroring/sessions/{sessionId}/approve` — גוף מדויק:
  `{"protocolVersion":"3.0","physicalRemoteConfirmed":true,"approvalChannel":"physical_remote_local_modal"}` רק אחרי אישור פיזי מפורש בשלט. סגירת דיאלוג/Back/חוסר פעולה = ברירת מחדל דחייה, בלי שליחת אישור; כפתור הדחייה ממוקד כברירת מחדל.
- `GET /v1/tv/mirroring/sessions/{sessionId}/signaling` — נטען לפני התחלה מפורשת (נדרשת הצעת `offer`), ונבדק כל סבב probe (פעם בשנייה) לאיסוף מועמדות iOS חדשות. הסשן אינו מופעל אוטומטית והמקלט אינו מתחיל לפני `active` + הצעה מאומתת.
- `POST /v1/tv/mirroring/sessions/{sessionId}/signaling/answer` — `{"protocolVersion":"3.0","type":"answer","sdp":"..."}`; ה־answer נבדק מקומית לפי אותה מדיניות SDP, ומועמדות ICE שבתוך ה־SDP המקומי מוסרות ונשלחות רק בנתיב המועמדות המאומת (trickle).
- `POST /v1/tv/mirroring/sessions/{sessionId}/signaling/candidates` — גוף מדויק `{"protocolVersion":"3.0","candidate":{"candidate":"...","sdpMid":"0"|null,"sdpMLineIndex":0|null}}`; מועמדות מקומיות עוברות ולידציה/סינון LAN לפני שליחה, dedupe ועד 32 לכל צד. מועמדות נכנסות `iceCandidates.ios` נבדקות שוב לפני `addIceCandidate`.
- `POST /v1/tv/mirroring/sessions/{sessionId}/probe` — מסגרת `mirroring.probe` קפדנית (מקסימום 2048 בתים, שדות סגורים) עם `identity` מה־TV; תשובה `mirroring.decision`/`mirroring.error` מפוענחת דרך `MirroringWire` ומוזנת ל־guard הקיים. כל probe נרשם מקומית לפני שליחה, והדדליין הוא משליחת ה־probe (מונוטוני מקומי).
- נתיבי עצירה: `stop`, `lock`, `disconnect`, `media-disconnect`, `permission-revoked` עם גוף `{"protocolVersion":"3.0"}` נשלחים best-effort לפי סוג העצירה; עצירה מקומית/מסך/נעילה מנקים קודם את הפריים והמדיה ואינם ממתינים לרשת.
- **פער שמע ב־WebRTC:** ה־hub מאשר רק `m=video` והמקלט אינו יוצר רצועת שמע, קורא `setAudioRecording(false)`/`setAudioPlayout(false)` ואינו מבקש הרשאת מיקרופון/הקלטה; עם זאת `PeerConnectionFactory.Builder` יוצר ברירת מחדל של `JavaAudioDeviceModule`. נדרשת בדיקת מכשיר שמוודאת שלא נפתח מיקרופון ולא מופיעה בקשת הרשאה; זה אינו מאומת כאן.
- **פער/הבדל signaling:** ה־hub עדיין default-disabled (`install_mirroring_routes` אופציונלי בלבד); אין כאן רישום routes או הפעלתו. אף בדיקה לא הריצה hub חי, Safari אמיתי או מכשיר TV. `hub/mirroring/signaling.py` דורש `m=video` יחיד ולכן שמע אינו נתמך בניסוי; המקלט דוחה `m=audio`, `m=application`, `a=crypto`, מועמדות ציבוריות/relay/TCP/מועמדות לא מקומיות ו־`autoRestart`.
- **פער מועמדות/פלטפורמה:** `sdpMid=null` עם `sdpMLineIndex=0` מותר ב־hub; Android WebRTC מקבל `IceCandidate(null, 0, line)` אך תמיכת WebRTC/MediaCodec ב־ARM32, פתרון mDNS `.local` מ־Safari ב־Android TV, וקודקים בפועל טרם נבדקו במכשיר.

## WebRTC ומדיה (recv-only)

- `PeerConnectionFactory`/`EglBase`/`SurfaceViewRenderer` נוצרים רק בלחיצה מפורשת על «התחל קליטה» לסשן `active` שאושר; אין אתחול ב־Application/Home/onCreate ואין טעינת ספרייה ילידית בעליית אפליקציה.
- `RTCConfiguration(emptyList())`: אין STUN/TURN/ממסר; `UNIFIED_PLAN`, `MAXBUNDLE`, `REQUIRE` rtcp mux, `GATHER_ONCE`, TCP מושבת, `iceCandidatePoolSize=0`; אין `createOffer`, אין מקור/רצועה מקומיים, אין data channel, ואין `addTrack` מקומי.
- `DefaultVideoDecoderFactory(eglBaseContext)`; קודקי חומרה/תוכנה כברירת מחדל של WebRTC. `setAudioRecording(false)` ו־`setAudioPlayout(false)`; רצועת שמע/DataChannel/כשל חיבור/כשל signaling מפעילים עצירה סגורה.
- `SurfaceViewRenderer` מקבל פריימים רק דרך `GatedVideoSink` שעוטף `VideoFrameGate` וקורא ל־`AndroidMirroringReceiver.onMediaFrame(sessionId, generation)` על ה־main thread; פריים נדחה/מבוטל לא מצויר ואינו מאריך אישור.
- עצירה/deny/timeout/כשל ICE/יציאה מהמסך/נעילה/deep-link: ה־`AndroidMirroringReceiver` מסתיר/מנקה את ה־Surface תחילה ואז `MirroringMediaTeardown` מסיר sink, עוצר קבלה, מנקה/משחרר renderer, סוגר/dispose ל־PeerConnection, משחרר factory ו־EglBase, סינכרונית/idempotent על ה־main thread. אין חידוש אוטומטי; אותו `sessionId` מסומן כ־retired ודורש סשן חדש ואישורים חדשים.

## בדיקות ואימות שנעשו כאן

- `testDebugUnitTest`: 26 בדיקות JVM סינתטיות עברו בעותק המבודד (6 SignalingPolicy, 8 TrialClientAndGuard, 6 TrialBootstrap, 6 TrialLanRoute). הן מכסות SDP/מועמדות/JSON קפדני, בקשות hub מדויקות, fail-closed על סטטוס/תעבורה, ברירת מחדל דחייה באישור פיזי, דחיית host/IP/localhost, חתימת אתגר bằng מפתח, שמירה רק אחרי אישור קונסולה, ביטול/פקיעה/דחייה/consumed/רשת חוזרת מוחקים מפתח זמני, unpair/revocation/תעודה פגה מוחקים מפתח ורשומה, מדיניות alias יתומים, וזרימת צימוד טלפון בעלים (mTLS, קוד/אימות, מודאל פיזי, approve/reject/dismiss/expiry). בדיקות ה־LAN מכסות ברירת מחדל ללא DNS מותאם, החלפה מדויקת של מארח ופורט 8454 בלבד, בידוד מתת־מארח/סיומת/קידומת/פורט אחר, דחיית מאפיינים חסרים או לא תקינים, דחיית כתובות לא RFC1918, ובדיקות לקוח OkHttp ללא proxy/redirect/cache/cookies/retry.
- `assembleDebug`: APK debug נבנה בעותקים המבודדים `/tmp/opencode/masach-trial-lan-verify` (ברירת מחדל, בלי מאפייני LAN) ו־`/tmp/opencode/masach-trial-lan-optin-verify` (עם מארח וכתובת RFC1918 סינתטיים בלבד); פלט ה־APK הקיים תחת `trial/mirror-receiver/build/outputs/...` (sha256 `cf1a432d...e2e92`) נשמר ולא נבנה מחדש. אין קבצי מפתח/`local.properties`/`.git` בעותקים הבנויים.
- אימות checksum: `sha256sum` של ה־AAR ששימש לבנייה תואם ל־`a7fce0bd...15e343`; `gradle/verification-metadata.xml` מצמיד את התלויות ל־SHA-256. הבדיקות הסינתטיות מריצות `keytool` מקומי בזמן ריצה לתעודות בדיקה בלבד; אין סודות/מפתחות במאגר.
- **לא בוצעו:** התקנה/הרצה במכשיר או אמולטור, בדיקת AndroidKeyStore/ABI/קודק בפועל ב־LEAP-S1/MIBOX4, חיבור ל־hub חי/HTTPS/mTLS אמיתי, הפעלת Safari sender או לכידה, בדיקת רשת ביתית, בדיקות S1/S2/QA10, בדיקת שמע/DRM/מסך מוגן. כל אלה נשארים פערים פתוחים ואין לטעון תמיכה לפני מדידה.

## רישוי והודעות

ה־AAR של `io.github.webrtc-sdk:android:150.7871.10` אינו כולל קבצי LICENSE/NOTICE; ה־POM מצהיר BSD-3-Clause ולמאגר העליון יש MIT + רישיונות WebRTC/רכיבי צד שלישי. **לא נארזו הודעות רישוי ב־APK ואין כאן חוות דעת משפטית**; לפני התקנה/הפצה יש לאמת מול הבעלים ולהוסיף הודעות מתאימות.

### סיבוב בזמן שידור
אם האייפון שולח תמונה על הצד בתוך מסגרת אנכית קבועה, לחיצה אחת על חץ ימינה בשלט מסובבת ב־90 מעלות עם כיוון השעון. חץ שמאלה מסובב בכיוון ההפוך. התמונה מותאמת למסך בלי חיתוך. לחיצה על החץ ההפוך מבטלת את הסיבוב. שינוי בכיוון המסגרת או בנתוני הסיבוב של המקור מאפס את התיקון, וכך גם שידור חדש. השלט משפיע רק על התצוגה בסטרימר בזמן שידור.
