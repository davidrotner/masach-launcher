# מדיניות פרטיות | Privacy policy

בבנייה הביתית המעודכנת, טלפון מצומד כבעל החדר יכול לקבל צילום של מסך הבית בלי אישור נוסף בטלוויזיה. התמונה אינה כוללת אפליקציות אחרות ונמסרת פעם אחת. מי שמחזיק בטלפון פתוח עם חיבור בעלים יכול גם לערוך את הבית ולשלוט בהפעלה ובכיבוי.

> **עדכון ל־1.2.2 · 18.12.2026** · [התקנה ועדכון](../README.md) · [מצב הגרסאות](agent/CURRENT_STATE.md)
>
> התיאורים בהמשך של גרסאות 1.0 ו־1.1, היעדר הפצה ציבורית ואישור צימוד בשלט הם היסטוריים. בחיבור טלפון סורקים בטלוויזיה את ה־QR ולוחצים על ״חיבור״ בטלפון. הקוד זמני ומקנה גישה. אין לשתף אותו. שירות הנגישות האופציונלי בודק את מבנה החלון במכשיר לצורך ניווט באפליקציות. ניתן לכבות אותו בהגדרות הנגישות.
>
> **1.2.2 · 2026-12-18** · Earlier release and TV pairing instructions below are historical. [Installation and updates](../README.md#english). Scan the TV QR and confirm on the phone. Keep this temporary code private. Optional app navigation inspects window structure locally and can be disabled in Accessibility settings.

[עברית](#hebrew) · [English](#english)

עודכן: 17.12.2026. על שני המכשירים שנבדקו מותקנת גרסה 1.1.0, קוד 2 (בנייה מקומית חתומה; אינה Release ואינה APK ציבורי). הבנייה כוללת פרופיל מקומי בגרסה, גיבוי ושחזור מקומיים מוצפנים, מסך ומנוע עדכונים (ללא עוגן אמון מאושר, ולכן מסלול העדכון נכשל סגור), וצימוד לשרת פרטי קבוע ב־NUC בגישה מוגבלת למכשירים שאושרו. השרת מאפשר שלט ושיקוף וידאו ניסיוני ללא שמע; אין שום שירות ציבורי, ענן או טלמטריה של מסך. אין Release ציבורי או APK רשמי.

---

<a id="hebrew"></a>
## עברית

### בקצרה

מסך אינו דורש חשבון, אינו מציג פרסומות ואין בו אנליטיקה, טלמטריה או דיווח קריסות. הנתונים נשמרים באחסון הפרטי של האפליקציה במכשיר, למעט קובץ גיבוי מוצפן שנשמר ביוזמת המשתמש ביעד שבחר דרך בורר המסמכים של Android (SAF), שיכול להיות אחסון מקומי או ספק ענן/סנכרון. בגרסה 1.0 לא הייתה הרשאת `INTERNET`. בבנייה 1.1.0 המותקנת מוצהרות הרשאות רשת/עדכון: מסלול העדכונים נכשל סגור עד שיוגדר עוגן אמון מאושר ואינו מוריד או מתקין דבר; הרשת משמשת רק לצימוד ולשרת הפרטי שאישרתם. אין חיבור ברירת מחדל לטלפון או לשרת ואין העלאה לחשבון או לענן.

### מה נשמר במכשיר

בהעדפות הפרטיות של האפליקציה (`SharedPreferences` בשם `masach`):

- **פרופיל בגרסה (קוד הפיתוח):** המפתח `profile` שומר מסמך JSON בסכמה גרסה 1 עם השדות `schema`, `wallpaperId`, `motionEnabled`, `selectionMode` (`all` או `selected`), `selectedPackages`, `order`, `nickname` ו-`recent` (עד 20 שמות חבילות של אפליקציות שהופעלו). `wallpaperId` הוא מזהה רקע יציב מבין חמשת הרקעים המובנים ולא אינדקס מספרי.
- **מפתחות legacy שנשמרו:** לאחר המיגרציה המפתחות הישנים `wallpaper_index`, `motion_enabled`, `visible_packages`, `order`, `recent` ו-`profile_nickname` נשארים במקומם ואינם נמחקים, כדי לאפשר חזרה לגרסה קודמת. מרגע ש-`profile` קיים הוא הקובע. בעתיד אפשר להסירם רק עם מדיניות נפרדת ומתועדת.
- **בחירה והיסטוריה:** היעדר `visible_packages` (או `selectionMode=all`) משמעו כל האפליקציות הזמינות; קבוצה ריקה מפורשת במצב `selected` אינה "כל האפליקציות". מזהי חבילות של אפליקציות שהוסרו או הוסתרו נשמרים ב-`selectedPackages` וב-`order`. `recent` שומר עד 20 שמות חבילות של אפליקציות שהופעלו, בלי כותרות תוכן, הודעות, קבצים או תוכן מסך. אם ניתנה גישת שימוש, המעבר שואל את המערכת על שמות חבילות ששימשו ב־24 השעות האחרונות ומציג אותם בזיכרון יחד עם `recent`; התוצאות מהמערכת אינן נשמרות כמאגר נפרד, אך אם מפעילים אפליקציה מהרשימה המאוחדת, שמות ממנה עשויים להיכלל בכתיבה הבאה של `recent` (עד 20). ביטול גישת השימוש מפסיק שאילתות עתידיות ואינו מוחק את `recent` המקומי.
- **כינוי מקומי:** שדה `nickname` (או `profile_nickname` לפני מיגרציה), ריק כברירת מחדל. בקוד 1.1 בפיתוח יש עורך כינוי מקומי עם מקלדת עברית/אנגלית וניקוי/תצוגה מקדימה לארבע תקופות לפי שעון המכשיר. הכינוי מנורמל בקריאה ובכתיבה (ללא רווחי קצה או תווי בקרה, עד 32 נקודות קוד), נשמר במכשיר בלבד ואינו נשלח לשרת.
- **קובץ פרופיל פגום או לא נתמך:** אם `profile` פגום, בסכמה עתידית או מכיל שדות לא מוכרים, התוכן המקורי נשמר ואינו נדרס ואינו מומר לאחור בכתיבה רגילה או בייבוא; הקריאה נופלת לערכי legacy והייצוא, הייבוא והתצוגה המקדימה נדחים סגור. אין לתקן את קובץ ההעדפות ידנית.
- **מצב עדכונים (קוד פיתוח, לא 1.0):** במנוע העדכונים נשמרים ב-`SharedPreferences` פרטיים `masach_update_engine` מצב העדכון, זמן הבדיקה המוצלחת האחרונה, בתים מקוריים של metadata חתומה וחתימה (Base64), הערות שחרור לתצוגה, שם גרסה שנדחתה ובקשת התקנה ממתינה (מזהה בקשה, קודי/שמות גרסאות); ב-`masach_update_scheduling` נשמר מצב התזמון; ב-`masach_update_install` נשמרים מזהי בקשות התקנה, קודי/שמות גרסה, זמנים ותוצאות/סיבות סגורות. לא נשמרים שם כתובות URL, נתיבי קבצים, אסימונים או סיסמאות. קובצי APK מורדים וקבצי שלב נשמרים, כשהמסלול מופעל, בתיקייה הפרטית ללא גיבוי `noBackupFilesDir/update-downloads`. כרגע אין עוגן אמון מאושר ואין בדיקה/הורדה/התקנה בפועל. כל התיקיות האלה מוחרגות מגיבוי והעברת Android של המערכת.

האפליקציה שומרת רק שמות חבילות של אפליקציות שהופעלו, לא כותרות תוכן, לא הודעות, לא קבצים ולא תוכן מסך.

### גישות מערכת ומידע נדרש

- **רשימת אפליקציות מותקנות:** נדרשת כדי להציג אפליקציות שמצהירות `LAUNCHER` או `LEANBACK_LAUNCHER` ואת אריח "הגדרות". האפליקציה אינה קוראת נתוני משתמש מהאפליקציות האלה.
- **תהליכים פעילים והפעלות אחרונות:** משמשים את מעבר האפליקציות, כולל שמירת `recent` כמתואר לעיל. ביטול הרשאת גישת השימוש מפסיק שאילתות עתידיות ואינו מוחק את `recent`.
- **זיכרון, אחסון וטמפרטורה:** קריאה בלבד. טמפרטורה נקראת מ-`/sys/class/thermal` אם הקושחה מאפשרת; אחרת מוצג "—".
- **בדיקת שלט:** מציגה על המסך את המקש שנלחץ. היא לא שומרת היסטוריית מקשים ולא שולחת אותה.
- **אודות, קרדיטים ורישיונות (קוד פיתוח):** מציגים מידע גרסה מקומי וקוראים קובצי רישיון והודעות גופנים המצורפים ל-APK. פתיחת קישור המאגר היא פעולה יזומה בלחיצה ונעשית בדפדפן חיצוני אם מותקן; האפליקציה עצמה אינה פותחת חיבור רשת למטרה זו.
- **פרופיל וגיבוי מקומי (קוד פיתוח):** קריאה וכתיבה של העדפות פרטיות במכשיר. בייצוא נפתח מסך SAF של המערכת ליצירת מסמך חדש ביעד שהמשתמש בוחר, ונכתב אליו רק קובץ מוצפן; בשחזור נפתח מסך SAF לקריאת המסמך הבודד שנבחר. אין סריקת אחסון, אין הרשאת אחסון כללית, אין בקשת הרשאת URI קבועה ואין שמירת כתובת ה-URI. הסיסמה מוקלדת על ידי המשתמש ונשמרת רק בזיכרון זמני מוסתר עד להצפנה/פענוח, ואז מנוקה; היא אינה נשמרת בקובץ, בהעדפות, בשרת או ביומן. אם קובץ גיבוי מכיל שדה רקע אישי, המערכת בודקת ומזהה אותו אך דוחה את השחזור במפורש כרקע אישי לא נתמך; אין גישה לספריית התמונות האישית של המשתמש.
- **עדכונים (קוד פיתוח):** לצורך אימות עדכון עתידי המנוע קורא זהות של ההתקנה העצמית (חבילה, גרסה, חתימה/מפתח חתימה), בודק חתימת metadata, גודל וגיבוב APK, ובודק חיבור/מדידת רשת. כרגע אין עוגן אמון מאושר ולכן אין בדיקת רשת, הורדה או התקנה. התקנה עתידית תיפתח רק לאחר אישור מקומי מפורש בטלוויזיה דרך מסך מערכת Android.
- **הגדרות מערכת:** פתיחת מסך ההגדרות, פרטי אפליקציה או הגדרות אחסון נעשית באמצעות מסכי המערכת. מהאפליקציה לא נשלחות פקודות shell.

אין גישה למיקרופון, מצלמה, מיקום, אנשי קשר, SMS, קבצים אישיים, חשבונות או סיסמאות (למעט סיסמת גיבוי שהמשתמש מקליד במכוון ואינה נשמרת).

### הרשאות

| הרשאה | סוג / היקף | שימוש | ביטול או כשאינה זמינה |
|---|---|---|---|
| `PACKAGE_USAGE_STATS` / AppOps `GET_USAGE_STATS` | אופציונלית, אישור משתמש; 1.0 והפיתוח | מעשירה את מעבר האפליקציות ביישומים ששימשו ב־24 השעות האחרונות | Settings → Apps → Special app access → Usage access, או `adb -s <serial> shell appops set io.github.davidrotner.masach GET_USAGE_STATS default` (החליפו `<serial>` במזהה שמופיע ב-`adb devices`). |
| `KILL_BACKGROUND_PROCESSES` | הרשאה רגילה; 1.0 והפיתוח | פעולת סגירת רקע בגרסאות Android ישנות; אינה משמשת לגישה למידע | אינה נדרשת לשימוש במסך; אינה מוצגת כמתג; המערכת מגבילה את הפעולה מ־Android 11. |
| `INTERNET` | רגילה; קוד הפיתוח בלבד | בדיקה/הורדה עתידית של עדכון HTTPS רשמי מ־GitHub Releases רק לאחר עוגן אמון ואימות; כרגע אין עוגן ולכן אין בקשת רשת ממסלול זה | אינה מוצגת כמתג נפרד; להסרה יש להסיר את בניית הפיתוח או לעדכן גרסה |
| `ACCESS_NETWORK_STATE` | רגילה; קוד הפיתוח בלבד | בדיקת חיבור ומדידת רשת; הורדה אוטומטית רק ברשת שאינה מחויגת ובמקום פנוי מספיק | ללא הרשאה בדיקה עדיין אפשרית אך הורדה אוטומטית כבויה |
| `RECEIVE_BOOT_COMPLETED` | רגילה; קוד הפיתוח בלבד | שמירת JobScheduler יומי במצבי בדיקה/הורדה אוטומטיים לאחר אתחול | ברירת המחדל ידנית ואינה מתזמנת עבודה; אינה נדרשת לשימוש יומי ב־1.0 |
| `REQUEST_INSTALL_PACKAGES` | גישה מיוחדת; קוד הפיתוח בלבד | פתיחת מסך אישור ההתקנה של Android לאחר אישור מקומי מפורש בטלוויזיה; אין התקנה שקטה | Settings → Apps → Special app access → Install unknown apps (או דומה, השמות משתנים) |
| `POST_NOTIFICATIONS` | הרשאת זמן ריצה ב־Android 13+; קוד הפיתוח בלבד | התראות עדכון אופציונליות מבדיקות רקע אוטומטיות, רק כשמותר להתראות | מבוקשת רק מתוך מסך "עדכונים" לבחירת המשתמש, לא בעליית האפליקציה; Settings → Apps → מסך → Notifications; מצב ידני אינו שולח התראות |

ביטול גישת השימוש מפסיק קריאות עתידיות של נתוני שימוש ואינו מוחק את `recent` המקומי. 20 ההפעלות האחרונות, הפרופיל, המפתחות הישנים, הסדר, הבחירה, הרקע, תנועת הרקע, הכינוי ומצב העדכונים הפרטי נשארים עד Clear data או הסרה. קובצי גיבוי חיצוניים שנשמרו ביעד SAF אינם נמחקים עם Clear data או הסרה.

### שמירה, גיבוי ומחיקה

- **גיבוי Android:** בקוד הנוכחי `allowBackup=false`, וכללי `backup_rules.xml` ו-`data_extraction_rules.xml` מוציאים את כל תיקיות האפליקציה מכל סוגי הגיבוי וההעברה של Android (כולל Android 12+), לרבות `masach`, `masach_update_*`, פרופיל, מפתחות legacy, היסטוריה, כינוי וקבצים ללא גיבוי. גרסה 1.0 המותקנת לא נבדקה לצורך גיבוי מערכת ואין להסתמך על גיבוי Android כדי לשמור העדפות.
- **גיבוי מקומי מוצפן (קוד הפיתוח; אינו ב־1.0):** פעולה יזומה של המשתמש דרך SAF. הקובץ מכיל רק את שדות הפרופיל: מזהה רקע יציב, מצב תנועה, כינוי מנורמל, מצב בחירת אפליקציות, קבוצה נבחרת וסדר. **אינו כולל** היסטוריית הפעלות (`recent`), נתוני שימוש, הרשאות מערכת, צימודים, מזהים/אישורים, מפתחות Keystore, כתובות רשת, שם חדר/שרת, סודות או נתונים של אפליקציות אחרות. הקובץ מוצפן לפני הכתיבה ב-PBKDF2-HMAC-SHA256 (210,000 סבבים) ו-AES-256-GCM עם salt ו-nonce אקראיים לכל הצפנה וכותרת מאומתת; אורך סיסמה 1–1024 בתים ב־UTF-8. הסיסמה אינה נשמרת במכשיר, בקובץ או בשרת ואין שחזור סיסמה; אובדן הסיסמה משמעו שלא ניתן לפענח את הקובץ. היעד נבחר על ידי המשתמש ויכול להיות תיקייה מקומית או ספק ענן/סנכרון: במקרה כזה הקובץ המוצפן ומטא־דאטה של הספק עשויים להיות מועברים, מסונכרנים או נשמרים לפי מדיניות הספק, מחוץ לשליטת מסך ומחוץ לאחסון האפליקציה. מסך אינו מעלה את הקובץ בעצמו לשרת ואין לו שרת גיבוי משלו.
- **ביטול וקובץ חלקי:** אם הייצוא בוטל לפני פתיחת יעד SAF לא נוצר קובץ. לאחר פתיחת היעד, ביטול או כשל בכתיבה/שטיפה/סגירה—אפילו עם 0 בתים—עלולים להשאיר מסמך ריק, חלקי או לא מאומת ביעד. האפליקציה מדווחת על כך ואינה מוחקת ואינה מנקה מסמכים ביעד או מסמכים אחרים; יש לבדוק או למחוק ידנית דרך מנהל הקבצים או הספק, ואין להשתמש בקובץ כזה כגיבוי תקין.
- **שחזור:** קובץ הגיבוי נבדק, מאומת ומפוענח לפני תצוגה מקדימה ללא כתיבה; סיסמה שגויה או קובץ פגום/מזויף נכשלים סגור בלי תצוגה חלקית. תצוגה מקדימה מציגה שינויים ואפליקציות חסרות; אם קטלוג האפליקציות אינו זמין, ההודעה מציינת שהבדיקה לא בוצעה ואינה מציגה רשימה שגויה. גיבוי המכיל רקע אישי נדחה במפורש כרקע אישי לא נתמך ואינו מיובא חלקית. השחזור מוחל רק לאחר אישור מפורש נפרד, בודק שהפרופיל לא השתנה מאז התצוגה (אחרת דוחה כמיושן), ומחליף רק שדות פרופיל בכתיבה אחת עם ניסיון החזרה לאחור; היסטוריית ההפעלות, סודות, צימודים והעדפות אחרות נשמרים, וכשל משאיר את המצב הקודם. אין צימוד טלפון ואין התקנת אפליקציות. המימוש נבדק בבדיקות יחידה/JVM וסימולציות בלבד, לא במכשיר, מול SAF אמיתי, ספק ענן או אתחול לאחר כשל.
- **עדכון אינו מבטיח שימור העדפות:** עדכון חתום באותה חתימה עשוי להשאיר העדפות, אך אין הבטחה. לפני עדכון רשמו רשימה פרטית לפי [מדריך המשתמש](USER-GUIDE.md); אין לשמור אותה במאגר או במקום ציבורי. הגיבוי המקומי בקוד הפיתוח אינו Release ואינו מחליף גיבוי מאושר לפני התקנת 1.0.
- **מחיקה:** Settings → Apps → מסך → Clear data / Storage → Clear data או הסרה מוחקים את ההעדפות, הפרופיל, המפתחות הישנים, הסדר, הבחירה, ההיסטוריה המקומית, מצב העדכונים הפרטי וקבצי ההורדה הפרטיים. קובצי גיבוי שנשמרו ביעד SAF חיצוני או בענן אינם נמחקים על ידי האפליקציה; יש למחוק אותם ידנית לפי הצורך, כולל עותקים בסנכרון/סל מחזור לפי מדיניות הספק. מחיקת נתוני האפליקציה אינה מוחקת נתוני שימוש שהמערכת עצמה שומרת או נתונים של אפליקציות אחרות. אם השחזור של מסך הבית נכשל, אין לנקות נתונים או להסיר את מסך.
- **מכשיר משותף:** כל משתמש Android בטלוויזיה מקבל אחסון פרטי משלו לפי כללי המערכת. אין כמה פרופילים בתוך מסך בגרסאות הקיימות; הכינוי הוא שדה תצוגה מקומי אחד. גיבוי ושחזור אינם יוצרים חשבון, צימוד או פרופיל נוסף במערכת.

### רשת, צדדים שלישיים ופרסום

- **1.0 המותקנת:** אין הרשאת אינטרנט. האפליקציה אינה פונה לשרת, אינה מורידה עדכונים ואינה בודקת גרסאות. אם לוחצים על קישור המאגר במסך הקרדיטים, המערכת פותחת דפדפן חיצוני אם מותקן; הדפדפן החיצוני הוא אפליקציה נפרדת וכפוף למדיניות הפרטיות שלו.
- **מסלול עדכונים בקוד הפיתוח:** הוכרזו `INTERNET`, `ACCESS_NETWORK_STATE`, `RECEIVE_BOOT_COMPLETED`, `REQUEST_INSTALL_PACKAGES` ו-`POST_NOTIFICATIONS`, ו-`usesCleartextTraffic="false"`. כרגע אין עוגן אמון מאושר, ברירת המחדל היא מצב ידני ואין תזמון רקע; כל בדיקה, הורדה או התקנה נדחית לפני בקשת רשת. אם בעתיד יסופק עוגן מאושר ויפורסם Release חתום, המסלול יפנה רק ל-GitHub Releases הרשמי (`https://github.com/davidrotner/masach-launcher/releases`) ב-HTTPS לצורך metadata ו-APK מאומתים, בלי פרסום, אנליטיקה או דיווח קריסות. התראות, אם יופעלו, יימסרו דרך מערכת ההתראות של Android רק בהסכמה.
- **גיבוי SAF וצדדים שלישיים:** בורר המסמכים הוא של Android והספק שנבחר (מקומי או ספק ענן/סנכרון) מנהל את הקובץ, העברתו, השמירה, הגיבוי והמחיקה לפי מדיניות הפרטיות שלו. מסך מצפין את התוכן לפני הכתיבה ואינו שומר סיסמה או הרשאת URI; אין למסך שרת ענן או חשבון משלו.
- **שרת 2.0 אופציונלי בפיתוח:** קיימת בעץ העבודה תשתית חלקית אופציונלית תחת `hub/` ו-`remote/` (שרת מקומי, SQLite, API/WSS, צימוד, מדיניות קישורים וממשק דפדפן) ורכיבי צימוד באפליקציה. אין היום שרת חי או פריסה, היא אינה מחוברת כברירת מחדל ואינה נבדקה על iPhone/Safari או מכשיר אמיתי. התכנון הוא שרת מקומי בבית בלבד, ללא ענן וללא טלמטריה חיצונית; אם יפורסם, יפורסמו מדריך התקנה, הרשאות וגבולות פרטיות מעודכנים לפני הפעלה. אין לפתוח פורטים או לחשוף מכשיר על סמך קוד פיתוח. ראו [שרת ו־Remote](SERVER.md).
- אין SDK פרסום, אנליטיקה, דיווח קריסות או מדידת שימוש.
- האפליקציה אינה דורשת Play Services, חשבון Google או שירות ענן.
- אייקונים או באנרים של אפליקציות מותקנות נטענים מהחבילות המקומיות במכשיר. רקעים וגופנים מצורפים ל-APK; אין הורדת נכסים מהרשת.

### שינויים ודיווח

אם יתווסף בעתיד שירות רשת, ייצוא או שדה מידע חדש, או אם יפורסם מסלול עדכונים/2.0, המסמך יעודכן לפני הפרסום. שאלות פרטיות או דיווח על בעיה אפשר לשלוח במאגר הפרויקט, בלי מידע אישי, ואין לפרסם קובצי גיבוי, סיסמאות, מפתחות, מזהי מכשיר או כתובות רשת. לדיווח אבטחה ראו [אבטחה ודיווח](SECURITY.md).

---

<a id="english"></a>
## English

Updated: 2026-12-17. Both verified devices now run version 1.1.0, code 2 (a locally signed build; not a Release or public APK). The build includes a versioned local profile, local encrypted backup/restore, an Updates screen/engine (no approved trust anchor, so it fails closed), environment and pairing to a permanent private NUC hub restricted to approved devices. The hub serves remote control and experimental video-only mirroring without audio; there is no public service, cloud or telemetry for Masach. No public Release or official APK exists.

### Summary

Masach requires no account, shows no ads and contains no analytics, telemetry or crash reporting. Data stays in the app's private storage on the device, except an encrypted backup file saved at the user's initiative to a destination chosen through Android's document picker (SAF), which may be local storage or a cloud/sync provider. Version 1.0 had no `INTERNET` permission. The installed 1.1.0 build declares network/update permissions: the update path fails closed until an approved trust anchor exists and downloads or installs nothing; network access is used only for pairing with and using the private hub you approved. There is no default connection to a phone or server and no account or cloud upload.

### Data stored on the device

In the app's private preferences (`SharedPreferences` named `masach`):

- **Versioned profile (development source):** key `profile` stores a JSON document with schema version 1 and fields `schema`, `wallpaperId`, `motionEnabled`, `selectionMode` (`all` or `selected`), `selectedPackages`, `order`, `nickname` and `recent` (up to 20 package names of launched apps). `wallpaperId` is a stable id among the five bundled wallpapers, not a numeric index.
- **Retained legacy keys:** after migration the old keys `wallpaper_index`, `motion_enabled`, `visible_packages`, `order`, `recent` and `profile_nickname` stay in place and are not deleted, so a rollback to an earlier version stays possible. Once `profile` exists it is authoritative. Removing them later would require a separate documented policy.
- **Selection and history:** a missing `visible_packages` (or `selectionMode=all`) means all available apps; an explicit empty set in `selected` mode is not "all apps". Package ids of removed or hidden apps remain in `selectedPackages` and `order`. `recent` stores up to 20 package names of launched apps, without content titles, messages, files or screen content. If usage access is granted, the switcher asks the system for package names used in the last 24 hours and displays them in memory together with `recent`; the system results are not stored as a separate history, but launching an app from the merged list can include package names from the merged list in the next write of `recent` (up to 20). Revoking usage access stops future queries and does not erase local `recent`.
- **Local nickname:** field `nickname` (or `profile_nickname` before migration), empty by default. Current 1.1 development source has a local nickname editor with a Hebrew/English keyboard and previews for the four device-clock periods. Nickname is normalized on read and write (no outer whitespace or control characters, at most 32 code points), stored on the device only and never sent to a server.
- **Damaged or unsupported profile file:** if `profile` is corrupt, uses a future schema or contains unknown fields, the original content is preserved and is not overwritten or silently downgraded by an ordinary edit or import; reads fall back to legacy values and export, import and preview fail closed. Do not edit preferences by hand.
- **Update state (development source, not 1.0):** the update engine stores in private `SharedPreferences` `masach_update_engine` the update mode, last successful check time, original signed metadata and signature bytes (Base64), release notes for display, deferred version name and pending install request (request id, version codes/names); `masach_update_scheduling` stores scheduling mode; `masach_update_install` stores install request ids, version codes/names, timestamps and closed outcome/reason values. No URLs, file paths, tokens or passwords are stored there. Downloaded APKs and staging files, when that path is used, live in the private non-backed-up directory `noBackupFilesDir/update-downloads`. There is no approved trust anchor now, so no check, download or install runs. All these directories are excluded from Android system backup and transfer.

The app stores only package names of apps you launched, not content titles, messages, files or screen content.

### System access and information

- **Installed app list:** needed to show apps declaring `LAUNCHER` or `LEANBACK_LAUNCHER` and the Settings tile. The app does not read user data from those apps.
- **Running processes and recent launches:** used by the app switcher, including storing `recent` as described above. Revoking usage access stops future queries and does not erase `recent`.
- **Memory, storage and temperature:** read-only. Temperature is read from `/sys/class/thermal` when firmware allows; otherwise it shows "—".
- **Remote test:** shows the pressed key on screen. It does not store or send a key history.
- **About, credits and licenses (development source):** show local version metadata and read license and font-notice files bundled in the APK. Opening the repository link is user-initiated and happens in an external browser if installed; the app itself does not open a network connection for that purpose.
- **Profile and local backup (development source):** reads and writes private preferences on the device. Export opens the Android SAF screen to create a new document at a user-chosen destination and writes only an encrypted file there; restore opens SAF to read only the selected document. There is no storage scan, no broad storage permission, no persistable URI permission request and no stored URI. The password is typed by the user and held only in hidden temporary memory until encryption/decryption, then wiped; it is not stored in the file, preferences, a server or logs. If a backup file carries a personal-wallpaper field, the app inspects and identifies it but explicitly rejects restore as unsupported personal wallpaper; it does not access the user's personal photo library.
- **Updates (development source):** for future update verification the engine reads its own installed identity (package, version, signature/signing key), verifies metadata signature, size and APK digest, and checks connectivity/metering. Currently there is no approved trust anchor, so no network check, download or install occurs. Future installation opens only after explicit local confirmation on the TV through Android's system installer screen.
- **System settings:** opening Settings, app details or storage settings uses Android system screens. The app sends no shell commands.

There is no access to microphone, camera, location, contacts, SMS, personal files, accounts or passwords (except a backup password the user deliberately types and which is not stored).

### Permissions

| Permission | Type / scope | Use | Revocation or when unavailable |
|---|---|---|---|
| `PACKAGE_USAGE_STATS` / AppOps `GET_USAGE_STATS` | Optional, user grant; 1.0 and development | Enriches the app switcher with apps used in the last 24 hours | Settings → Apps → Special app access → Usage access, or `adb -s <serial> shell appops set io.github.davidrotner.masach GET_USAGE_STATS default` (replace `<serial>` with the identifier shown by `adb devices`). |
| `KILL_BACKGROUND_PROCESSES` | Normal permission; 1.0 and development | Older background-close action; grants no data access | Not required for use; no UI toggle; Android 11+ restricts its effect. |
| `INTERNET` | Normal; development source only | Future HTTPS check/download of an official GitHub Releases update only after an approved trust anchor and verification; no anchor exists now, so no network request occurs on this path | No separate toggle; removing it requires removing the development build or updating the app |
| `ACCESS_NETWORK_STATE` | Normal; development source only | Connectivity/metering checks; automatic download only on an unmetered network with enough free space | Without it checks can still run but automatic download stays off |
| `RECEIVE_BOOT_COMPLETED` | Normal; development source only | Keeps the daily JobScheduler job across reboot in automatic check/download modes | Manual default schedules no work; not needed for daily 1.0 use |
| `REQUEST_INSTALL_PACKAGES` | Special app access; development source only | Opens Android's install-confirmation screen only after explicit local TV confirmation; never silent install | Settings → Apps → Special app access → Install unknown apps (or similar; labels vary) |
| `POST_NOTIFICATIONS` | Runtime on Android 13+; development source only | Optional update notifications from automatic background checks, only when notifications are allowed | Requested only from the Updates screen by user choice, not at app launch; Settings → Apps → Masach → Notifications; manual mode posts no notifications |

Revoking usage access stops future usage queries and does not erase local `recent`. The last 20 launches, profile, legacy keys, order, selection, wallpaper, background motion, nickname and private update state remain until Clear data or uninstall. External backup files saved at a SAF destination are not deleted by Clear data or uninstall.

### Retention, backup and deletion

- **Android backup:** current code sets `allowBackup=false`, and `backup_rules.xml` and `data_extraction_rules.xml` exclude all app directories from every Android backup/transfer type (including Android 12+), including `masach`, `masach_update_*`, profile, legacy keys, history, nickname and non-backed-up files. Installed 1.0 was not backup-tested; do not rely on system backup to preserve preferences.
- **Local encrypted backup (development source; not in 1.0):** a user-initiated action through SAF. The file contains only profile fields: stable wallpaper id, motion setting, normalized nickname, app selection mode, selected set and order. It **excludes** launch history (`recent`), usage data, system permissions, pairings, ids/approvals, Keystore keys, network addresses, room/server names, secrets or other apps' data. The file is encrypted before writing with PBKDF2-HMAC-SHA256 (210,000 iterations) and AES-256-GCM using fresh random salt/nonce per encryption and an authenticated header; password length is 1–1024 UTF-8 bytes. The password is not stored on the device, in the file or on a server and there is no password recovery; a lost password means the file cannot be decrypted. The destination is chosen by the user and may be a local folder or a cloud/sync provider: in that case the encrypted file and provider metadata may be transmitted, synced or retained under the provider's policy, outside the screen's control and outside app storage. The screen does not upload the file to a server itself and has no backup server of its own.
- **Cancellation and partial file:** if export is cancelled before opening a SAF destination, no file is created. Once the destination is opened, cancellation or a write/flush/close failure—even with 0 bytes—may leave an empty, partial or unconfirmed document at the destination. The app reports this truthfully and never deletes or cleans destination or unrelated documents; inspect or delete it manually via the file manager or provider, and do not treat it as a valid backup.
- **Restore:** the backup file is checked, authenticated and decrypted before a side-effect-free preview; a wrong password or corrupt/tampered file fails closed with no partial preview. Preview shows changes and missing apps; if the app catalog is unavailable, the message says missing packages were not checked instead of showing a false list. A backup containing a personal wallpaper is explicitly rejected as unsupported personal wallpaper and not partially imported. Restore applies only after a separate explicit confirmation, checks that the profile has not changed since preview (otherwise rejects as stale), and replaces only profile fields in one write with rollback attempted on failure; launch history, secrets, pairings and other preferences are preserved, and failure leaves the previous state. No phone pairing and no app installation occurs. The implementation is covered only by JVM/unit tests and simulations, not device tests, a real SAF/cloud provider or restart after failure.
- **Updates do not promise retention:** a same-signature update may keep preferences, but retention is not guaranteed. Before updating, record a private checklist as described in the [user guide](USER-GUIDE.md); do not store it in the repository or a public place. Local backup in development source is not a Release and is not a substitute for an approved backup before installing 1.0.
- **Deletion:** Settings → Apps → Masach → Clear data / Storage → Clear data or uninstall deletes preferences, profile, legacy keys, order, selection, local history, private update state and private download files. Backup files saved to an external SAF destination or cloud are not deleted by the app; delete them manually as needed, including synced copies/trash according to the provider's policy. Clearing app data does not delete system usage data or other apps' data. If Home recovery fails, do not clear data or uninstall Masach.
- **Shared device:** each Android user on the TV has separate private storage under Android rules. Masach does not have multiple internal profiles in current versions; the nickname is one local display field. Backup and restore do not create an account, pairing or another system profile.

### Network, third parties and advertising

- **Version 1.0:** no internet permission. The installed 1.1.0 build uses the network only for the private hub you explicitly paired with (local/Tailscale-restricted) and for an update path that fails closed without an approved trust anchor and downloads nothing. Pressing the repository link on the credits screen opens an external browser if installed; that browser is a separate app governed by its own privacy policy.
- **Update path in development source:** `INTERNET`, `ACCESS_NETWORK_STATE`, `RECEIVE_BOOT_COMPLETED`, `REQUEST_INSTALL_PACKAGES` and `POST_NOTIFICATIONS` are declared, with `usesCleartextTraffic="false"`. Currently there is no approved trust anchor, manual is the default and no background job is scheduled; every check, download or install is rejected before a network request. If an approved anchor and signed Release are supplied later, the path would contact only official GitHub Releases (`https://github.com/davidrotner/masach-launcher/releases`) over HTTPS for verified metadata and APK, without advertising, analytics or crash reporting. Notifications, if enabled, would use Android's notification system only with consent.
- **SAF backup and third parties:** Android's document picker and the provider you choose (local or cloud/sync) manage the file, its transfer, storage, backup and deletion under that provider's privacy policy. Masach encrypts the content before writing and stores neither password nor URI grant; it has no cloud service or account of its own.
- **Private hub on the NUC:** a permanent private service runs on the NUC and is reachable only from the approved iPhone (over Tailscale) and the two approved TVs (on the home LAN), using HTTPS with a public certificate and explicit source allowlisting. It stores pairings, sessions, grants and profile data locally in SQLite plus a local CA; it has no cloud relay or external telemetry. The iPhone browser UI and mirroring sender are served by this private hub. Pairing and physical approvals remain required. This is not a public service and must not be exposed to the internet. See [server and remote](SERVER.md).
- No advertising, analytics, crash reporting or usage measurement SDK.
- No Play Services, Google account or cloud service requirement.
- Installed app icons or banners load from local packages. Wallpapers and fonts are bundled in the APK; no assets are downloaded.

### Changes and reporting

If a future version adds networking, export or a new data field, or releases the update/2.0 path, this document will be updated before publication. Privacy questions or problem reports can be sent through the project repository without personal data, and do not publish backup files, passwords, keys, device identifiers or network addresses. For security reports see [security and reporting](SECURITY.md).
