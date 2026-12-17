# בדיקות הפצה מקומיות ו־CI לגרסה 1.1

**עודכן:** 16.12.2026 · שלב 1.1 · [המפרט](SPEC.md) · [שחזור חתימה](SIGNING-RECOVERY.md) · [ביקורת נכסים](ASSET-AUDIT.md)

המסמך מתאר שני שערים נפרדים לקראת R2: בדיקת CI ל־APK לא חתום ובדיקת מועמד חתום להפצה. אף אחד מהם אינו חותם, בונה, מתקין או מפרסם APK, ואין בהם סיסמאות, מפתחות ייצור או קריאת קבצי סודות.

## שני השערים ו־מה הם מוכיחים

| שער | פקודה | מה נדרש | מה זה לא מוכיח |
|---|---|---|---|
| CI ללא חתימה | `python3 scripts/release-check.py --ci-unsigned --repo . <apk>` | APK לא חתום באמת, ZIP תקין, זהות מניפסט, SDK, HOME, נכסים מוצמדים ורשימת היתר, ועץ נקי מ־untracked לא־ignored כמו Gradle | לא אישור חתימה, לא מוכנות להפצה ולא provenance |
| מועמד חתום | `scripts/release-check.sh --repo <repo> <apk>` | כל הבדיקות המבניות, עץ נקי לחלוטין, חתם יחיד ותעודה מוצמדת `c7b6f8496613cbdfc35cbdfb5cfdef54723dc58c3df2cf7ba772ccf3a41d05d2` | לא מבטיח בנייה reproducible ולא מאשר פרסום |

ה־workflow קורא ל־`release-check.py --ci-unsigned` בתור התוצר הלא חתום של CI. הוא אינו מריץ את שער המועמד החתום, כי תוצר לא חתום אמור להיכשל בו. חתימה והפצה נשארות שלב נפרד אחרי אישור, לפי [SPEC](SPEC.md) ו־[SIGNING-RECOVERY](SIGNING-RECOVERY.md).

גרסה 1.1 נשארת אופליין: אין בה נכס עוגן אמון לעדכונים, והשערים מדפיסים במפורש `update trust anchor absent; updates disabled`. מועמד שמפעיל עדכונים (`UpdateRuntimeTrustAnchor`) חייב לעבור את השער עם `--require-update-anchor`, שמחייב נוכחות, תוקף והתאמה בייט־לבייט בין המקור ל־APK של `assets/update/metadata-trust-anchor.txt`. הפקודה הרגילה ללא הדגל נשארת תואמת ל־1.1 ולבדיקות ה־CI הקיימות, אך אינה מספיקה לאישור מועמד update-enabled.

## ה־workflow

[`.github/workflows/checks.yml`](../../.github/workflows/checks.yml) רץ ב־push וב־pull request עם הרשאות `contents: read` בלבד:

| פעולה | גרסה | commit |
|---|---|---|
| `actions/checkout` | v7.0.1 | `3d3c42e5aac5ba805825da76410c181273ba90b1` |
| `actions/setup-java` | v6.3.0 | `d1374f8ac74474200d16ef8ecee22c7ae7a51880` |
| `android-actions/setup-android` | v4.0.4 | `be39fa834029ff78f1a44aa3bb0819b8fc2bd8fd` |

הצעדים:

1. Checkout עם `persist-credentials: false`.
2. Temurin JDK 17 מלא, Android SDK עם `platforms;android-34` ו־`build-tools;34.0.0`.
3. בדיקה שאין `keystore.properties` או `local.properties` בעץ, ואימות SHA-256 של `gradle/wrapper/gradle-wrapper.jar` (`498495120a03b9a6ab5d155f5de3c8f0d986a449153702fb80fc80e134484f17`).
4. `scripts/build-local.sh` עם `--max-workers=1 --no-daemon` עבור `:app:testDebugUnitTest`, `:app:lintDebug`, `:app:assembleRelease`.
5. בדיקה חוזרת שאין `keystore.properties` או `local.properties`, שאין יותר מ־APK release אחד, והרצת `release-check.py --ci-unsigned --repo . <apk>`.

ה־workflow לא הורץ על runner אמיתי של GitHub Actions בסבב הזה. התחביר נבדק ב־YAML, ב־`bash -n` ובכללי הסכימה הרלוונטיים; הסקריפט שה־workflow מריץ נבדק מקומית ב־fixtures.

## מה הסקריפט בודק

`release-check.py` קורא APK קיים בלבד. הוא אינו כותב קובץ זמני, אינו משנה את המאגר, אינו מריץ Gradle או ADB ואינו ניגש לרשת. כלי SDK נמצאים לפי `ANDROID_HOME`, `ANDROID_SDK_ROOT` ואז `PATH`; `local.properties` אינו נקרא עוד.

| בדיקה | מה נדרש | כשל שנחסם |
|---|---|---|
| עץ עבודה | במועמד חתום: `git status --porcelain=v1 --untracked-files=all --ignore-submodules=none` ריק ו־HEAD קיים. ב־CI: `--untracked-files=normal` בדיוק כמו `resolveGitRevision()` ב־Gradle, כך שכל קובץ או תיקייה לא־ignored שאינם במעקב נדחים; קבצי build/cache ignored (למשל `build/`, `.gradle/`, `.kotlin/`) מותרים | שינוי במעקב, קובץ לא־ignored שאינו במעקב (גם ב־CI), HEAD חסר או תיקייה שאינה Git |
| קונפיגורציה מקומית ignored | ב־CI: `keystore.properties` ו־`local.properties` אינם קיימים. במועמד חתום מקומי: מותרת נוכחותם לצורכי בנייה/חתימה מקומית; הבדיקה בודקת קיום בלבד ואינה פותחת, קוראת או משתמשת בהם | ב־CI קובץ קונפיגורציה מקומי במאגר; התוכן אינו מודפס ואינו נקרא |
| מקור | `app/build.gradle.kts` מכיל פעם אחת `appVersionName`, `appVersionCode`, `releaseChannel` | גרסה לא תקינה, קוד או שם שאינם גדולים מבסיס 1.0.0 וקוד 1, ערוץ שאינו `stable` |
| חבילה וגרסה | `io.github.davidrotner.masach`, `versionCode > 1`, `versionName` גדול סמנטית מ־1.0.0, ושניהם תואמים למקור | חבילת `.debug`/`.probe`, גרסה לא מונוטונית או אי התאמה למקור |
| SDK | `minSdkVersion 28`, `targetSdkVersion 34` | ערך חסר או שונה |
| HOME | רשומת `MAIN` + `HOME` + `DEFAULT` על `MainActivity` המיוצאת בלבד, ו־`exported=true`, במניפסט הממוזג | HOME חסר, HOME על Activity אחרת או Activity לא מיוצאת |
| ZIP | בלי שמות כפולים, בלי שמות לא בטוחים, CRC תקין לכל הרשומות | ארכיון פגום, כפול או עם נתיב לא בטוח |
| חתימה במועמד | `apksigner verify --verbose --print-certs` מחזיר `Verifies`, חתם יחיד וגיבוב תעודה `c7b6f849…` | APK לא חתום, שונה אחרי חתימה, חתם מרובה או תעודה אחרת |
| חתימה ב־CI | `apksigner` מחזיר `DOES NOT VERIFY` עם `ERROR: Missing META-INF/MANIFEST.MF`, ואין רשומות חתימה מסוג `META-INF/MANIFEST.MF`, `.RSA`, `.DSA`, `.EC`, `.SF` (גם באותיות קטנות) | APK חתום, חתימה חלקית, פלט לא מזוהה או כשל כלי |
| כשל כלי | פלט `apksigner` מסווג ל־`verified`, `not_verified`, `tool_error` או `ambiguous` | כלי חסר, קורס, יוצא בלי פלט או מדפיס פלט חלקי/לא מזוהה אינו נחשב כהוכחה ש־APK לא חתום |
| רישיונות והודעות | `assets/licenses/OFL-1.1.txt` (`f05e84c3…`) ו־`assets/licenses/NOTO-FONTS-NOTICES.txt` (`62da2d84…`) תואמים לגיבוב המוצמד ולמקור | קובץ חסר, גיבוב שונה או מקור משונה |
| נכסים | ארבעת קובצי ה־TTF ועשרת קובצי ה־JPEG תואמים לגיבובים המוצמדים ולמקור, בדיוק ובכמות המדויקת | קובץ חסר, מיותר או שונה |
| רשימת היתר ל־`assets/` | מותרים רק שני קובצי הרישיון, עשרת קובצי הרקע, `assets/dexopt/baseline.prof`, `assets/dexopt/baseline.profm`, `assets/masach/build-metadata.json` ו־`assets/update/metadata-trust-anchor.txt` (אופציונלי, רק הנתיב המדויק ובכפוף לבדיקת העוגן) | כל קובץ אחר תחת `assets/`, לרבות נכס לא מאושר או קובץ נוסף תחת `assets/update/` |
| עוגן אמון לעדכונים | `assets/update/metadata-trust-anchor.txt` אופציונלי; אם קיים בצד אחד חייב להיות זהה בייט־לבייט במקור וב־APK ולהיות תקין לפי `UpdateRuntimeTrustAnchor`: ASCII/CRLF עד 8192 בתים, בדיוק שתי שורות `keyId` ו־`spkiDerBase64` בסדר כלשהו, בלי שורות ריקות/כפולות/לא מוכרות/רווחים בערכים, `keyId` לפי `^[a-z0-9][a-z0-9-]{0,31}$`, Base64 תקין לפי Java decoder, SPKI DER קנוני ל־rsaEncryption עם NULL קנוני, RSA 2048..8192 סיביות עם מודולוס אי־זוגי ומעריך אי־זוגי `>= 3`, עד 4096 בתים ובלי תוכן נוסף. היעדר בשני הצדדים מדפיס במפורש `updates disabled`; `--require-update-anchor` הופך היעדר לשגיאה קשה | קובץ פגום/לא קנוני/חלש/לא RSA, נכס חד־צדדי, אי־התאמת מקור/APK, נכס נוסף תחת `assets/update/`, או היעדר עוגן כשהדגל `--require-update-anchor` הופעל |
| build metadata | `assets/masach/build-metadata.json` קיים, JSON קפדני UTF-8 עד 4096 בתים עם ששת המפתחות המדויקים; `schema=1`, `package`/`versionName`/`versionCode` תואמים למקור ול־APK, `channel` הוא `stable` ו־`revision` הוא 40 תווי hex קטנים התואמים ל־clean Git HEAD | קובץ חסר, JSON פגום או כפול, מפתח חסר/מיותר, ערכים שאינם תואמים למקור או ל־HEAD; אין מצב `UNVERIFIABLE` שמאפשר PASS |
| גיבוב | תמיד מודפסים גודל וגיבוב SHA-256 של ה־APK, גם כשהבדיקה נכשלת | לא מונע אימות; משמש לרישום הפצה בנפרד מטביעת התעודה |

כשל בכלי אינו נבלע בשגיאת חתימה. `apksigner` שנעדר, קורס או מחזיר פלט שאינו תואם את אחד המצבים המוכרים מייצר שגיאת `tool failure` או `ambiguous output`, לא הודעת "unsigned". גם ב־CI נדרש פלט שלילי מדויק של APK לא חתום, ולא כל יציאה שאינה אפס.

## עוגן אמון לעדכונים (UpdateRuntimeTrustAnchor)

`UpdateRuntimeTrustAnchor` קורא עוגן ציבורי נפרד מקובץ `assets/update/metadata-trust-anchor.txt`. אין במאגר עוגן ייצור, אין מפתח ברירת מחדל בקוד, והסקריפט אינו מייצר, אינו מוסיף ואינו משנה עוגן כזה; הוא גם אינו קורא מפתחות פרטיים, סיסמאות או קבצי secrets, וטביעת תעודת החתימה של ה־APK (`PINNED_CERT_SHA256`) לא נחלשה.

הבדיקה בשער הנכסים:

- הנכס אופציונלי. אם אינו קיים לא במקור (`app/src/main/assets/update/...`) ולא ב־APK, נרשמת במפורש הערה `update trust anchor absent; updates disabled (no update metadata key configured; offline 1.1 behavior)` והשער ממשיך לשאר הבדיקות. זו התנהגות ברירת המחדל של 1.1 ושל ה־CI הקיים.
- אם הנכס קיים במקור או ב־APK בלבד, או שהבתים במקור וב־APK שונים, הבדיקה נכשלת (one-sided / source and APK bytes differ). תיקיית מקור `assets/update/` יכולה להכיל רק את הקובץ המדויק הזה, וכל קובץ נוסף בה או ב־APK נדחה כ־unexpected asset.
- אם שני הצדדים קיימים וזהים, הבתים חייבים לעבור ניתוח קפדני שתואם את `UpdateRuntimeTrustAnchor.parse` ואת `UpdateTrustAnchor.fromSpkiDer`: קובץ לא ריק עד 8192 בתים, תווי ASCII מודפסים `0x20..0x7E` בתוספת LF/CR בלבד, בדיוק שתי שורות `keyId=...` ו־`spkiDerBase64=...` בכל סדר, בלי שורות ריקות/כפולות/לא מוכרות, בלי רווחים או טאבים בערך; `keyId` לפי `^[a-z0-9][a-z0-9-]{0,31}$`; Base64 סטנדרטי תקין לפי כללי `Base64.getDecoder()` של Java (כולל padding אופציונלי וסיומת 4־byte תקינה); SPKI DER קנוני ל־`rsaEncryption` עם פרמטר `NULL` קנוני, אורך מינימלי קנוני, `INTEGER` חיוביים קנוניים, `BIT STRING` בלי padding, בלי בתים נוספים, עד 4096 בתים; מפתח RSA בגודל 2048..8192 סיביות, מודולוס אי־זוגי ומעריך ציבורי אי־זוגי גדול או שווה ל־3.
- אם העוגן תקין בשני הצדדים, נרשמת הערה `update trust anchor valid and identical in source and APK (keyId=..., RSA ... bits); updates enabled`.
- הדגל `--require-update-anchor` מיועד למועמד שמפעיל עדכונים: ללא עוגן תקין וזהה בשני הצדדים הוא נכשל בשגיאה קשה (`update trust anchor required (--require-update-anchor) but absent ...` או שגיאת היעדר/תוקף/התאמה). מדיניות השחרור: כל גרסה שמפעילה את מנוע העדכונים חייבת לעבור את שער המועמד החתום (ואם משתמשים בו גם ב־CI, את `--ci-unsigned`) עם `--require-update-anchor`; גרסה 1.1 האופליין ממשיכה ללא הדגל ועם `updates disabled`. אין להוסיף עוגן ייצור או מפתח בדיקה לריפו לצורך מעבר הבדיקה.

## ערוץ, revision, build metadata ו־provenance

`releaseChannel = "stable"` במקור נבדק כחלק משער המקור. לגבי תוכן ה־APK, הסקריפט אינו מנחש ערכים מתוך מחרוזות ב־DEX: ב־release עם R8 מחלקת `BuildConfig` עשויה להיעלם או להיטמע, וחיפוש מחרוזת כמו `stable` אינו מוכיח לאיזה שדה היא שייכת.

`app/build.gradle.kts` מייצר לכל variant נכס דטרמיניסטי שאינו במעקב Git (תחת `app/build/generated/assets/generate<Debug|Release>BuildMetadata/masach/build-metadata.json`), וארוז כ־`assets/masach/build-metadata.json`. הערכים נלקחים מאותו מקור ואותו revision מאומת שמזין את `BuildConfig`:

- `channel`: ערוץ ה־variant — `stable` ב־release ו־`debug` ב־debug (כמו `BuildConfig.RELEASE_CHANNEL`).
- `versionName` ו־`versionCode`: `appVersionName` ו־`appVersionCode` (1.1.0 / 2), כמו `BuildConfig.VERSION_NAME`/`VERSION_CODE`.
- `revision`: אותו `gitRevision` שמשמש את `BuildConfig.GIT_REVISION`. בעץ Git נקי עם HEAD תקין זה `git rev-parse --verify HEAD` — 40 תווי hex קטנים. אם `.git` חסר, העץ dirty או `git` נכשל, הבנייה המקומית ממשיכה עם `unknown` (גם ב־BuildConfig וגם ב־metadata); ה־checker דוחה תוצר כזה כי `revision` אינו 40 תווי hex או אינו תואם ל־HEAD.

החוזה המדויק:

```json
{
  "schema": 1,
  "package": "io.github.davidrotner.masach",
  "versionName": "1.1.0",
  "versionCode": 2,
  "channel": "stable",
  "revision": "<40 lowercase hex characters from git rev-parse HEAD>"
}
```

מותר להשתמש בדיוק בששת המפתחות האלה; שינוי בחוזה מחייב עדכון של הסקריפט, רשימת ההיתר והמסמך הזה. `schema` הוא המספר השלם `1`; `package`, `versionName`, `versionCode` ו־`channel` חייבים להתאים למקור ולערכי ה־APK. בקובץ debug ה־`channel` הוא `debug`; שער ההפצה בודק תוצר release ודורש `stable`.

הסקריפט דורש את קובץ ה־metadata גם בשער `--ci-unsigned` וגם בשער המועמד החתום. קובץ חסר, פגום, לא תואם או revision שאינו HEAD הם שגיאות קשות; אין הסתמכות על `UNVERIFIABLE` ואין PASS בהיעדר metadata. גם קובץ metadata תקין הוא הצהרה עצמית של הבנייה: ההתאמה ל־HEAD נקי מונעת אי־התאמה גלויה, אך אינה מוכיחה שה־APK נבנה מאותו קוד, שאין שינויים בכלים או שהבנייה reproducible. אין בסבב זה הוכחת reproducible provenance.

## בדיקות שהורצו

### בדיקות שליליות מקומיות

`scripts/release-check-test.sh` עבר 40 מתוך 40 מקרים במאגרי Git זמניים תחת `TMPDIR`, בלי לגעת בעץ האמיתי, בלי Gradle, בלי רשת ובלי מפתחות ייצור. המקרים הקיימים:

1. APK חסר.
2. מניפסט פגום שגורם ל־`apksigner` לקרוס: מדווח ככשל כלי, לא כ־unsigned.
3. APK לא חתום תקין: נדחה כשער מועמד בשגיאת אימות חתימה.
4. APK חסר קובץ רישיון.
5. APK חסר `assets/masach/build-metadata.json`: נדחה כשגיאת metadata חסר, לא כ־`UNVERIFIABLE`.
6. עץ עבודה dirty.
7. גרסת מקור לא מונוטונית.
8. קובץ רישיון מקור משונה.
9. קובץ גופן חסר במקור.
10. קובץ רקע חסר במקור.
11. תיקייה שאינה Git.
12. סביבה בלי Android SDK או `aapt2`.
13. `keystore.properties` ו־`local.properties` קיימים בשער `--ci-unsigned`: נדחה בלי להדפיס את תוכנם.
14. מועמד חתום מקומי עם אותם קבצים ignored: אינו נחסם בגלל נוכחותם, אינו קורא/מדפיס את תוכנם, ומדפיס הערת קיום-בלבד.
15. `apksigner` קורס עם קוד 139: `apksigner tool failure`.
16. `apksigner` מחזיר `DOES NOT VERIFY` בלי שורת `ERROR`: פלט עמום, נדחה.
17. `apksigner` חסר: `Android SDK tool not found: apksigner`.

נוספו 23 מקרי fixtures לעוגן האמון ולבדיקת עץ ה־CI, עם מפתחות RSA/EC אפמרליים ציבוריים שנוצרו ב־`openssl` בתוך תיקיית `TMPDIR` ונמחקו ביציאה:

18. `--require-update-anchor` ללא עוגן: נדחה כ־required/absent.
19. עוגן במקור בלבד (one-sided): נדחה.
20. עוגן ב־APK בלבד (one-sided): נדחה.
21. מקור ו־APK עם מפתחות שונים: נדחה כ־bytes differ.
22. מפתח RSA 1024 סיביות: נדחה כ־2048..8192 bits.
23. SPKI DER עם בית נוסף (לא קנוני): נדחה.
24. SPKI DER עם אורך DER לא מינימלי: נדחה.
25. מפתח EC (לא RSA): נדחה כ־rsaEncryption.
26. `keyId` לא תקין: נדחה לפי התבנית.
27. שורה נוספת, שני סופי שורה, שדה כפול, שדה לא מוכר, שדה חסר, רווח בערך, Base64 לא תקין, תו לא ASCII, קובץ ריק וקובץ מעל 8192 בתים: כל אחד נדחה בשגיאה המתאימה.
28. קובץ נוסף תחת `assets/update/` במקור: נדחה כ־unexpected source update asset.
29. ב־CI, קובץ לא־ignored שאינו במעקב נדחה ב־`CI repository tree is not clean`; קובץ תחת `build/` ignored אינו מפריע לעץ הנקי.
30. עוגן תקין עם CRLF, סדר שדות הפוך (`spkiDerBase64` לפני `keyId`) ו־Base64 בלי padding: מתקבל ומדפיס `updates enabled` עם `keyId` וגודל RSA.

ה־fixture הלא חתום התקין נוצר זמנית עם `aapt2 link` ועם מניפסט מינימלי, ורק לצורך הבדיקה. הסקריפטים אינם קוראים `local.properties` או `keystore.properties` גם לאיתור SDK; SDK מגיע מ־`ANDROID_HOME`/`ANDROID_SDK_ROOT` או מיקום ברירת־מחדל.

### בדיקת נתיב חיובי ומקרי שליליים מבודדים

`scripts/release-check-positive-test.sh` עבר 46 מתוך 46 מקרים נגד ה־APK הלא חתום הקיים `/tmp/opencode/masach-r1-fix-20261216/app/build/outputs/apk/release/app-release-unsigned.apk` (2,242,281 בתים, SHA-256 `b0d8d59c204790d54b7a5dce1e3dfaadfab8f8d7f82601cfd349ed7446e2fd23`) ונגד ה־APK הלא חתום שנבנה בסבב זה בעץ זמני נקי (ראו להלן). הסקריפט בונה מאגרי Git זמניים נקיים, מייצר שני מפתחות RSA זמניים לחתימה, שני מפתחות RSA ציבוריים זמניים לעוגן העדכונים, חותם עותקים, ומחליף את ה־pin רק בעותק זמני של הסקריפט. הסקריפט וה־pin בייצור לא משתנים; הגיבובים שלהם ושל קובץ הקלט נבדקים לפני ואחרי, והתיקייה נמחקת ביציאה.

הכיסוי:

- ה־pin של הייצור דוחה את המועמד החתום במפתח בדיקה; ה־pin הזמני מקבל מאגר נקי ומועמד תואם, גם כשבמאגר המקומי קיימים `keystore.properties`/`local.properties` ignored עם sentinel שלא הודפס.
- תעודה שגויה נדחית; חבילה, גרסה, מונוטוניות, רישיון, רקע וגופן משונים נדחים כל אחד בשגיאה המצופה.
- `assets/unexpected-fixture.txt` נדחה כשנכס לא מאושר, גם במועמד חתום וגם ב־CI.
- metadata חסר, JSON פגום, מפתח חסר, ערוץ שגוי או revision שאינו HEAD נדחים בשער המועמד החתום ובשער `--ci-unsigned`; metadata תקין תואם מקור ו־HEAD נקי ואינו מייצר `UNVERIFIABLE`.
- APK לא חתום תקין עם metadata תואם עובר את שער `--ci-unsigned`, מפיק במפורש שזו בדיקת CI לא חתומה ולא אישור חתום, ואינו מסמן `UNVERIFIABLE`.
- מועמד חתום נדחה בשער `--ci-unsigned` (גם בגלל החתימה וגם בגלל רשומות חתימה ב־ZIP).
- ב־CI, כשלי כלי (`apksigner` קורס, פלט עמום או כלי חסר) נדחים כשגיאות כלי נפרדות ולא כ"לא חתום"; גם mismatches של חבילה, גרסה, נכסים, ערוץ, revision ו־metadata פגום נדחים.
- בהיעדר עוגן, המועמד החתום ושער ה־CI עוברים עם הערה מפורשת `update trust anchor absent; updates disabled`; עם `--require-update-anchor` אותו מקרה נדחה.
- עוגן ציבורי זמני תקין וזהה במקור וב־APK עובר גם במועמד חתום (עם ובלי `--require-update-anchor`) וגם כ־APK לא חתום בשער `--ci-unsigned --require-update-anchor`, ומדפיס `updates enabled` עם ה־`keyId` וגודל ה־RSA.
- עוגן חד־צדדי (מקור בלבד או APK בלבד), עוגן שונה בין מקור ל־APK, ונכס נוסף תחת `assets/update/` ב־APK נדחים כל אחד בשגיאה המצופה, גם לאחר חתימה זמנית.
- ב־CI, קובץ לא־ignored שאינו במעקב נדחה כ־clean-tree failure, בעוד קובץ תחת `build/` ignored עובר בהתאם ל־`.gitignore` ול־Gradle.
- כל התיקיות והמפתחות הזמניים נמחקו ביציאה; קבצי `release-check.py`/`release-check.sh`, ה־pin וקלט ה־APK לא השתנו, ואין עוגן ייצור או מפתח בדיקה בקוד הייצור.

### אימות בניית Gradle בעץ זמני מבודד

הבנייה הורצה בעץ זמני תחת `/tmp/opencode/masach-bm-verify-20261216` שהועתק רק מרשימת קבצים מאושרת (`build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`, `.gitignore`, `gradlew`, `gradle/wrapper/**`, `app/build.gradle.kts`, `app/proguard-rules.pro`, `app/src/main/**` מלבד תיקיית `update` הלא־קשורה שהייתה בעיצומה של עריכה מקבילה, וכן `app/src/debug/**`, `app/src/release/**`), ללא `.git` מהמאגר, `local.properties`, `keystore.properties`, `*.jks`, `*.p12`, מפתחות ייצור או פלטי build. בעץ זה אותחל Git זמני נקי.

- `JAVA_HOME=/tmp/opencode/jdk21/usr/lib/jvm/java-21-openjdk-amd64` עם `ANDROID_HOME`/`ANDROID_SDK_ROOT=/home/david/Android/Sdk`, `--offline --max-workers=1 --no-daemon`: `:app:assembleRelease` ו־`:app:assembleDebug` הסתיימו ב־`BUILD SUCCESSFUL`.
- שני ה־APK הכילו בדיוק ערך אחד `assets/masach/build-metadata.json` (190/189 בתים) עם `schema: 1`, `package: io.github.davidrotner.masach`, `versionName: 1.1.0`, `versionCode: 2`, `revision` זהה ל־HEAD הנקי (40 hex), ו־`channel` שונה לפי variant: `stable` ב־release ו־`debug` ב־debug. גם `BuildConfig.VERSION_NAME/VERSION_CODE/GIT_REVISION/RELEASE_CHANNEL` היו זהים (revision 40 hex זהה ל־metadata).
- הקובץ נוצר תחת `app/build/generated/assets/generate<Debug|Release>BuildMetadata/masach/build-metadata.json`, אינו במעקב Git, והסקריפט מנקה פלט קודם לפני כתיבה כדי שלא יישארו נכסים כפולים.
- `release-check.py --ci-unsigned --repo <temp-clean-repo> <release-unsigned.apk>` עבר מול ה־APK שנבנה בעץ הנקי (2,290,840 בתים, SHA-256 `0629673aa0df21bea4066d0988e9c944d8819fd561314f72584ac1585f799b11`), כולל אימות metadata מול HEAD וללא `UNVERIFIABLE`.
- בנייה בעץ ללא `.git` או בעץ dirty (או כש־`.kotlin` נוצר כאילו dirty) ממשיכה להסתיים בהצלחה עם `revision: "unknown"` ב־metadata וב־`BuildConfig.GIT_REVISION`; ה־checker דוחה תוצר כזה כשגיאת metadata (revision אינו 40 hex), לא כ־PASS ולא כ־`UNVERIFIABLE`.

## מגבלות פתוחות

- לא נחתם ולא נבנה תוצר ייצור חתום חדש של 1.1.0/קוד 2; אין PASS של שער המועמד החתום על תוצר ייצור אמיתי, ואין אישור signed release. ה־APK שנבנה בסבב זה אינו חתום (ללא `keystore.properties` בעץ הזמני).
- ה־workflow טרם הורץ על runner אמיתי של GitHub Actions או מול מטמון/סביבה אמיתיים; האימות המקומי השתמש בעץ זמני נטול מפתחות. שינוי בדיקת העץ ב־CI ל־`--untracked-files=normal` נבדק ב־fixtures מקומיים בלבד, לא בהרצת CI אמיתית.
- גם עם metadata תקין, אין הוכחת reproducible build או provenance; יש רק התאמה מוצהרת בין המקור, ה־APK וה־HEAD הנקי. כעת גם Gradle וגם שער ה־CI מתייחסים לקובץ/תיקייה לא־ignored שאינם במעקב כ־dirty (Gradle ממשיך להחזיר `unknown` במקרה כזה); נתיבי build/cache ignored כמו `build/`, `.gradle/` ו־`.kotlin/` אינם נדחים.
- אין עדיין עוגן ייצור מאושר במאגר; כל בדיקות העוגן השתמשו רק במפתחות ציבוריים אפמרליים בסינתזה תחת `TMPDIR`. לכן לא נבדק מועמד update-enabled אמיתי עם העוגן המאושר, ואין אישור הפעלת עדכונים ל־1.1. שער `--require-update-anchor` מוכן לשימוש עתידי, ואין להוסיף עוגן ייצור בריפו בלי תהליך אישור המפתח.
- עץ העבודה האמיתי נשאר dirty כפי שהיה; בדיקות ה־fixtures לא ניקו, לא קימטו ולא שינו קוד אפליקציה, `local.properties`, `keystore.properties`, מפתחות ייצור או הגדרות Gradle. קבצי ה־config האישיים לא הוזזו, לא נפתחו ולא נקראו.
- אין בסבב חתימה אמיתית, בנייה מלאה, התקנה, ADB, מכשירים, רשת, פרסום או commit.
