# Masach Remote — תשתית צימוד TV 2.0

חבילה זו מספקת את שכבת הצימוד של הטלוויזיה לפי `contracts/README.md`, סכמות `contracts/v1` ו־SPEC T1–T4. היא אינה מכילה ממשק משתמש, חיבור WSS, שרת או קונסולה, ואינה נוגעת ב־Gradle או ב־`AndroidManifest`.

## גבול אמון ואבטחה

- התקשורת היא HTTPS מאומת בלבד. `ServerOrigin` דוחה `http`, userinfo, query/fragment, כתובות IP ו־`localhost`; שם השרת חייב להיות שם מאומת בבעלות הבעלים.
- `HttpsPairingTransport` משתמש ב־`HttpsURLConnection` עם אימות תעודה ו־hostname של המערכת, ללא redirect, ללא cache, עם קריאה חסומה בגודל ובזמן. אין `TrustManager` מסוכן, אין `HostnameVerifier` שמאשר הכל ואין עקיפת אזהרת תעודה.
- כל תשובת הצלחה חייבת `Cache-Control: no-store`. תשובות נבדקות לפי הסכמה, סוג, זהות וזמנים; תוקף challenge/code/claim/מודל אישור חסום בזמן (`PairingConfig`, ברירת מחדל 120 שניות + סטיית שעון של 5 שניות לכל היותר). הארכה של תוקף ב־poll נדחית.
- ה־JWK הקנוני מכיל רק `kty`, `crv`, `x`, `y`; שדה `d` או שדות נוספים נדחים. החתימה היא ES256 על טקסט קנוני UTF-8, שורה לכל שדה, ללא שורה ריקה בסוף:
  ```
  masach-pairing-claim-v1
  <challengeId>
  <nonce>
  <purpose>
  <code>
  ```
  החתימה נשלחת כ־raw `R||S` של 64 בייט, base64url ללא padding (86 תווים).
- `pollSecret`, קודים, מפתחות והודעות שרת גולמיות אינם נרשמים ואינם מופיעים בהודעות שגיאה או ב־`toString`. הודעות השגיאה לקבועות בעברית דרך `PairingFailureReason.hebrewMessage`.

## מפתח Keystore ואחסון מקומי

- `AndroidKeystorePairingKeyStore` מייצר מפתח EC P-256 ב־`AndroidKeyStore` (`PURPOSE_SIGN`, `SHA256`, `secp256r1`), API 28–34. המפתח הפרטי אינו יוצא מהמכשיר; נשמר רק מפתח ציבורי JWK ופרטי הצימוד.
- `AndroidPairingStorage` שומר JSON ב־`noBackupFilesDir/remote/pairing/identity.json` עם הרשאות owner-only (0600 ב־`FilePairingStorage`). אין מפתח פרטי בקובץ ואין סודות בו.
- `TvPairingRepository` הוא נקודת הכניסה לניהול מחזור החיים: שמירה אחרי אימות, טעינה מחדש עם אימות שרשרת ותוקף מול השעון המוזרק, חידוש, ביטול וניתוק.

## זרימת צימוד TV (אישור בקונסולה)

```kotlin
val origin = ServerOrigin.parse("https://hub.example.com")
val transport = HttpsPairingTransport(origin, PairingConfig()) // ללא mTLS לפני צימוד
val client = TvPairingClient(transport, clock, config)
val repository = TvPairingRepository(AndroidPairingStorage(context), AndroidKeystorePairingKeyStore(), clock)

val key = repository.createPendingKey()
val challenge = client.requestChallenge(PairingPurpose.TV_CLAIM)
val pending = client.claimTv(code, challenge, key, tvInfo)
// להציג למנהל/UI את verificationNumber; להמתין לאישור בקונסולה המקומית
val result = client.pollTvClaim(pending, key)
when (result) {
    is TvClaimPollResult.Pending -> // להמשיך polling מוגבל בזמן
    is TvClaimPollResult.Approved -> repository.completeEnrollment(origin, key, result.enrollment)
    is TvClaimPollResult.Rejected -> // לא ניתנה הרשאה
    is TvClaimPollResult.Expired -> // לבקש קוד חדש
    is TvClaimPollResult.Consumed -> // יש לצמד מחדש
}
```

- `/v1/pairings/claims/{claimId}/status` שולח את `pollSecret` רק בגוף JSON, לעולם לא ב־URL.
- אישור מתקבל רק אחרי בדיקת שרשרת התעודות: חתימות leaf→CA, תקיפות תעודות בשעון המוזרק, הרחבות clientAuth, איסור leaf שהוא CA, התאמת טביעת SHA-256 וזמני `notBefore/notAfter`, והתאמת מפתח leaf למפתח ה־Keystore שסיפק את ההוכחה. אפשר להעביר שורשי CA מוצמדים ל־`TvEnrollmentVerifier(trustedRootsPem = ...)`; ללא שורשים מוצמדים נבדקת השרשרת פנימית מעל ערוץ HTTPS מאומת (בחירת ה־CA עדיין פתוחה בחוזה).

## חידוש, התאוששות, ביטול וניתוק

החוזה המעודכן (`contracts/RENEWAL.md`, `contracts/v1`) מחייב domain נפרד לחידוש:

- `PairingPurpose.TV_RENEWAL` (`"tv_renewal"`) קיים רק ל־challenge בחידוש; `/v1/pairings/challenges` נשאר לצימוד בלבד (`tv_claim`/`browser_claim`) והלקוח מסרב לשלוח אליו `tv_renewal`.
- ה־challenge נלקח ב־`POST /v1/tv/certificates/renewal-challenges` בערוץ mTLS עם `{"protocolVersion":"1.0","purpose":"tv_renewal"}`. התשובה חייבת `deviceId`, `roomId` ו־`authCertificateFingerprintSha256` התואמים ל־`TvClientIdentity` הנוכחי, nonce של 32 בייט ותוקף חסום (עד 120 שנ׳ + סטיית שעון). `TvRenewalChallenge` נבדק גם לפני השימוש ב־`renewCertificate`.
- ההוכחה נחתמת במפתח החדש על התמליל המופרד:
  ```
  masach-tv-certificate-renewal-v1
  <challengeId>
  <nonce>
  tv_renewal
  <deviceId>
  <roomId>
  <authCertificateFingerprintSha256>
  <newPublicKeyThumbprintSha256>
  ```
  (`PairingProofTranscript.renewal`, ללא שורה ריקה/קוד, עם thumbprint RFC 7638 של ה־JWK החדש). אפס שימוש ב־`canonical(... code="")` או ב־`tv_claim` לחידוש.
- זרימה מומלצת (אותו API ציבורי קיים ל־UI, בתוספת overloads):
  ```kotlin
  val identity = repository.createMtlsIdentity()
  val mtlsTransport = HttpsPairingTransport(identity.serverOrigin, config, identity.keyManager)
  val renewalClient = TvPairingClient(mtlsTransport, clock, config, verifier)
  val updated = repository.renewCurrent(renewalClient, mtlsTransport)
  ```
  או בשלבים: `repository.createPendingKey()` ← `renewalClient.requestRenewalChallenge(identity)` ← `renewalClient.renewCertificate(identity, newKey, challenge)` ← `repository.completeRenewal(newKey, enrollment)`.
- סיבוב מקומי: השמירה ל־`identity.json` היא temp + `fsync` + החלפה אטומית (כשמותר) לפני מחיקת המפתח/רשומה הישנים. כשל אימות, שמירה, רשת או תשובה אבודה משאיר את הרשומה והמפתח הישנים, מוחק את מפתח ה־challenge הממתין ואינו חוזר על challenge שנצרך; `renewCurrent` מבקש challenge חדש ומפתח חדש בניסיון הבא.
- התאוששות מוגבלת: אחרי שהשרת סיבב תעודה, התעודה הישנה מתקבלת רק בנתיבי החידוש עד `min(300 שנ׳, notAfter)`; ניסיון חוזר בתוך החלון עם זיהוי ה־mTLS הישן משלים סיבוב. אם השרת מחזיר 401 `session_expired`/`unauthenticated` לזיהוי הישן, `renewCurrent` מנקה את הצימוד המקומי (מפתח + רשומה) ודורש צימוד מחדש מהקונסולה עם `deviceId` חדש. 401 `pairing_failed` ממופה ל־`RENEWAL_FAILED` בעברית בלי לחשוף סודות.
- `completeRenewal` דוחה שינוי `deviceId`/`roomId` או מפתח לא תואם ומשליך את המפתח הממתין; המפתח הישן נמחק רק לאחר שהרשומה החדשה נשמרה.
- איבוד מפתח מזוהה ב־`loadCurrentOrNull()`: הרשומה המקומית נמחקת ומוחזר `KEY_LOST`, מה שמחייב צימוד חדש עם `deviceId` חדש.
- `repository.unpair()` ו־`repository.handleServerRevocation()` מוחקים את מפתח ה־Keystore ואת הרשומה המקומית; `createMtlsIdentity()` נכשל אחר כך עד לצימוד חדש. מסך הבית אינו נפגע.
- אין כאן קריאה לקונסולה המקומית (`/v1/console/*`) ואין מאזין רשת בקונסולה; הטלוויזיה בודקת את הסטטוס בלבד. בקשות הקונסולה שייכות לשרת/קונסולה המקומית ואינן נחשפות ברשת.

## צימוד דפדפן, קוד זמני ואישור פיזי

```kotlin
val sessions = TvPairingSessions(tvMtlsTransport, clock, config, approvalHost)
val session = sessions.createSession(PairingRole.FAMILY_REMOTE) // קוד 8 ספרות, אימות 6 ספרות, fixedUrl קבוע
val status = sessions.getSessionStatus(session) // GET mTLS, authoritative
status.claims.forEach { claim ->
    // לפני פתיחת החלון: approvalHost.onApprovalModalOpened("pairing") עוצר ומנקה תור פקודות
    sessions.presentForPhysicalApproval(session, claim)
    // רק מאירוע שלט פיזי: OK או Back
    sessions.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK)   // או PhysicalRemoteEvent.BACK
}
```

- `fixedUrl` חייב להיות `https://<host>/pair` בדיוק, ללא query, fragment, userinfo או סוד. QR יכיל את הכתובת הקבועה בלבד.
- `getSessionStatus` מאמת שהסשן פתוח, שהחדר/תפקיד/מספר ההתאמה תואמים לסשן, שכל claim הוא `pending_physical_approval`, ושלא עברו תוקפים. claim שפג אינו מוצג.
- `presentForPhysicalApproval` קורא ל־`PairingApprovalHost.onApprovalModalOpened` **לפני** שהמודל מקבל מקלדת; על הממשק להעביר במקביל את מצב הטלוויזיה ל־`foreground:"approval_modal"`, `remote.status:"approval_modal"`, `acceptingCommands:false`, `localApproval.active:true`, ולנקות את תור השליטה. `onApprovalModalClosed(kind, outcome)` נקרא בסגירה (`approved/rejected/expired/dismissed/failed`).
- `PhysicalRemoteEvent` הוא המחלקה היחידה שמייצגת לחיצה פיזית; הבנאי שלה פרטי ורק `OK`/`BACK` קיימים. אין שום נתיב רשת או פקודה שיכול לייצר אותו או להעביר `verificationNumber`/`physicalRemoteConfirmed` ישירות.
- `onPhysicalRemoteEvent` הוא **הנתיב היחיד** ששולח `POST /v1/tv/pairing-claims/{claimId}/decision` בערוץ mTLS, עם `physicalRemoteConfirmed:true` ו־`approvalChannel:"physical_remote_local_modal"`, ומשתמש במספר ההתאמה מהמצב הפעיל. הוא אינו זמין כשהמודל סגור/פג/נדחה. כשל שליחה סוגר את המודל ומונע ניסיון חוזר אוטומטי.
- תוקף המודל הוא המינימום בין תוקף ה־claim, תוקף הסשן ותוקף `PairingConfig.localApprovalWindow` (ברירת מחדל 120 שניות). `expireIfNeeded()`/`physicalApprovalState` סוגרים מודל שפג.

## שילוב עתידי עם WSS

`TvPairingRepository.createMtlsIdentity()` מחזיר `TvClientIdentity` הכולל `deviceId`, `roomId`, `serverOrigin`, שרשרת PEM, טביעת SHA-256, `keyAlias` ו־`keyManager`. `TvClientIdentity.createMtlsSslContext()` יוצר `SSLContext` עם תעודת הלקוח מה־Keystore ועם trust store ו־hostname verification של המערכת בלבד. חיבור ה־WSS היוצא (`wss://<host>/v1/tv`) ישולב מעל זהות זו, עם אימות TLS לשם המקורי וללא עקיפת תעודה. תעודה שפגה או בוטלה חוסמת את יצירת הזהות.

## דגמים וכלים

- `PairingCrypto.kt` — base64url, ES256 DER↔raw, JWK קנוני, transcript, PEM.
- `PairingTransport.kt` — `ServerOrigin`, `PairingTransport`, `HttpsPairingTransport`, מיפוי שגיאות בטוח.
- `TvPairingClient.kt` — challenge, claim, poll, `requestRenewalChallenge`/`renewCertificate` ו־`PairingClaimPayloads`.
- `PairingIdentity.kt` — אימות שרשרת תעודות והצמדת מפתח.
- `TvPairingSessions.kt` — יצירת סשן דפדפן, סטטוס ומכונת אישור פיזי.
- `TvPairingStorage.kt` / `AndroidPairingKeyStore.kt` — אחסון, Keystore, repository ו־mTLS.
- בדיקות סינתטיות מקומיות תחת `app/src/test/java/.../remote/pairing/` מייצרות PKI זמני עם `keytool`‏ JDK בזמן ריצה ומריצות גם בדיקות התאמה מול `contracts/v1/fixtures/protocol-cases.json` ומול `hub` מקומי מבודד על loopback עם אמון זמני בלבד (constructor פנימי לבדיקות; ה־constructor הציבורי ממשיך להשתמש ב־trust store ו־hostname verification של המערכת); אין מפתחות, תעודות או סודות במאגר.

## פערים פתוחים בחוזה (לתיאום מול ה־hub)

1. **זהות CA:** תוקף תעודות TV, חלון חידוש וזהות ה־CA פתוחים ב־`contracts/README.md`. `TvEnrollmentVerifier` תומך בשורשי CA מוצמדים; כברירת מחדל נבדקת שרשרת פנימית מעל HTTPS מאומת.
2. **זמן המתנה לאישור פיזי:** SPEC אינו קובע timeout למודל; המימוש מגביל ל־120 שניות כברירת מחדל (ניתן להקטין דרך `PairingConfig.localApprovalWindow`, לא להגדיל מעל 120).
3. **קונסולת השרת:** נתיבי `/v1/console/*` מוגנים ב־`X-Masach-Console-Session` ומקומיים בלבד; הם אינם ממומשים בחבילת הטלוויזיה ואין כאן מאזין רשת.
4. **חידוש (נפתר בחוזה):** `tv_claim` + שורת `code` ריקה הוחלפו ב־`tv_renewal`, ב־endpoint ייעודי ב־mTLS, בתמליל מופרד עם שבעה שדות ובכבילת device/room/certificate/new-key. הלקוח, הסיבוב וההתאוששות המוגבלת מיושרים ל־`contracts/RENEWAL.md` ול־`hub`; נדרשת עדיין הכרעה תפעולית על תוקף התעודה וחלון החידוש היזום מול השרת.
