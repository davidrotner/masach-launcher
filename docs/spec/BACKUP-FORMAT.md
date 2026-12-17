# פורמט גיבוי מקומי מוצפן — Masach Launcher (SPEC P3)

**סכמה:** `masach.backup.profile` · **גרסת סכמה:** `1` · **גרסת מעטפת:** `1`
**מימוש:** `app/src/main/java/io/github/davidrotner/masach/backup/`
**בדיקות:** `app/src/test/java/io/github/davidrotner/masach/backup/BackupCodecTest.kt`

המסמך מגדיר את קובץ הגיבוי הבינארי שיוצר ומפענח `BackupCodec`. זהו קודק בלבד: הוא אינו כותב קבצים, אינו נוגע ב־`Settings`, אינו מציג ממשק ואינו מבצע שחזור או צימוד. המתאם ל־P2 אחראי על מיפוי הפרופיל, בחירת קובץ בתיקייה מבוקרת, תצוגה מקדימה, החלפה אטומית ושמירה על מצב קודם בכישלון.

## 1. מה מותר ומה אסור בקובץ

המטען המוצפן מכיל רשימת שדות סגורה (allowlist) בלבד:

| שדה | משמעות | מגבלות |
|---|---|---|
| `schema` / `schemaVersion` | זיהוי וגרסת סכמה | בדיוק `masach.backup.profile` וגרסה `1` |
| `exportedAt` | מועד הייצוא | שניות שלמות מ־UTC, טווח `1970-01-01T00:00:00Z` עד `9999-12-31T23:59:59Z` |
| `sourceVersionName` | שם גרסת המקור (SemVer) | ASCII, אורך 1–64, תבנית SemVer של הפרויקט |
| `sourceVersionCode` | קוד גרסת המקור | מספר שלם `1..2,100,000,000` |
| `wallpaperId` | מזהה רקע יציב | `[a-z0-9][a-z0-9._-]{0,63}` |
| `motionEnabled` | מצב תנועה | `0` או `1` |
| `nickname` | כינוי מקומי | מחרוזת UTF-8 תקנית, ללא תווי בקרה, ללא רווחים בתחילה/בסוף, עד 32 נקודות קוד ועד 128 בתים; ריק מותר |
| `selectionMode` + `selectedPackages` | בחירת אפליקציות מפורשת | `0 = all` (רשימה ריקה בלבד) או `1 = selected` (קבוצה ייחודית, ממוינת לפי בתים, עד 512 חבילות; קבוצה ריקה מותרת ומשמרת מצב "כל האפליקציות הוסרו") |
| `order` | סדר תצוגה | עד 512 שמות חבילות ייחודיים, הסדר נשמר כפי שהוזן |
| `personalWallpaper` | תמונת רקע אישית אופציונלית | `null` כברירת מחדל; אם נכללת: 1 עד 25 MiB (`26,214,400` בתים) של בתים גולמיים. נכללת רק אם המתאם בחר במפורש להעביר אותה |

שם חבילה תקין: ASCII באורך 1–255, כל מקטע מתחיל באות אנגלית:
`^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)*$`.
שמות החבילות ב־`selectedPackages` נכתבים ממוינים בסדר עולה קנוני; פענוח דוחה כפילויות או סדר לא עולה.

**לא נכללים ואין להם שדות בפורמט:** היסטוריית שימוש או אפליקציות אחרונות (`recent`), נתוני שימוש, הרשאות מערכת, מזהי אישור/צימוד, מפתחות או מפתחות Keystore, כתובות רשת, שם חדר, מזהי שרת, סיסמאות או טוקנים. אין שדות הרחבה בגרסה 1: בתים נוספים אחרי המטען או אחרי הקובץ נדחים.

`nickname` אינו מנוקה בשקט בעת פענוח או הצפנה. המתאם חייב לספק את הערך המנורמל של P1 (אותו כלל של `HebrewDate.cleanNickname`); ערך עם תו בקרה, רווח בקצה או יותר מ־32 נקודות קוד נדחה כ־`INVALID_FIELD`. ערך ריק שומר על ברכה כללית.

## 2. מעטפת הקובץ

כל המספרים ב־big-endian. אורך הכותרת הקבוע: **49 בתים**.

| היסט | אורך | שדה | ערך/מגבלה |
|---:|---:|---|---|
| 0 | 8 | `magic` | הבתים `4D 53 43 48 42 41 4B 00` (`MSCHBAK\0`) |
| 8 | 1 | `envelopeVersion` | `1`; אחרת `UNSUPPORTED_FORMAT_VERSION` |
| 9 | 1 | `kdfId` | `1` = PBKDF2-HMAC-SHA256; אחרת `UNSUPPORTED_ALGORITHM` |
| 10 | 1 | `cipherId` | `1` = AES-256-GCM; אחרת `UNSUPPORTED_ALGORITHM` |
| 11 | 4 | `iterations` | `u32`; יצירה: `210,000`; פענוח מקבל `100,000..1,000,000` |
| 15 | 1 | `saltLength` | חייב להיות `16` |
| 16 | 16 | `salt` | 16 בתים אקראיים (`SecureRandom`) לכל הצפנה |
| 32 | 1 | `nonceLength` | חייב להיות `12` |
| 33 | 12 | `nonce` | 12 בתים אקראיים (`SecureRandom`) לכל הצפנה |
| 45 | 4 | `ciphertextLength` | `u32`; כולל תג GCM של 16 בתים |
| 49 | `ciphertextLength` | `ciphertext || tag` | טקסט צופן AES-GCM (16 בתים אחרונים = תג אימות 128 סיביות) |

האורך הכולל חייב להיות בדיוק `49 + ciphertextLength`, לא קטן מ־`49 + 16` ולא גדול מ־`27 MiB` (`28,311,552` בתים, `BackupFormat.MAX_FILE_BYTES`). אי התאמה או חריגה נדחים כ־`UNSUPPORTED_SIZE`; כותרת קצרה, קסם שגוי, אורכי salt/nonce שגויים או מבנה פגום נדחים לפני גזירת מפתח.

### הצפנה ואימות

1. סיסמה מומרת ל־UTF-8 לפי הנקודות בקוד של `CharArray` שהתקבל (ללא נרמול Unicode), באורך 1–1024 בתים; מערך ריק, מערך ארוך מדי או UTF-16 לא תקני נדחים.
2. מפתח 256 סיביות נגזר ב־`PBKDF2WithHmacSHA256` (RFC 8018) עם ה־salt והמספר ב־`iterations`. הווקטור הסטנדרטי נבדק בבדיקה `kdfMatchesStandardPbkdf2HmacSha256Utf8Vectors`.
3. הצפנה: `AES/GCM/NoPadding`, מפתח 256 סיביות, תג 128 סיביות, nonce 96 סיביות, ללא כותרת גלויה נוספת.
4. **כל 49 בתי הכותרת** (`magic` עד `ciphertextLength` כולל) מוזנים כ־AAD, כך שכל שינוי בפרמטרים או בגבולות נכשל באימות.
5. salt ו־nonce חדשים נוצרים מחדש בכל `encrypt`; לכן שני קבצים של אותו פרופיל ואותה סיסמה אינם זהים.
6. סיסמה שגויה, שינוי בבית בכותרת המאומתת, בטקסט הצופן או בתג, או אי התאמה בין הכותרת לגוף — כולם נכשלים סגור עם `AUTHENTICATION_FAILED` ואין הבחנה בין סיסמה שגויה לזיוף. לא מוחזר מסמך חלקי.

## 3. מטען המוצפן (schema 1)

המטען הוא בינארי קנוני, גם הוא big-endian, ללא דחיסה וללא שדות אופציונליים בלתי מוכרים. כל מחרוזת מפוענחת כ־UTF-8 תקני (strict decoder); מחרוזות ASCII נבדקות גם לפי התבנית שלהן.

| סדר | שדה | קידוד |
|---:|---|---|
| 1 | `schema` | `u8` אורך + בתי UTF-8; חייב להיות `masach.backup.profile` (אורך 21). אחרת `UNKNOWN_SCHEMA` |
| 2 | `schemaVersion` | `u16` = `1`; אחרת `UNSUPPORTED_SCHEMA_VERSION` |
| 3 | `exportedAt` | `i64` שניות UTC מאז epoch; טווח כשבסעיף 1 |
| 4 | `sourceVersionName` | `u8` אורך + בתי UTF-8/ASCII (1–64) |
| 5 | `sourceVersionCode` | `u32` (`1..2,100,000,000`) |
| 6 | `wallpaperId` | `u8` אורך + בתי ASCII (1–64) |
| 7 | `motionEnabled` | `u8`: `0` או `1` |
| 8 | `nickname` | `u16` אורך + בתי UTF-8 (0–128) |
| 9 | `selectionMode` | `u8`: `0 = all`, `1 = selected`; אחרת `INVALID_FIELD` |
| 10 | `selectedCount` | `u16` (0–512); במצב `all` חייב `0` |
| 11 | `selectedPackages[selectedCount]` | לכל חבילה: `u16` אורך + בתי ASCII; ייחודיות וממוינות עולה |
| 12 | `orderCount` | `u16` (0–512) |
| 13 | `order[orderCount]` | לכל חבילה: `u16` אורך + בתי ASCII; ייחודיות, הסדר נשמר |
| 14 | `personalWallpaperPresent` | `u8`: `0` = אין, `1` = יש; אחרת `INVALID_FORMAT` |
| 15 | `personalWallpaperLength` + בתים | רק אם קיים: `u32` (1–26,214,400) + בתים גולמיים |
| 16 | סוף | חייב להיות מיצוי מדויק של המטען; בתים נוספים = `INVALID_FORMAT` |

הקודק אינו מפענח תמונה, אינו בודק ממדי תמונה או סוג MIME ואינו מבצע המרה. הוא מגביל רק את גודל הבלוב; המתאם/שכבת השחזור אחראים על אימות תמונה ובחירה מפורשת של הכללתה.

### קודי כשל

כל דחייה זורקת `BackupFormatException` עם `failure` מתוך `BackupFailure`:

| קוד | מתי |
|---|---|
| `INVALID_FIELD` | שדה מחוץ למגבלות/תבנית, ערך דגל לא חוקי, סדר נבחר לא קנוני, כפילות בסדר, סיסמה ריקה/ארוכה/לא תקנית, טווח iterations לא חוקי |
| `UNSUPPORTED_SIZE` | קובץ מעל 27 MiB, אורך טקסט צופן לא תואם/קצר מדי/חסר/עודף, יותר מ־512 חבילות נבחרות או סדר, תמונת רקע מעל 25 MiB |
| `INVALID_FORMAT` | קסם שגוי, כותרת קצרה, אורכי salt/nonce שגויים, UTF-8 פגום, חוסר בתים במטען, דגל נוכחות לא חוקי, בתים עודפים |
| `UNSUPPORTED_FORMAT_VERSION` | גרסת מעטפת שונה מ־1 |
| `UNSUPPORTED_ALGORITHM` | `kdfId` או `cipherId` לא מוכרים |
| `AUTHENTICATION_FAILED` | סיסמה שגויה או כל זיוף/שינוי באימות GCM |
| `UNKNOWN_SCHEMA` | מזהה הסכמה שפוענח שונה מ־`masach.backup.profile` |
| `UNSUPPORTED_SCHEMA_VERSION` | גרסת סכמה שפוענחה שונה מ־1, או גרסת סכמה לא נתמכת ביצירה |
| `CRYPTO_UNAVAILABLE` | פרימיטיב JCA חסר או כשל הצפנה בלתי צפוי |

## 4. API ושימוש במתאם P2

```kotlin
object BackupCodec {
    fun encrypt(document: BackupDocument, password: CharArray): ByteArray
    fun decrypt(file: ByteArray, password: CharArray): BackupDocument
}
```

DTO עצמאי, ללא תלות ב־Android, ב־`Settings` או במודלים של הממשק:

```kotlin
data class BackupDocument(
    val exportedAt: java.time.Instant,
    val sourceVersionName: String,
    val sourceVersionCode: Int,
    val profile: BackupProfile,
    val schemaVersion: Int = BackupFormat.SCHEMA_VERSION,
)

data class BackupProfile(
    val wallpaperId: String,
    val motionEnabled: Boolean,
    val nickname: String,
    val selection: BackupAppSelection,
    val order: List<String> = emptyList(),
    val personalWallpaper: ByteArray? = null,
)

sealed interface BackupAppSelection {
    data object All : BackupAppSelection
    data class Selected(val packages: Set<String>) : BackupAppSelection
}
```

מיפוי עתידי מוצע ב־P2 (לא מיושם בקודק זה): `visiblePackages == null` → `All`, אחרת `Selected(set)`; `wallpaperIndex` → מזהה יציב מקטלוג הרקעים; `motionEnabled`, `nickname` מנורמל, `order`; `personalWallpaper` מועבר רק לפי בחירת הבעלים. `sourceVersionName`/`sourceVersionCode` מגיעים מ־`BuildConfig`/שכבת הגרסה. הקודק אינו קורא ואינו כותב קבצים; המתאם קורא קובץ בגודל מוגבל, מציג תצוגה מקדימה, בודק חבילות חסרות ומחליף פרופיל בפעולה אטומית. שחזור לעולם אינו מצמד טלפון. אין להעביר קובץ גיבוי דרך שרת או לשמור בו סיסמה.

**טיפול בסיסמה:** הקודק מקבל `CharArray`, אינו שומר אותה באובייקט, בקובץ, ביומנים או בהודעות שגיאה, מנקה את עותק ה־`PBEKeySpec` ואת מפתח ה־AES הזמני. המערך של הקורא נשאר בבעלותו ויש לאפס אותו לאחר השימוש. אין מטמון מפתחות ואין שמירת סיסמה ב־SharedPreferences או בשרת.

**אבטחה ותאימות:** `BackupPayloadCodec` בודק תחילה את כל השדות והמגבלות לפני הצפנה; `decrypt` בודק גודל וכותרת לפני KDF, מאמת GCM על הכותרת והגוף ורק אז מפענח סכמה ושדות. כל כשל זורק חריגה ואינו מחזיר תוצאה חלקית. השימוש בפרימיטיבים הסטנדרטיים `PBKDF2WithHmacSHA256`, `AES/GCM/NoPadding`, `SecureRandom` ו־`GCMParameterSpec` זמין ב־Android API 28 ואילך (ונבדק גם כ־JVM טהור). אין תלויות חיצוניות, אין דחיסה, ואין גישה לרשת או למכשיר.

## 5. מגבלות הידועות בשלב זה

- זהו קודק בלבד. אין כאן ממשק, העדפות, מתאם P2, כתיבת קובץ, תיקייה מבוקרת, תצוגה מקדימה, החלפה אטומית, שחזור בפועל או צימוד — אלה באחריות סבב האינטגרציה.
- אין אימות תוכן/ממדים של תמונת הרקע האישית; יש להעביר לבלוב מוגבל ולאמת אותו בשכבת התצוגה/שחזור.
- אין נרמול כינוי או מיפוי אינדקס רקע לקודק; הוא דוחה קלט לא מנורמל/allowed ולא ממיר בשקט. המתאם חייב לספק ערכים מנורמלים ומזהים יציבים.
- אי אפשר להבחין בין סיסמה שגויה לבין זיוף (בכוונה); שתיהן `AUTHENTICATION_FAILED`.
- אין תמיכה בגרסאות עתידיות, בשדות לא מוכרים או בהגירת גרסאות. כל שינוי פורמט מחייב גרסת מעטפת/סכמה חדשה ומפענח תואם; גרסה לא מוכרת נדחית.
- התאריך נשמר בשניות שלמות; `Instant` עם ננו־שניות נדחה ואינו נחתך בשקט.
- לא בוצעו בדיקות מכשיר, Gradle מלא או בדיקת אבטחת פלטפורמה ב־Android; האימות בשלב זה הוא בדיקות JVM אופליין סינתטיות בלבד.
