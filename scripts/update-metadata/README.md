# כלי metadata לעדכוני TV

הכלים בתיקייה הזו מייצרים, חותמים ומאמתים את מסמך ה־metadata של עדכוני TV יציבים לפי [`docs/spec/UPDATE-CONTRACT.md`](../../docs/spec/UPDATE-CONTRACT.md) ואימות Kotlin ב־`app/src/main/java/io/github/davidrotner/masach/update/verification/`.

הם עובדים אופליין בלבד. אין כאן העלאה, יצירת תגית, פרסום, גישה לרשת, בניית APK או התקנה. הם גם לא בודקים את תוכן ה־APK או את תעודת החתימה שלו; לכך משתמשים ב־[`scripts/release-check.sh`](../release-check.sh) ובכלי release אחרים.

## קבצים בשחרור

לכל גרסה יציבה `<versionName>` בפורמט `X.Y.Z`:

| פריט | שם מדויק |
|---|---|
| תגית | `tv-v<versionName>` |
| APK | `Masach-<versionName>.apk` |
| metadata | `Masach-<versionName>.update.json` |
| חתימה detached | `Masach-<versionName>.update.sig` |
| URL | `https://github.com/davidrotner/masach-launcher/releases/download/tv-v<versionName>/Masach-<versionName>.apk` |

`versionName` חייב להכיל שלושה מספרים יציבים, כל אחד `0..999999999` בלי אפסים מובילים, בלי `-prerelease` או `+build`. השמות, התגית וה־URL נגזרים ממנו ואין לשנותם ידנית.

## דרישות וכללי מפתח

- Python 3 ו־OpenSSL CLI מ־`PATH`. אין צורך ב־Gradle או ב־Android SDK.
- מפתח ה־metadata הוא מפתח RSA נפרד ממפתח חתימת ה־APK. הכלי אינו מייצר מפתחות ואינו קורא מפתח ייצור שמוטמע בריפו.
- מפתח פרטי מועבר תמיד בנתיב מפורש מחוץ לריפו. הכלי דוחה נתיב או symlink שמצביעים לתוך הריפו, ואינו מדפיס את תוכן המפתח, סיסמה או פלט OpenSSL.
- מפתח מוצפן יכול לקבל קובץ סיסמה נפרד מחוץ לריפו בעזרת `--passphrase-file`. לא מעבירים סיסמה בארגומנט או במשתנה סביבה.
- המפתח הציבורי מוזן לאימות כקובץ SPKI DER או PEM. הכלי בודק RSA בגודל `2048..8192` סיביות ומעריך ציבורי אי־זוגי גדול או שווה ל־3.
- כל הפלטים נוצרים בתיקיית staging מחוץ לריפו. הכלי מסרב לדרוס קובץ קיים.

## הכנת שחרור

1. הכינו תיקיית staging מחוץ לריפו, והעבירו אליה את ה־APK החתום בשם המדויק `Masach-<versionName>.apk`.

2. צרו את ה־metadata מתוך ה־APK. הגודל וה־SHA-256 מחושבים מהקובץ עצמו, ותאריך התפוגה חייב להיות מפורש ועתידי:

```sh
python3 scripts/update-metadata/update_metadata.py generate \
  --apk "$STAGE/Masach-1.1.0.apk" \
  --out-dir "$STAGE" \
  --version-name 1.1.0 \
  --version-code 2 \
  --min-api 28 \
  --expires-at 2027-01-15T00:00:00Z \
  --key-id tv-update-2026-1
```

3. חתמו על הבתים המדויקים של קובץ ה־JSON. אין לשנות, לעצב מחדש או להוסיף רווחים אחרי החתימה:

```sh
python3 scripts/update-metadata/update_metadata.py sign \
  --metadata "$STAGE/Masach-1.1.0.update.json" \
  --private-key "/secure/masach-update/metadata-key.pem" \
  --sig-out "$STAGE/Masach-1.1.0.update.sig"
```

אם המפתח מוצפן, הוסיפו `--passphrase-file /secure/masach-update/passphrase.txt`. אפשר להשמיט את `--sig-out` כדי לקבל את שם החתימה המדויק לצד ה־metadata.

4. אמתו את שלושת הקבצים יחד, כולל גודל ו־SHA-256 של ה־APK, מול המפתח הציבורי ומול קוד הגרסה המותקן:

```sh
python3 scripts/update-metadata/update_metadata.py verify \
  --release-dir "$STAGE" \
  --version-name 1.1.0 \
  --public-key "/secure/masach-update/metadata-public.der" \
  --key-id tv-update-2026-1 \
  --installed-version-code 1 \
  --device-api 34
```

`--device-api` הוא ה־API של המכשיר שאליו מיועד האימות. אפשר לאמת גם קובץ metadata וחתימה בלי תיקיית release:

```sh
python3 scripts/update-metadata/update_metadata.py verify \
  --metadata "$STAGE/Masach-1.1.0.update.json" \
  --signature "$STAGE/Masach-1.1.0.update.sig" \
  --apk "$STAGE/Masach-1.1.0.apk" \
  --public-key "/secure/masach-update/metadata-public.pem" \
  --key-id tv-update-2026-1 \
  --installed-version-code 1 \
  --device-api 34
```

הכלי מחזיר קוד יציאה 0 רק לאחר אימות חתימה מלא וכל בדיקות החוזה. כל כשל מחזיר קוד לא־אפס וסיבה כמו `INVALID_SIGNATURE`, `VERSION_NOT_NEWER`, `EXPIRED` או `KEY_ID_MISMATCH`, ואינו מדפיס metadata חלקי.

## בדיקות

```sh
python3 scripts/update-metadata/test_update_metadata.py
```

הבדיקות משתמשות ב־APK סינתטי זמני, במפתחות RSA אפמרליים שנוצרים ב־OpenSSL בתוך תיקייה זמנית מחוץ לריפו ונמחקים בסוף, ובמקרי חיוב ושלילה. אין בהן מפתח ייצור, רשת, Gradle או מכשיר.

## תוקף ותפוגה

- `expiresAt` הוא שדה חובה. הערך חייב להיות בזמן UTC מדויק `YYYY-MM-DDTHH:MM:SSZ`, עם תאריך ושעה חוקיים, וחייב להיות גדול מהזמן הנוכחי ביצירה, בחתימה ובאימות. ערך השווה לזמן הנוכחי נדחה כ־`EXPIRED`.
- אין ברירת מחדל, אין תוקף אינסופי ואין סבילות לפער שעונים. יש לבחור משך תוקף לפי מדיניות שחרור מאושרת ולהשאיר מספיק זמן לחלון העדכון.
- אי אפשר להאריך תוקף של metadata קיים בלי לשנות את הבתים החתומים. לשם הארכה או תיקון יש ליצור מחדש את ה־JSON עם תפוגה חדשה, לחתום מחדש במפתח המאושר, לאמת מחדש ולקבל אישור פרסום. אסור לערוך קובץ חתום או להעתיק חתימה ישנה.

## החלפת מפתח (rotation)

- `keyId` ו־המפתח הציבורי נקבעים בעוגן האמון שבאפליקציה. metadata חתום אינו יכול להחליף מפתח, להוסיף עוגן או לשנות `keyId` של מפתח קיים.
- החלפת מפתח דורשת קודם גרסת אפליקציה חדשה עם המפתח הציבורי החדש (SPKI DER) וה־`keyId` החדש, שהופצה והתקנה במכשירים. גרסאות ישנות ידחו metadata שנחתם במפתח החדש, לכן צריך לתכנן מעבר מסודר ולא להסתמך על כך ש־metadata יחליף את העוגן.
- אין לעשות שימוש חוזר ב־`keyId` עבור מפתח אחר. במקרה של אובדן או חשיפה של המפתח יש לפעול לפי נוהל הגיבוי וההחלפה המאושר, לא להחליף מפתח אוטומטית.
- מפתח ה־metadata נשמר ונשגב בנפרד ממפתח חתימת ה־APK, מחוץ לריפו, עם הרשאות מוגבלות וגיבוי מוצפן לפי נוהל הסודות של הפרויקט. הכלי הזה אינו מייצר מפתח ייצור ואינו נוגע במפתח קיים.

## פרסום

הכלי כותב קבצים רק בתיקיית staging. הוא אינו מבצע `git commit`, אינו יוצר תגית, אינו מעלה ל־GitHub ואינו מפעיל workflow. פרסום ידני מותר רק לאחר אישור השחרור, כשמעלים לתגית `tv-v<versionName>` בדיוק את שלושת הקבצים: ה־APK, `.update.json` ו־`.update.sig`, ואז מאמתים מחדש את מה שהורד.
