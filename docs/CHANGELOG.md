# שינויונים | Changelog

## 2.0.0, קוד 6

- הטלוויזיה שולחת לשלט בטלפון את האייקון האמיתי של כל אפליקציה. אם האייקון לא הגיע, מוצגת האות הראשונה של השם.
- השלט בטלפון קיבל עיצוב חדש: גלגל ניווט, קיצורי דרך לאפליקציות, שורת חזרה, בית ועצירה, ושורת לשוניות קבועה בתחתית המסך.
- בשרת ביתי עם חיבור ישיר לטלוויזיה, בעל החדר יכול להדליק ולכבות, לחזור למסך הבית ולשנות עוצמת קול או להשתיק. היכולות האלה תלויות בשרת הפרטי ואינן חלק מקובץ ההפצה.
- אין שינוי בצימוד, בהעדפות הקיימות או בדרישה לאישור התקנה.

## 1.2.2, קוד 5

- במסך העדכונים, יציאה מהערות הגרסה מחזירה את הפוקוס לאותה שורה. לחיצה נוספת שמאלה בתוך ההערות לא מוציאה מהן; הגלילה למעלה ולמטה נשארת זמינה.
- אין שינוי בצימוד, בהעדפות הקיימות או בדרישה לאישור התקנה.

## 1.2.1, קוד 4

- תפריט ההגדרות מציג רשימה לצד תצוגה מקדימה. מסכי המידע והעדכונים קיבלו עיצוב אחיד על רקע הטפט.

## 1.2.0, קוד 3

- נוספה בדיקת עדכונים חתומים. נתיב החיבור הפרטי נשמר במכשיר בנפרד מההפצה הציבורית.
- בחיבור טלפון דרך שרת ביתי אפשר לסרוק QR ולאשר בטלפון. שירות נגישות אופציונלי מאפשר לבעל החדר לנווט באפליקציות נתמכות.

## 1.1.0, קוד 2 — בנייה מקומית (17.12.2026, לא Release ציבורי)

- זהות גרסה מרוכזת ב־`app/build.gradle.kts` (שם 1.1.0, קוד 2, ערוץ `stable`, מזהה Git), עם חבילת debug נפרדת, תווית `מסך Debug`, ו־HOME רק בבניית release.
- מסך אודות: שם גרסה, קוד, ערוץ, מזהה Git, מצב צימוד, קרדיט `עיצוב ופיתוח · David Rotner` וקובצי רישיונות Noto/OFL שנארזים ב־APK ונקראים מקומית.
- עורך כינוי מקומי בעברית/אנגלית עם מקלדת טלוויזיה, נרמול עד 32 נקודות קוד ותצוגה מקדימה לארבע תקופות ביום.
- פרופיל מקומי מתוגמא (`profile`, סכמה 1) עם מיגרציה מהעדפות 1.0/1.1, מצבי בחירה `all`/`selected`, שמירת חבילות שהוסרו, בחירה ריקה בטוחה (שני אריחים: בחירת אפליקציות והגדרות) ושימור סדר קיים בסידור מחדש.
- גיבוי ושחזור מקומיים מוצפנים דרך SAF: ייצוא יזום, אימות/פענוח, תצוגה מקדימה עם אישור מפורש ושחזור אטומי עם שמירת מצב קודם בכשל. היסטוריה, סודות, צימודים ומפתחות אינם נכללים.
- מסך "צימוד וחיבור": צימוד טלוויזיה לקונסולה המקומית, חיבור טלפון בעלים עם אישור פיזי בשלט, ניהול הרשאות וניתוק מקומי. תוקן היפוך RTL של מספרי התאמה וקודי צימוד בטלוויזיה.
- ממשק שלט בדפדפן ואייפון בשפת מסך: חדרים, D-pad, פתיחת אפליקציות, קישורים, עדכונים לבעלים, מדיה, התנתקות ונגישות; דף שידור Safari ניסיוני וידאו בלבד, foreground-only, ללא שמע.
- שירות hub פרטי קבוע ב־NUC תחת systemd משתמש (`masach-private-hub.service` + טיימר חידוש תעודה), מאזין רק לכתובות מוגדרות עם רשימת מקורות מפורשת (אייפון ושתי טלוויזיות), CA קבוע ו־SQLite קבוע; צימודים שורדים הפעלה מחדש.
- מסלול LAN אופציונלי בזמן בנייה (`masachHubHost`/`masachHubLanIp`) שממפה רק את שם השרת המדויק לכתובת LAN עבור צימוד, WebSocket, צילומי מסך והעברות; TLS/SNI/אימות שם נשארים על שם השרת המקורי. ברירת המחדל כבויה.
- העברות 2.2: תמונות JPEG/PNG עם מאמת sandbox, ו־וידאו MP4/H.264/AAC עם בדיקת ffprobe/ffmpeg ומקלט Media3; capability של וידאו כבוי כברירת מחדל עד בדיקת מכשיר.
- מסך ומנוע עדכונים שנכשלים סגור בהיעדר עוגן אמון מאושר; אין Release חתום או metadata ב־GitHub, ולכן אין בדיקת רשת/הורדה/התקנה בפועל.
- תיקוני איכות: 870 בדיקות JVM עוברות, lintDebug 0 שגיאות (18 אזהרות, פריט מידע אחד), בדיקות חוזים/hub/remote/Safari ואינטגרציות עוברות; תוקנו בוררי Kotlin ב־harnesses (`-all.jar`), סטאב `BuildConfig` ל־HubLanRoute, ניתוח כתובות עם query בסטטי ובדיקת verifying אסינכרונית בהעברות.

**מגבלות:** זו בנייה מקומית חתומה, לא Release ציבורי או APK להורדה. אין עדיין בדיקות קבלה מלאות במכשיר/Safari, גיבוי מוצפן מחוץ למכשיר עם בדיקת שחזור, סגירת זכויות נכסים, עוגן עדכונים מאושר או שער ביצועים <5% slow frames. שיקוף 3.0 הוא ניסוי נפרד (אפליקציית מקלט debug, וידאו בלבד, ללא שמע/רקע).

## 1.0, קוד 1 — פריסה מקומית ראשונית

- מסך בית מקומי בעברית RTL: חמישה רקעים, שעון, תאריך לועזי, ברכה לפי שעה, רשת אפליקציות, בחירת אפליקציות, סידור ארוך OK, מעבר אפליקציות בלחיצה ארוכה על Back ומרכז שליטה.
- ללא פרסומות, המלצות או "המשך צפייה"; ללא חשבון, טלמטריה או הרשאת אינטרנט.

## English

### 1.2.2, code 5

- Leaving release notes restores focus to the selected row. Left stays in the notes and Up/Down scroll.

### 1.2.1, code 4

- Settings gained a list and live preview. About and Updates share the wallpaper-backed layout.

### 1.2.0, code 3

- Signed updates and a device-local hub route. The public APK excludes household network settings.
- QR pairing with phone confirmation and optional owner navigation in supported apps through Android accessibility.

### 1.1.0, code 2 — local build (2026-12-17, not a public Release)

- Single version source (1.1.0/code 2/stable/Git revision), separate debug package and release-only HOME.
- About screen with version/code/channel/revision/pairing status, developer credit and packaged Noto/OFL license files read offline.
- Local Hebrew/English TV-keyboard nickname editor with normalized 32-code-point limit and four-period preview.
- Versioned local profile with migration from 1.0/1.1 prefs, `all`/`selected` modes, preserved removed packages, safe explicit-empty Home actions and preserved ordering.
- User-initiated local encrypted backup/restore through SAF with verified preview, explicit confirmation and atomic rollback on failure.
- Pairing and connection screen, physical-remote phone approvals, RTL bidi fix for match numbers and pairing codes.
- Branded browser/iPhone remote and experimental Safari video-only, foreground-only sender served by the private hub.
- Permanent private NUC hub under user systemd with weekly Tailscale certificate renewal timer, fixed listen addresses, explicit peer allowlist, persistent CA/SQLite.
- Optional build-time LAN route for the exact hub hostname (disabled by default) across pairing, WebSocket, screenshots and transfers, preserving original-host TLS/SNI verification.
- 2.2 JPEG/PNG and MP4/H.264/AAC transfer stack with sandboxed verification; production video capability stays off pending device codec verification.
- Fail-closed Updates screen/engine (no approved trust anchor, no signed Release metadata yet).
- Verification: 870 JVM tests, lintDebug 0 errors, contracts/hub/remote/Safari/integration suites pass; test harness fixes included.

### 1.0, code 1 — initial local deployment

- Local Hebrew RTL Home with five wallpapers, clock, Gregorian date, greeting, app grid, selection, long-OK reorder, long-Back switcher and control centre. No ads, recommendations, account, telemetry or internet permission.
