# מסך (Masach)

[English](#english)

<table>
  <tr>
    <td width="50%"><img src="docs/design/round2/home.jpg" alt="הדמיית העיצוב של מסך: רקע נוף, שעון, תאריך עברי ושורת אפליקציות"></td>
    <td width="50%"><img src="docs/design/round2/control-center.jpg" alt="הדמיית העיצוב של מרכז השליטה עם כרטיסי מידע"></td>
  </tr>
</table>

התמונות הן הדמיות עיצוב אנונימיות מהרפרנס ולא צילומי מסך של הגרסה המותקנת. הממשק בפיתוח שונה מהן בחלקים; ראו [תיקיית העיצוב](docs/design/round2/).

**מסך** הוא מסך בית שקט ל־Android TV: תמונת רקע, האפליקציות שלכם, שעון ותאריך. בלי פרסומות, המלצות או שורת "המשך צפייה". עברית ו־RTL כברירת מחדל.

**מצב הגרסאות (17.12.2026):** גרסה 1.1.0, קוד 2 (בנייה מקומית חתומה בתעודת הייצור), מותקנת על שני הסטרימרים שנבדקו, ושניהם מחוברים לשירות פרטי ומקומי ב־NUC בגישה מוגבלת למכשירים שאושרו. אין עדיין Release ציבורי, תגית ציבורית או קובץ APK רשמי להורדה. הבנייה המותקנת כוללת גם קוד פיתוח מעבר ל־1.1 (פרופיל, גיבוי/שחזור מקומיים, מסך עדכונים שנכשל סגור בהיעדר עוגן אמון, צימוד, שלט ושיקוף ניסיוני). 1.2, 2.1, 2.2 ו־3.0 אינם Release ואינם זמינים להורדה ציבורית.

| | |
|---|---|
| חבילה | `io.github.davidrotner.masach` |
| מינימום | Android 9, API 28 |
| יעד | API 34 |
| מכשירים שנבדקו | Xiaomi Mi Box S (MIBOX4), Android 9; STRONG LEAP-S1, Android 14 |
| רישיון | MIT, ראו [LICENSE](LICENSE) |

## מה יש היום בקוד

- מסך בית בעברית עם שעון, תאריך לועזי, ברכה לפי שעה (בוקר, צהריים, ערב, לילה) ותמונת רקע. בהתקנת 1.0 הברכה כללית. בבנייה 1.1.0 המותקנת יש עורך כינוי מקומי עם תצוגה מקדימה לארבע תקופות לפי שעון המכשיר.
- חמישה רקעים מצורפים. בחירת רקע נעשית ממרכז השליטה: הצגה מקדימה עם חצי שמאלה וימינה, OK מחיל ושמירה, חזרה מבטלת.
- רשת אפליקציות עם עדכון אוטומטי מהמערכת. אפליקציות TV שמצהירות `LAUNCHER` או `LEANBACK_LAUNCHER` מופיעות, יחד עם אריח "הגדרות" שמופיע גם כשאין אפליקציות אחרות. מיפוי הגליפים הוא גיבוי כשאין אייקון או באנר מותקן.
- בחירת אפליקציות להצגה בבחירה מפורשת: OK מסמן או מסיר, חץ שמאלה עובר לשמירה, חזרה מבטלת. אפליקציה חדשה לא נכנסת אוטומטית אחרי שנשמרה בחירה; מפעילים אותה שוב במסך הבחירה.
- סידור ארוך: לחיצה ארוכה על OK פותחת סידור, החיצים מזיזים, OK שומר וחזרה מבטלת.
- מעבר בין אפליקציות: לחיצה ארוכה על חזרה מציגה תהליכים פעילים והפעלות אחרונות. ב־Android 14 אפשר לפתוח את פרטי היישום לעצירה; ב־Android 9 יש גם בקשת סגירת רקע. "הגדרות" מוגנות.
- מרכז שליטה נפתח במקש MENU או בחץ למעלה מהשורה העליונה (כשאין סידור פעיל): בחירת אפליקציות, זיכרון, אחסון, טמפרטורה, תנועת רקע, בדיקת שלט ובחירת רקע. בבנייה 1.1.0 המותקנת נוספו גם כרטיסי כינוי, אודות, גיבוי ושחזור וצימוד וחיבור. תנועת הרקע כבויה כברירת מחדל. לחיצה ארוכה על OK מיועדת לסידור, לא למרכז השליטה.
- מסך אודות (בבנייה 1.1.0 המותקנת; לא היה ב-1.0): שם גרסה, קוד, ערוץ, מזהה Git ומצב קישור, לצד קרדיטים ורישיונות שנקראים מקומית מתוך ה-APK. הקרדיט והרישיונות זמינים גם בלי רשת; פתיחת המאגר ב-GitHub נעשית רק בלחיצה בדפדפן חיצוני, אם מותקן.
- בדיקת שלט מציגה על המסך את שם המקש ואת `keyCode`/`scanCode`. היא לא שולחת ולא שומרת קלט.
- אין פרסומות, אין טלמטריה, אין WebView ואין דרישת Play Services. בגרסה 1.0 לא הייתה הרשאת אינטרנט; בבנייה 1.1.0 המותקנת נוספו הרשאות רשת/עדכון עבור השירות הפרטי ומסלול העדכונים (ראו הרשאות ופרטיות).

## הורדה והתקנה

**אין כרגע הורדה ציבורית.** דף ההפצות הרשמי הוא [GitHub Releases](https://github.com/davidrotner/masach-launcher/releases). כשתפורסם גרסה חתומה, היא תופיע שם עם גיבוב SHA-256 של קובץ ה-APK (נפרד מטביעת תעודת החתימה) והערות שחרור. אל תתקינו APK ממקור לא רשמי או ממירור. גרסה 1.1.0 קוד 2 הותקנה ישירות על המכשירים שנבדקו ואינה מוצעת להורדה ציבורית.

**סדר התקנה בטוח, בקצרה:**

1. בדקו דגם, גרסת Android, מקום פנוי וקושחה. המכשירים המאומתים מפורטים ב[מדריך המשתמש](docs/USER-GUIDE.md#devices).
2. התקינו APK חתום רשמי ופתחו אותו קודם כיישום רגיל. אל תשביתו את מסך הבית המקורי ואל תתקינו גרסת debug על התקנה קיימת.
3. ודאו ניווט בשלט, פתיחת אפליקציה וגישה ל"הגדרות".
4. בחרו את מסך כמסך הבית דרך מנגנון המערכת הנתמך: בחירת "תמיד" בלחיצה על Home, או Settings ← Apps ← Default apps ← Home app (השמות משתנים בין קושחות).
5. רק אם הקושחה מתעלמת מהבחירה, אפשר מסלול מתקדם: זהו **במכשיר ובקושחה שלכם** את חבילת מסך הבית הקודם ואת רכיבו; אין להניח ששם החבילה או הרכיב זהים למכשיר אחר ואין להעתיק אותם ממכשיר אחר. ודאו גישת שחזור עצמאית, כולל דרך להפעיל מחדש חבילה שהושבתה, וקבלו הסכמה מפורשת. אם הרכיב או דרך השחזור אינם ידועים — עצרו ואל תשביתו ואל תשנו Home. אין פקודת השבתה גרופתית. ב־MIBOX4 PI.3933 מסך הבית של Google מקבל עדיפות גבוהה יותר מ-`set-home-activity`.
6. לפני הסרה או עדכון משמעותי החזירו או הפעילו מסך בית חלופי מופעל ומאומת (את המקורי או אחר שעובד), אמתו Home ואתחול בזמן שמסך עדיין מותקנת, ורק אחר כך בטלו הרשאות והסירו. אם השחזור לא עובד, משאירים את מסך מותקן. פירוט מלא, כולל USB, ADB ושחזור בשני הדגמים, נמצא ב[מדריך המשתמש](docs/USER-GUIDE.md).

**חשוב לגבי המכשירים שנבדקו:** בשני המכשירים המאומתים (MIBOX4 ו-LEAP-S1) מסך הבית המקורי של Google מותקן אך מושבת למשתמש 0, בעוד מסך 1.1.0 היא ברירת המחדל ([Phase 0](docs/spec/PHASE-0.md)). זו תצורת הבדיקה, לא הוראה להשבית בית מקורי במכשיר אחר. **ללא ADB** אי אפשר להפעיל מחדש חבילה שהושבתה; אם הבית המקורי מושבת ואין ADB, אל תסירו את מסך, אל תבטלו את הרשאת השימוש ואל תנקו נתונים — השאירו את מסך ואת "הגדרות" זמינים ופנו לעזרה.

ADB וניפוי אלחוטי נדרשים רק לתחזוקה מתקדמת, לא לשימוש יומי. כבו ניפוי באגים כשסיימתם. בחלק מקושחות Xiaomi ניפוי USB עלול לפגוע באספקת החשמל של יציאת ה־USB.

## הרשאות ופרטיות

האפליקציה מבקשת רק:

- **גישה לנתוני שימוש** (`PACKAGE_USAGE_STATS` / AppOps `GET_USAGE_STATS`): אופציונלית. מאפשרת למעבר בין אפליקציות להציג יישומים ששימשו ב־24 השעות האחרונות. בלי ההרשאה עדיין מוצגים תהליכים פעילים והפעלות מקומיות. מאשרים ומבטלים ב־Settings ← Apps ← Special app access ← Usage access, או ב־ADB (החליפו `<serial>` במזהה שמופיע ב-`adb devices`):
  ```sh
  adb -s <serial> shell appops set io.github.davidrotner.masach GET_USAGE_STATS allow
  adb -s <serial> shell appops set io.github.davidrotner.masach GET_USAGE_STATS default
  ```
- **סגירת תהליכי רקע** (`KILL_BACKGROUND_PROCESSES`): הרשאה רגילה, בלי חלון אישור. משמשת רק לפעולת "סגירת רקע" ישנה; Android 11 ומעלה מגביל אותה, וב־Android 14 הכפתור פותח את מעבר האפליקציות. עצירה מלאה נעשית רק דרך פרטי היישום במערכת.

בגרסה 1.0 לא הייתה הרשאת אינטרנט. בבנייה 1.1.0 המותקנת מוצהרות גם `INTERNET`, `ACCESS_NETWORK_STATE`, `RECEIVE_BOOT_COMPLETED`, `REQUEST_INSTALL_PACKAGES` ו-`POST_NOTIFICATIONS`: הרשת משמשת רק לצימוד ולשירות הפרטי שאישרתם במכשיר, ומסלול העדכונים נכשל סגור עד שיוגדר עוגן אמון מאושר. אין גישה לקבצי המשתמש, מיקום, חשבונות, אנשי קשר או מיקרופון. ההעדפות נשמרות באחסון הפרטי (`SharedPreferences` בשם `masach`, כולל מסמך `profile` בגרסה); כינוי, סדר, בחירה והיסטוריה מקומית. גיבוי Android מושבת והנתונים מוחרגים מהעברה בין מכשירים. בבנייה 1.1.0 קיימים גיבוי ושחזור מקומיים מוצפנים ביוזמת המשתמש דרך SAF; אין גיבוי ענן של מסך. להרחבה: [מדיניות פרטיות](docs/PRIVACY.md).

## עדכון, הסרה ושחזור

- **עדכון:** רק APK חתום באותה תעודה ובקוד גרסה גבוה יותר. בדקו בנפרד: שם החבילה וקוד הגרסה (`aapt2 dump badging "masach.apk"`), טביעת תעודת החתימה SHA-256 (`apksigner verify --verbose --print-certs "masach.apk"`, שורת `Signer #1 certificate SHA-256 digest`) וגיבוב SHA-256 של קובץ ה-APK (`sha256sum "masach.apk"`). שני גיבובי ה-SHA-256 נפרדים: תעודת החתימה המוכרת של שתי התקנות 1.0 שנבדקו היא `c7b6f8496613cbdfc35cbdfb5cfdef54723dc58c3df2cf7ba772ccf3a41d05d2`, וגיבוב קובץ ה-APK מפורסם בנפרד בהערות השחרור. הכלים `aapt2` ו-`apksigner` מגיעים עם Android SDK Build-Tools 34.0.0. אל תתקינו מפתח אחר מעל התקנה קיימת ואל תורידו גרסה. אין עדכון מתוך האפליקציה שעובד היום: מסך העדכונים קיים בבנייה 1.1.0, אך ללא עוגן אמון מאושר הוא נכשל סגור ואינו מוריד או מתקין דבר. לפני עדכון ידני רשמו רשימה פרטית של ההעדפות; אין הבטחה שהעדכון ישמור אותן.
- **הסרה:** קודם משחזרים או מפעילים בית חלופי מופעל ומאומת, מאמתים Home ואתחול בזמן שמסך עדיין מותקנת, מבטלים הרשאת שימוש ואז מסירים. הסרה מוחקת העדפות והיסטוריה מקומית. אם אין בית חלופי עובד, לא מסירים את מסך.
- **שמירה ושחזור:** בבנייה 1.1.0 המותקנת קיימים גיבוי ושחזור מקומיים מוצפנים בפורמט מתועד (ראו [מסמך הפורמט](docs/spec/BACKUP-FORMAT.md)); הם טרם הופצו כ-Release ציבורי ולא נבדקו מול ספק SAF/ענן אמיתי. אין להסתמך על גיבוי Android.

פרטים מלאים, פקודות והסברים בשתי השפות: [מדריך המשתמש](docs/USER-GUIDE.md).

## מה אין עדיין

- **1.1.0, קוד 2:** מותקנת מקומית על שתי הטלוויזיות; אינה Release ציבורי או APK להורדה.
- **1.2/2.1/2.2:** קוד פיתוח קיים בעץ העבודה (פרופיל, גיבוי, עדכונים כבויים, עריכה/העתקה, העברות תמונה/וידאו), אינו Release ואינו זמין להורדה ציבורית.
- **2.0 ושיקוף 3.0:** שרת פרטי קבוע פועל ב־NUC למכשירים המאושרים בלבד, עם ממשק שלט ושיקוף וידאו ניסיוני ללא שמע; אינו שירות ציבורי ואינו Release. ראו [שרת ו־Remote](docs/SERVER.md).

## בנייה מהמקור

דרישות: JDK מלא 17 או 21 עם `java`, `javac` ו-`jlink` (JRE בלבד אינו מספיק), ו-Android SDK עם API 34 ו-Build-Tools 34.0.0. השתמשו ב-[`scripts/build-local.sh`](scripts/build-local.sh) עם ה־Gradle wrapper; פירוט ופתרון תקלות ב-[RUNBOOK](docs/agent/RUNBOOK.md).

```sh
scripts/build-local.sh :app:assembleDebug --max-workers=1
scripts/build-local.sh :app:assembleRelease --max-workers=1
```

ה־APK יופיע תחת `app/build/outputs/apk/debug/app-debug.apk` או `app/build/outputs/apk/release/app-release.apk`. בניית debug נושאת חבילה נפרדת `io.github.davidrotner.masach.debug`, תווית «מסך Debug» וחתימת debug, ומותקנת במקביל ל־release. ניתן להפעיל את debug כיישום רגיל, אך רק בניית release מצהירה על HOME, ולכן debug אינו מועמד למסך הבית ואינו מתנגש בבחירת ברירת המחדל. debug אינו מעדכן התקנת 1.0 ואינו נתמך לשימוש ייצור. בניית release חתומה מקומית רק אם קיים `keystore.properties` (שאינו במעקב); בלעדיו ה־APK אינו חתום. אין להעלות מפתחות, סיסמאות או גיבויים למאגר.

## מסמכים, רישיונות ונכסים

- [מדריך המשתמש](docs/USER-GUIDE.md): התקנה ב־USB/ADB, בחירת בית ושחזור בשני הדגמים, הרשאות, עדכון, הסרה, תקלות.
- [פרטיות](docs/PRIVACY.md) ו[אבטחה ודיווח](docs/SECURITY.md).
- [שרת ו־Remote](docs/SERVER.md): מצב עתידי, לא זמין כיום.
- [הצהרות נכסים והודעות צד־שלישי](docs/ASSET-NOTICES.md), [LICENSE](LICENSE), [OFL-1.1.txt](app/src/main/assets/licenses/OFL-1.1.txt) ו-[NOTO-FONTS-NOTICES.txt](app/src/main/assets/licenses/NOTO-FONTS-NOTICES.txt).
- [מפרט](docs/spec/SPEC.md), [בדיקות Phase 0](docs/spec/PHASE-0.md), [שחזור חתימה](docs/spec/SIGNING-RECOVERY.md) ו-[RUNBOOK בנייה](docs/agent/RUNBOOK.md).
- [עיצוב Round 2](docs/design/round2/) ו[תיקיית העיצוב](docs/design/).

קוד המאגר תחת MIT. רישיון MIT אינו מעניק זכויות צד־שלישי, סימני מסחר או אישור שימוש בנכסים. הרקעים, המוקאפים והגליפים מתוארים בהצהרת הבעלים ב[הצהרות הנכסים](docs/ASSET-NOTICES.md); ארבעת הגופנים Noto מופצים תחת SIL Open Font License 1.1 עם ההודעות המצורפות. שמות שירותים ואפליקציות הם סימני מסחר של בעליהם. קרדיטים לנכסים, הצהרת הבעלים והודעות צד־שלישי: [docs/ASSET-NOTICES.md](docs/ASSET-NOTICES.md).

**חתימה לפני פרסום:** שמרו על רציפות חתימה. עדכון להתקנה קיימת חייב להיחתם באותה תעודה ובקוד גרסה גבוה יותר. אמתו את תעודת ה־APK ודרשו גיבוי מוצפן ומאומת מחוץ למכשיר, עם יעד שאושר במפורש, לפני פרסום. אין להחליף את מפתח החתימה אוטומטית. ראו [שחזור חתימה](docs/spec/SIGNING-RECOVERY.md) ו-[Phase 0](docs/spec/PHASE-0.md).

---

<a id="english"></a>
## English

<table>
  <tr>
    <td width="50%"><img src="docs/design/round2/home.jpg" alt="Masach design render: landscape wallpaper, clock, Hebrew date and app row"></td>
    <td width="50%"><img src="docs/design/round2/control-center.jpg" alt="Masach design render of the control centre cards"></td>
  </tr>
</table>

These are anonymous design renders from the approved reference, not screenshots of the installed build. The current interface differs in places; see the [design directory](docs/design/round2/).

**Masach** is a quiet Android TV home screen: one wallpaper, your apps, a clock and a date. No ads, recommendations or "Continue watching" row. Hebrew and RTL first.

**Release status (2026-12-17):** version 1.1.0, version code 2 (locally built and signed with the production certificate), is installed on both verified boxes and both are connected to a permanent private NUC hub restricted to approved devices. There is no public release, public tag or official APK download yet. The installed build also includes working-tree features beyond 1.1 (versioned profile, local encrypted backup/restore, an Updates screen that fails closed without an approved trust anchor, pairing, remote and experimental video-only mirroring). Versions 1.2, 2.1, 2.2 and 3.0 are not releases and are not available as a public download.

| | |
|---|---|
| Package | `io.github.davidrotner.masach` |
| Minimum | Android 9, API 28 |
| Target | API 34 |
| Verified devices | Xiaomi Mi Box S (MIBOX4), Android 9; STRONG LEAP-S1, Android 14 |
| License | MIT, see [LICENSE](LICENSE) |

### What the current code does

- Hebrew home screen with clock, Gregorian date, time-of-day greeting and a photo wallpaper. Installed 1.0 uses a generic greeting. Current 1.1 work includes a local nickname editor with previews for the four device-clock periods.
- Five bundled wallpapers, selected from the control centre: preview with left/right, OK applies and saves, Back cancels.
- App grid refreshed from the system. Apps declaring `LAUNCHER` or `LEANBACK_LAUNCHER` appear, together with a Settings tile that remains available even when no other app is visible. Category glyphs are a fallback when no installed icon or banner is available.
- Explicit app selection: OK toggles, Left jumps to Save, Back cancels. Newly installed apps stay hidden after you save an explicit selection until you enable them again.
- Reorder: long OK starts moving items, arrows move, OK saves and Back restores the previous order.
- App switcher: long Back shows running app processes and recent launches. On Android 14 the action opens app details for stopping; Android 9 also offers a background-close request. System Settings is protected.
- Control centre opens with MENU or Up from the top row (when no reorder is active): app selection, memory, storage, temperature, background motion, remote key test and wallpaper selection. Current 1.1 work adds nickname and About cards. Background motion is off by default. Long OK is for reorder, not the control centre.
- About screen (in the installed 1.1.0 build; not in 1.0): version name, code, channel, Git revision and pairing status, plus credits and licenses read locally from the APK. Credits and licenses work offline; opening the GitHub repository happens only on a press through an external browser, if installed.
- The remote test shows the key name and `keyCode`/`scanCode` on screen. It neither sends nor stores input.
- No ads, telemetry, WebView or Play Services requirement. Version 1.0 had no internet permission; the installed 1.1.0 build adds network/update permissions for the private hub and update path (see Permissions and privacy).

### Download and installation

**There is no public download at this time.** The official release source is [GitHub Releases](https://github.com/davidrotner/masach-launcher/releases). When a signed release is published it will be listed there with a whole-file APK SHA-256 digest (separate from the signer certificate fingerprint) and release notes. Do not install APKs from unofficial sources or mirrors. The existing 1.1.0 code 2 installation was deployed directly to the verified boxes and is not offered as a public download.

**Safe install order, briefly:**

1. Check model, Android version, free space and firmware. Verified devices are listed in the [user guide](docs/USER-GUIDE.md#devices-en).
2. Install an official signed APK and open it as a normal app first. Do not disable the stock launcher and do not install a debug build over an existing production install.
3. Confirm D-pad navigation, app launch and access to Android Settings.
4. Choose Masach as Home through the supported system mechanism: select "Always" when Home is pressed, or use Settings → Apps → Default apps → Home app (labels vary by firmware).
5. Only if the firmware ignores that choice, use the advanced path: identify the previous Home package and component **on the actual device and firmware**; do not assume they match another device or copy a package name from one. Verify independent recovery access, including a way to re-enable a disabled package, and obtain explicit consent. If the component or recovery path is unknown, stop and do not disable anything or change Home. There is no blanket disable command. On MIBOX4 PI.3933 the stock Google Home has higher priority than `set-home-activity`.
6. Before removing Masach or applying a major update, restore or enable a working alternative Home (the original or another verified one), verify Home and a reboot while Masach is still installed, then revoke permissions and remove it. If recovery fails, leave Masach installed. Full USB, ADB and recovery instructions for both models are in the [user guide](docs/USER-GUIDE.md).

**Important about the tested devices:** on both verified devices (MIBOX4 and LEAP-S1), the stock Google Home is installed but disabled for user 0, while Masach 1.1.0 is the default ([Phase 0](docs/spec/PHASE-0.md)). That is the tested configuration, not an instruction to disable a stock launcher on another device. **Without ADB** you cannot re-enable a package that was disabled; if the stock Home is disabled and ADB is unavailable, do not uninstall Masach, revoke usage access or clear data — keep Masach and Settings reachable and seek help.

ADB and wireless debugging are maintenance tools, not a daily requirement. Turn debugging off when finished. On some Xiaomi firmware USB debugging may interrupt power on the USB port.

### Permissions and privacy

The app requests only:

- **Usage access** (`PACKAGE_USAGE_STATS` / AppOps `GET_USAGE_STATS`): optional. It lets the switcher include apps used during the last 24 hours. Running processes and local launches still work without it. Grant or revoke it in Settings → Apps → Special app access → Usage access, or with ADB (replace `<serial>` with the identifier shown by `adb devices`):
  ```sh
  adb -s <serial> shell appops set io.github.davidrotner.masach GET_USAGE_STATS allow
  adb -s <serial> shell appops set io.github.davidrotner.masach GET_USAGE_STATS default
  ```
- **Kill background processes** (`KILL_BACKGROUND_PROCESSES`): a normal permission with no prompt. It is used only by the older "close background" action; Android 11+ restricts it, and Android 14 opens the app switcher instead. A full force stop is only done from Android app details.

Version 1.0 had no internet permission. The installed 1.1.0 build also declares `INTERNET`, `ACCESS_NETWORK_STATE`, `RECEIVE_BOOT_COMPLETED`, `REQUEST_INSTALL_PACKAGES` and `POST_NOTIFICATIONS`: network use is limited to the private hub you paired with and the update path, which fails closed until an approved trust anchor exists. There is no user-files, location, account, contact or microphone permission. Preferences stay in app-private storage (`SharedPreferences` named `masach`, including a versioned `profile` document): nickname, order, selection and local history. Android backup is disabled and app data is excluded from device transfer. The 1.1.0 build includes user-initiated local encrypted backup/restore through SAF; there is no Masach cloud backup. See the [privacy policy](docs/PRIVACY.md).

### Update, uninstall and recovery

- **Update:** only an APK signed with the same certificate and a higher version code. Check separately: package name and version code (`aapt2 dump badging "masach.apk"`), signer certificate SHA-256 (`apksigner verify --verbose --print-certs "masach.apk"`, the `Signer #1 certificate SHA-256 digest` line) and whole-file APK SHA-256 (`sha256sum "masach.apk"`). These are two different SHA-256 values: the known signing certificate fingerprint for both verified 1.0 installs is `c7b6f8496613cbdfc35cbdfb5cfdef54723dc58c3df2cf7ba772ccf3a41d05d2`, while the APK file digest is published separately in release notes. `aapt2` and `apksigner` come with Android SDK Build-Tools 34.0.0. Never install a different key over an existing install and never downgrade. There is no working in-app update today: the Updates screen exists in 1.1.0, but without an approved trust anchor it fails closed and downloads or installs nothing. Before a manual update, record a private checklist of preferences; no retention is promised.
- **Uninstall:** first restore or enable a working, verified alternative Home, verify Home and a reboot while Masach is still installed, revoke usage access, then uninstall. Uninstalling deletes local preferences and history. If no working fallback exists, keep Masach installed.
- **Backup and restore:** the installed 1.1.0 build includes local encrypted backup/restore in the documented format (see [backup format](docs/spec/BACKUP-FORMAT.md)); it has not been released publicly and has not been tested against a real SAF/cloud provider. Do not rely on Android backup.

Full details and commands in both languages: [user guide](docs/USER-GUIDE.md).

### Not available yet

- **1.1.0, code 2:** installed locally on both TVs; not a public Release or downloadable APK.
- **1.2/2.1/2.2:** development code exists in the working tree (profile, backup, fail-closed updates, editing/copy, image/video transfers); not a Release and not publicly downloadable.
- **2.0 and mirroring 3.0:** a permanent private hub runs on the NUC only for approved devices, serving the remote UI and experimental video-only mirroring without audio; it is not a public service or Release. See [server and remote](docs/SERVER.md).

### Build from source

Requirements: full JDK 17 or 21 with `java`, `javac` and `jlink` (a JRE alone is not enough), and Android SDK with API 34 and Build-Tools 34.0.0. Use [`scripts/build-local.sh`](scripts/build-local.sh) with the Gradle wrapper; details and troubleshooting are in the [RUNBOOK](docs/agent/RUNBOOK.md).

```sh
scripts/build-local.sh :app:assembleDebug --max-workers=1
scripts/build-local.sh :app:assembleRelease --max-workers=1
```

The APK lands in `app/build/outputs/apk/debug/app-debug.apk` or `app/build/outputs/apk/release/app-release.apk`. A debug build uses a separate package `io.github.davidrotner.masach.debug`, the label מסך Debug and debug signing, and installs in parallel with release. Debug is launchable as a normal app, but only the release build declares HOME, so debug is not a Home candidate and does not collide in Home/default-launcher selection. Debug does not update an installed 1.0 build and is unsupported for production use. A release build is locally signed only when `keystore.properties` exists (gitignored); otherwise the APK is unsigned. Never commit keys, passwords or backups.

### Documents, licenses and assets

- [User guide](docs/USER-GUIDE.md): USB/ADB install, Home selection and recovery on both models, permissions, update, uninstall, troubleshooting.
- [Privacy](docs/PRIVACY.md) and [security/reporting](docs/SECURITY.md).
- [Server and Remote](docs/SERVER.md): future status, not available now.
- [Asset and third-party notices](docs/ASSET-NOTICES.md), [LICENSE](LICENSE), [OFL-1.1.txt](app/src/main/assets/licenses/OFL-1.1.txt) and [NOTO-FONTS-NOTICES.txt](app/src/main/assets/licenses/NOTO-FONTS-NOTICES.txt).
- [Specification](docs/spec/SPEC.md), [Phase 0 evidence](docs/spec/PHASE-0.md), [signing recovery](docs/spec/SIGNING-RECOVERY.md) and [build RUNBOOK](docs/agent/RUNBOOK.md).
- [Round 2 design](docs/design/round2/) and [design directory](docs/design/).

Repository code is MIT licensed. MIT does not grant third-party rights, trademarks or blanket permission for assets. Backgrounds, mockups and glyphs are described in the owner declaration in the [asset notices](docs/ASSET-NOTICES.md); the four Noto fonts are distributed under SIL Open Font License 1.1 with the bundled notices. Service and app names are trademarks of their owners. Asset credits, owner declaration, and third-party notices: [docs/ASSET-NOTICES.md](docs/ASSET-NOTICES.md).

**Signing before publication:** preserve signing continuity. Updates for existing installs must use the same certificate and a higher version code. Verify the APK certificate and require a verified encrypted off-host backup, with an explicitly approved destination, before publishing. Do not replace the signing key automatically. See [signing and recovery](docs/spec/SIGNING-RECOVERY.md) and [Phase 0](docs/spec/PHASE-0.md).
