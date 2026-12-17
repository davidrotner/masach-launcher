# חוזה אימות עדכוני TV חתומים (R2a)

עודכן: 16.12.2026 · תשתית אימות בלבד, לא מחווטת עדיין לממשק, להורדה או להתקנה. ראה [SPEC](SPEC.md) סעיף R2a ו־[מחקר ההפצה](research/release.md).

## 1. גבול האחריות

המודול `io.github.davidrotner.masach.update.verification` בודק חתימת RSA על מסמך גרסה (metadata) של הפצת TV יציבה, ואז בודק את כל השדות לפי החוזה שלהלן. הוא לא מוריד קבצים, לא ניגש לרשת, לא מתקין, לא שומר העדפות ולא מייצר מפתחות. הוא גם לא מאמת את קובץ ה־APK עצמו: בדיקת הגודל, ה־SHA-256, החבילה, הגרסה ותעודת החתימה של ה־APK שייכת למוריד ולמחבר האפליקציה.

אין במודול מפתח ייצור מוטמע, מפתח פרטי, סיסמה או אישור. האפליקציה חייבת להזריק `UpdateTrustAnchor` מפורש. אם אין עוגן, האימות נדחה.

## 2. קבצים בהפצה

לכל תגית TV יציבה בפורמט `tv-v<versionName>` במאגר `davidrotner/masach-launcher`:

| קובץ | תוכן |
|---|---|
| `Masach-<versionName>.apk` | קובץ ה־APK החתום |
| `Masach-<versionName>.update.json` | מסמך ה־metadata המדויק, UTF-8/ASCII |
| `Masach-<versionName>.update.sig` | חתימת RSA גולמית (detached) על הבתים המדויקים של קובץ ה־JSON |

החתימה היא על הבתים המדויקים של קובץ ה־JSON כפי שהופץ. אין לבנות מחדש, לעצב מחדש או לשנות רווחים לפני האימות.

## 3. שדות החוזה

כל 14 השדות חובה. אסור שדה נוסף, חסר או כפול.

| שדה | סוג | כלל |
|---|---|---|
| `schema` | מספר שלם | בדיוק `1` |
| `product` | מחרוזת | בדיוק `tv` |
| `package` | מחרוזת | בדיוק `io.github.davidrotner.masach`; החבילה `.debug` נדחית |
| `channel` | מחרוזת | בדיוק `stable`; `beta` או ערוץ אחר נדחים |
| `versionCode` | מספר שלם | `1..2100000000`, וחייב להיות גדול מ־`installedVersionCode`; קוד שווה או נמוך נדחה (rollback) |
| `versionName` | מחרוזת | SemVer יציב בדיוק `X.Y.Z`, שלושה רכיבים מספריים `0..999999999` בלי אפסים מובילים, בלי `-prerelease` או `+build` |
| `minApi` | מספר שלם | `28..34`, וגם לא גבוה מ־`deviceApi` של המכשיר |
| `sizeBytes` | מספר שלם | `1..67108864` (64 MiB) |
| `sha256` | מחרוזת | 64 תווים הקס־קטנים `[0-9a-f]` של ה־APK |
| `expiresAt` | מחרוזת | UTC מדויק `YYYY-MM-DDTHH:MM:SSZ`, תאריך ושעה חוקיים, וחייב להיות אחרי הזמן הנוכחי; שווה לזמן הנוכחי נדחה |
| `repository` | מחרוזת | בדיוק `davidrotner/masach-launcher` |
| `protocol` | מחרוזת | בדיוק `https` |
| `url` | מחרוזת | בדיוק `https://github.com/davidrotner/masach-launcher/releases/download/tv-v<versionName>/Masach-<versionName>.apk` |
| `keyId` | מחרוזת | `^[a-z0-9][a-z0-9-]{0,31}$`, וחייב להיות שווה ל־`keyId` של עוגן האמון |

### דוגמה למסמך metadata

דוגמה בלבד, לא הפצה אמיתית. החתימה אינה מוצגת:

```json
{"schema":1,"product":"tv","package":"io.github.davidrotner.masach","channel":"stable","versionCode":2,"versionName":"1.1.0","minApi":28,"sizeBytes":2120000,"sha256":"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","expiresAt":"2027-01-15T00:00:00Z","repository":"davidrotner/masach-launcher","protocol":"https","url":"https://github.com/davidrotner/masach-launcher/releases/download/tv-v1.1.0/Masach-1.1.0.apk","keyId":"tv-update-test-1"}
```

### צורת ה־JSON

- אובייקט JSON שטוח בלבד, ערכים מסוג מחרוזת או מספר שלם חיובי. אין מערכים, בוליאנים או `null`.
- ASCII בלבד: בתים `0x20..0x7E`. אין UTF-8 לא־ASCII, BOM, תווי בקרה, escapes או לוכסן הפוך במחרוזת.
- מספרים בספרות עשרוניות בלבד, בלי סימן מינוס, נקודה עשרונית, אקספוננט או אפסים מובילים. `0` בודד מותר מבחינת הפרסר וייפסל לפי כלל השדה.
- מחרוזת עד 512 תווים. קובץ ה־metadata עד 8192 בתים, כולל רווחים.
- מותר רווח לבן (`space`, טאב, LF, CR) בין טוקנים, וסדר השדות אינו קבוע. כולם עדיין חלק מהבתים החתומים.
- כל לקוי בצורה, שדה חסר/כפול/לא מוכר, סוג שגוי או טקסט לא תקין מוחזר כ־`MALFORMED_METADATA`.

## 4. חתימה ועוגן אמון

- האלגוריתם קבוע: `SHA256withRSA` (RSA PKCS#1 v1.5). אין לקרוא אלגוריתם מתוך ה־metadata או מהחתימה.
- מפתח האמון הוא RSA בגודל `2048..8192` סיביות עם מעריך ציבורי אי־זוגי גדול או שווה ל־3. מפתח חלש או שגוי נדחה.
- החתימה היא קובץ בינארי גולמי באורך מדויק של מודולוס המפתח בסיביות, כלומר 256 בתים למפתח 2048. אורך אחר נדחה ב־`INVALID_SIGNATURE_LENGTH`.
- עוגן האמון מוזרק דרך `UpdateTrustAnchor.fromPublicKey(keyId, publicKey)` או `UpdateTrustAnchor.fromSpkiDer(keyId, spkiDer)` (DER של SubjectPublicKeyInfo, עד 4096 בתים; מחזיר `null` אם לא תקין).
- `UpdateMetadataVerifier(trustAnchor = null)` נדחה תמיד ב־`MISSING_TRUST_ANCHOR`. אין מפתח ברירת מחדל.

## 5. API לאימות

```kotlin
val anchor: UpdateTrustAnchor = /* injected, fail closed if absent or invalid */
val verifier = UpdateMetadataVerifier(anchor)
val result = verifier.verify(
    metadataBytes = rawJsonBytes,
    signatureBytes = rawSigBytes,
    installedVersionCode = installedCode,
    deviceApi = Build.VERSION.SDK_INT,
    nowEpochSeconds = /* optional; defaults to current UTC seconds */,
)

when (result) {
    is UpdateVerificationResult.Verified -> use(result.metadata)
    is UpdateVerificationResult.Rejected -> handle(result.reason)
}
```

`VerifiedUpdateMetadata` מכיל את 14 השדות המאומתים. `UpdateVerificationResult.Rejected` מכיל `UpdateRejectionReason` בלבד, בלי metadata חלקי.

### בדיקת גרסה אחרונה (API נוסף, לא מחליף את `verify`)

לצורכי תצוגת סטטוס והחלטת "יש עדכון / מעודכן / נדחה" ב־R2a קיים API נוסף על אותו מאמת ואותה מימוש פנימי:

```kotlin
val latest = verifier.checkLatestRelease(
    metadataBytes = rawJsonBytes,
    signatureBytes = rawSigBytes,
    installedVersionCode = installedCode,
    installedVersionName = installedName,
    deviceApi = Build.VERSION.SDK_INT,
    installedArtifactSha256 = installedApkSha256, // nullable; lowercase 64 hex when available
    nowEpochSeconds = /* optional; defaults to current UTC seconds */,
)

when (latest) {
    is UpdateLatestReleaseResult.Newer -> showAvailable(latest.metadata)
    is UpdateLatestReleaseResult.Current -> showUpToDate(latest.metadata)
    is UpdateLatestReleaseResult.Rejected -> handle(latest.reason) // no metadata
}
```

- `Newer(metadata)`: כל בדיקות החוזה עברו, ו־`versionCode` גדול מ־`installedVersionCode`. ה־metadata מאומת במלואו, אך עדיין אינו התקנה.
- `Current(metadata)`: כל בדיקות החוזה עברו, `versionCode` שווה ל־`installedVersionCode`, `versionName` שווה בדיוק ל־`installedVersionName`, ואם `installedArtifactSha256` אינו `null` גם `metadata.sha256` שווה לו בדיוק. אם הגיבוב אינו זמין (`null`) ההכרעה "מעודכן" מסתמכת על קוד וגרסה זהים בלבד; מותר להעביר `null` רק כשאי אפשר לחשב גיבוב של ה־APK המותקן.
- `Rejected(reason)`: כל כשל אחר, בלי metadata חלקי. კודי גרסה קטנים מהמותקן מחזירים `VERSION_NOT_NEWER`; קוד שווה עם שם גרסה שונה מחזיר `INSTALLED_VERSION_NAME_MISMATCH`; קוד ושֵם תואמים עם גיבוב APK מותקן שאינו תואם (כולל ערך שאינו 64 hex קטני) מחזיר `INSTALLED_ARTIFACT_SHA256_MISMATCH`. שאר הסיבות זהות לטבלה שלעיל ולסדר שלהלן.

בניגוד ל־`verify`, שקודי גרסה שווים או קטנים מ־`installedVersionCode` נדחים בו מיד בשלב 7, `checkLatestRelease` מריץ את כל שלבי 1–11 (כולל חתימה, URL, שדות, תפוגה, API, `keyId` וזהות ה־metadata) לפני כל הכרעה בין `Newer`, `Current`, קוד ישן או אי־התאמת זהות/גיבוב. לכן metadata פגום או שפג תוקפו לעולם אינו מוחזר כ־`Current` או כ־`Newer`, גם אם הקוד והשם תואמים. לעולם אין להחזיר "מעודכן" על סמך קוד שווה בלבד או על סמך `Rejected`.

`UpdateMetadataVerifier.verify` המקורי נשאר ללא שינוי סמנטי: הוא ממשיך לדחות קוד שווה או נמוך ב־`VERSION_NOT_NEWER` ומשמש כנתיב ההתקנה/העדכון. אין להשתמש ב־`Current` כדי לאשר התקנה; התקנה דורשת `Verified`/`Newer` ואת בדיקות גודל, SHA-256, חבילה, גרסה ותעודת ה־APK לפי סעיף 7.

### סדר הבדיקה

1. `MISSING_TRUST_ANCHOR`
2. `METADATA_SIZE_INVALID` (ריק או מעל 8192 בתים)
3. `INVALID_SIGNATURE_LENGTH`
4. `INVALID_SIGNATURE` (החתימה נבדקת על הבתים המדויקים לפני כל פרסור)
5. `MALFORMED_METADATA` (פרסור, שדות חובה/מיותרים/כפולים וסוגים)
6. `UNSUPPORTED_SCHEMA`, `UNSUPPORTED_PRODUCT`, `UNSUPPORTED_PACKAGE`, `UNSUPPORTED_CHANNEL`, `UNSUPPORTED_REPOSITORY`, `UNSUPPORTED_PROTOCOL`
7. `INVALID_VERSION_NAME`, `INVALID_VERSION_CODE`, `VERSION_NOT_NEWER`
8. `INVALID_MIN_API`, `DEVICE_API_TOO_LOW`
9. `INVALID_SIZE`, `INVALID_SHA256`, `INVALID_KEY_ID`, `KEY_ID_MISMATCH`
10. `INVALID_EXPIRY`, `EXPIRED`
11. `INVALID_URL`

מסמך עם חתימה שגויה ופרסור פגום נדחה ב־`INVALID_SIGNATURE`, כי אין להשתמש אפילו בפרסור של metadata לפני אימות החתימה. כל כשל מחזיר דחייה ואינו מחזיר שדות לשימוש.

קבועים חשופים: `MAX_METADATA_BYTES = 8192`, `MAX_APK_BYTES = 67108864`, `MAX_VERSION_CODE = 2100000000`, `MIN_SUPPORTED_API = 28`, `MAX_SUPPORTED_API = 34`, `SIGNATURE_ALGORITHM = "SHA256withRSA"`.

## 6. בדיקות ותשתית מדגם

בדיקות היחידה מריצות זוג מפתחות RSA אפמרלי בזמן ריצה (2048 סיביות, `KeyPairGenerator`) ויוצרות ממנו `UpdateTrustAnchor`. אין בקוד או בריפו מפתח בדיקה קבוע, מפתח פרטי או סיסמה. תחת `app/src/test/java/io/github/davidrotner/masach/update/verification/`:

- `UpdateVerificationTestFixtures.kt` בונה JSON קנוני וחותם `SHA256withRSA` על הבתים המדויקים.
- `UpdateMetadataVerificationTest.kt` מכסה 20 בדיקות: metadata תקין, עוגן חסר/חלש/פגום, חתימה על בתים מדויקים ושינוי בתים, אימות חתימה לפני פרסור, מפתח אחר, אורך חתימה, `keyId`, זהות מוצר/חבילה/ערוץ/מאגר/פרוטוקול, SemVer יציב, rollback וקוד גרסה, `minApi` מול המכשיר, גודל APK, SHA-256, URL מדויק, תפוגה קפדנית, גבולות תקפים, מגבלת גודל metadata, רווחים וסדר שדות, ו־JSON פגום או לא בחוזה גם כשהוא חתום כחוק.
- `UpdateLatestReleaseCheckTest.kt` מכסה 13 בדיקות ל־`checkLatestRelease`: `Newer`, `Current` עם קוד/שם/גיבוב תואמים ובלי גיבוב, קוד שווה עם שם מותקן שונה (כולל קדימות על פני גיבוב שונה), גיבוב APK מותקן לא תואם או לא תקין, קוד ישן אחרי אימות מלא, חסימת `Current` מוקדם בפני חתימה פגומה/שינוי בתים/JSON פגום/זהות או שדות שגויים/API/מפתח/תפוגה/URL, עוגן חסר, ושמירה על כך ש־`verify` המקורי ממשיך לדחות קוד שווה או ישן ב־`VERSION_NOT_NEWER` גם כשהקוד השווה היה מועמד ל־`Current`.
- תאימות הפורמט הקנוני בין `scripts/update-metadata/update_metadata.py` ל־Kotlin נבדקת בכך שפלט `generate`/`sign` של ה־CLI (JSON ASCII קנוני לפי סדר השדות, חתימת RSA PKCS#1 v1.5 על הבתים המדויקים, URL ותפוגה) מועבר ישירות ל־`UpdateMetadataVerifier.verify` ול־`checkLatestRelease`; ה־CLI עצמו ממשיך לדחות קוד שווה או ישן ב־`VERSION_NOT_NEWER`.

הרצה ממוקדת:

```sh
JAVA_HOME=/tmp/opencode/jdk21/usr/lib/jvm/java-21-openjdk-amd64 \
SDK=/home/david/Android/Sdk ANDROID_HOME=/home/david/Android/Sdk ANDROID_SDK_ROOT=/home/david/Android/Sdk \
scripts/build-local.sh :app:testDebugUnitTest \
  --tests "io.github.davidrotner.masach.update.verification.UpdateMetadataVerificationTest" \
  --max-workers=1
```

הבדיקות רצות על JVM. הן לא בדקו התקנה או הרצה על API 28 או 34 בפועל; הקוד משתמש רק ב־Java Security הסטנדרטי (`java.security`, `java.time`) ובמחרוזות Kotlin ללא תלויות חדשות.

## 7. חובות הסוכנים הבאים

### מפרסם ההפצה

- לבנות APK חתום באותה תעודת חתימה מאושרת, לחשב `sizeBytes` ו־`sha256` מהקובץ המדויק, ולכתוב metadata לפי הטבלה. תגית: `tv-v<versionName>`; קבצים: APK, `.update.json`, `.update.sig`.
- לחתום על קובץ ה־JSON המדויק במפתח ה־metadata הפרטי מחוץ לריפו. המפתח הפרטי והסיסמה לא נכנסים לריפו, לאפליקציה, ל־Release או ליומנים.
- למסור בנפרד את המפתח הציבורי (SPKI DER) ואת ה־`keyId` לחיווט האפליקציה. אין להמציא או לייצר מפתח ייצור בסבב הזה.
- לעדכן `expiresAt` לפי מדיניות שחרור מאושרת. אין להאריך תוקף של metadata קיים בלי חתימה חדשה.

### מוריד ומתקין

- לקבל את קובץ ה־metadata והחתימה ממאגר GitHub הרשמי ומתגית TV יציבה בלבד, דרך HTTPS. לשמור את הבתים המדויקים שהורדו ולא לעצב אותם מחדש.
- להעבירם ל־`UpdateMetadataVerifier` עם `installedVersionCode` ו־`deviceApi` אמיתיים. רק אחרי `Verified` מותר להשתמש ב־`url`, בגודל ובגיבוב.
- להוריד את ה־APK רק מה־URL המדויק שאומת, לאמת גודל בבתים ו־SHA-256 מלא של הקובץ שהורד, ואז לבדוק חבילה, `versionCode`, `versionName`, `minSdk` ותעודת חתימת APK מול העוגן המאושר של האפליקציה. אי התאמה או חריגה בגודל/מקום/רשת עוצרת לפני התקנה.
- לא להתקין בשקט. אישור מקומי בשלט נדרש, ואין להציג הצלחת עדכון לפני דיווח קוד הגרסה המותקן החדש.

### ממשק

- להציג גרסה, גודל ותאריך תפוגה רק מתוך `VerifiedUpdateMetadata` שהוחזר אחרי אימות. במצב `Rejected` לא להשתמש בשדות כלשהם ולא להציג "מעודכן". "מעודכן" יוצג רק עבור `UpdateLatestReleaseResult.Current` שאומת במלואו (קוד וגרסה זהים, והתאמת גיבוב APK מותקן כשזמין); `Newer` אינו "מעודכן" עד התקנה ודיווח קוד הגרסה החדש, וקוד שווה עם שם או גיבוב שונים נדחה ואינו "מעודכן".
- להבדיל בין "קיימת גרסה מאומתת" לבין "הגרסה הותקנה": רק דיווח קוד גרסה מותקן גבוה יותר מאשר הצלחה. להציג כשל רשת/אימות כ"הבדיקה לא הושלמה" עם ניסיון חוזר.

## 8. החלטות פתוחות

1. **מפתח חתימת metadata לייצור:** עדיין לא נוצר ולא הוקצה. הבעלים צריך לבחור אם זה מפתח נפרד ממפתח חתימת ה־APK, אורך מפתח (לפחות 2048, מומלץ 3072), אחסון וגיבוי מחוץ למכשיר, ומי מחזיק בו.
2. **הזרקת עוגן האמון:** חיווט האפליקציה טרם בוצע. יש להזריק SPKI DER ו־`keyId` מאושרים ולסרב לעדכונים אם הם חסרים או פגומים. תעודת חתימת ה־APK (`c7b6f849...`) נפרדת מעוגן ה־metadata ואינה מוטמעת במודול הזה.
3. **מדיניות תוקף ושחרור:** משך התוקף של metadata, ערוץ `stable` בלבד, ואישור פרסום התגית הראשונה עדיין דורשים החלטת בעלים. החלפת מפתח עתידית תחייב בנייה חדשה עם עוגן חדש; metadata חתום אינו יכול להחליף מפתח בעצמו.
4. **אימות מכשיר:** נדרשת הרצה על API 28 ו־34 לאחר חיווט המוריד והממשק; הסבב הזה בדק קומפילציה ובדיקות JVM בלבד.
