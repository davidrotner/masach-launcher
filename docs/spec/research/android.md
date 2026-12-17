# שליטה מרחוק במסך ב־Android TV

**המלצה לגרסה הראשונה** לתמוך בניווט ובפתיחת אפליקציות כשמסך הבית של מסך מוצג. להציג בשלט אילו פעולות זמינות כרגע. בחירה במסך כברירת המחדל אינה מקנה שליטה באפליקציות אחרות.

נכון ל־15.12.2026, לפי תיעוד וקוד בלבד. בדיקות הקבלה שלהלן טרם בוצעו במכשירים. [הגדרות הבנייה](../../../app/build.gradle.kts) מגדירות מינימום 28 ויעד 34. [המניפסט](../../../app/src/main/AndroidManifest.xml) מצהיר על HOME, גישה לנתוני שימוש והרשאה לסיום תהליכי רקע. אין בו הרשאת INTERNET או שירות שליטה. הטבלה מתארת יכולות אפשריות לאחר פיתוח.

## יכולות לפי הרשאה

| פעולה ותנאי | Android 9 · API 28 | Android 14 · API 34 | בדיקת קבלה |
|---|---|---|---|
| ניווט רגיל בתוך מסך | חצים, אישור, חזרה ופתיחת אפליקציה דרך פעולות הממשק | זהה. [פתיחה מהרקע מוגבלת](https://developer.android.com/guide/components/activities/secure-bal) | להשוות לשלט פיזי ב־RTL. לאחר פתיחת אפליקציה אחרת, חץ לא ישנה בחירה נסתרת במסך |
| ניווט מחוץ למסך עם [שירות נגישות](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService) שהמשתמש הפעיל | בית וחזרה. אין פעולות חצים גלובליות. אפשר לנסות פעולות על רכיבי ממשק נגישים בלבד עם גישה לתוכן החלון | גם חצים ואישור מ־API 33, בכפוף לזמינות ב־getSystemActions | לבדוק תזוזת מוקד בפועל בשתי אפליקציות ובנגן. בכיבוי השירות להסיר שליטה גלובלית מיד. בית חוזר למסך הבית שנבחר |
| טקסט במקלדת שהמשתמש בחר | [commitText](https://developer.android.com/reference/android/view/inputmethod/InputConnection) בשדה פעיל שתומך בקלט | זהה | לבדוק עברית ואנגלית בחיפוש. לחסום שדות סיסמה ולדחות פקודה בהיעדר שדה |
| צילום חלון מסך בלבד, ללא הרשאה מיוחדת | [PixelCopy](https://developer.android.com/reference/android/view/PixelCopy) אחרי ציור החלון | זהה | לאחר מעבר לאפליקציה אחרת לדחות בקשה ולמחוק תצוגה ישנה |
| שיתוף תצוגה באישור מקומי דרך [MediaProjection](https://developer.android.com/media/grow/media-projection) | לבקש אישור לכל שיתוף | אישור חדש לכל הפעלה. ביעד 34 נדרש שירות קדמי מסוג mediaProjection עם FOREGROUND_SERVICE ו־FOREGROUND_SERVICE_MEDIA_PROJECTION. אסור למחזר אסימון | לבדוק סירוב, עצירה והפעלה מחדש. להפסיק שידור ולנקות תמונה בעצירה. לכבד [FLAG_SECURE](https://developer.android.com/security/fraud-prevention/activities) גם אם מתקבל אזור שחור |
| צילום באמצעות שירות נגישות | GLOBAL_ACTION_TAKE_SCREENSHOT מפעיל צילום מערכת בלי להחזיר תמונה לשלט | [takeScreenshot](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#takeScreenshot(int,java.util.concurrent.Executor,android.accessibilityservice.AccessibilityService.TakeScreenshotCallback)) מ־API 30 עם canTakeScreenshot | לבדוק דחייה ותוכן מוגן. להעדיף שיתוף מפורש ולוותר על הרשאת צילום בנגישות |
| התעוררות ללא הרשאת מערכת | [setTurnScreenOn](https://developer.android.com/reference/android/app/Activity#setTurnScreenOn(boolean)) מותנה בחלון שיחזור להיות גלוי ופעיל | אותו תנאי, בנוסף למגבלות פתיחה מהרקע | להפריד בין מכשיר ער עם צג כבוי, המתנה ושינה עמוקה. לבדוק קבלת פקודה והדלקת צג בנפרד עם [HDMI‑CEC](https://source.android.com/docs/devices/tv/hdmi-cec) פעיל וכבוי. אין הבטחה להדלקה מרחוק |
| סיום תהליכי רקע עם KILL_BACKGROUND_PROCESSES | [killBackgroundProcesses](https://developer.android.com/reference/android/app/ActivityManager#killBackgroundProcesses(java.lang.String)) עשויה לסיים תהליכי רקע. המערכת יכולה להפעילם מחדש | אפליקציה רגילה יכולה לסיים רק תהליכים שלה | להפעיל נגן ולחזור הביתה. אין להציג אישור שהנגן נסגר. להסיר פעולת סגירה של אפליקציות אחרות ב־14 |
| בחירת בית באישור המשתמש | לפתוח [בחירת בית](https://developer.android.com/reference/android/provider/Settings#ACTION_HOME_SETTINGS) אם קיימת | לבדוק זמינות [ROLE_HOME](https://developer.android.com/reference/android/app/role/RoleManager#ROLE_HOME), לבקש בחירה ולאמת שהתקבלה | לבדוק ביטול, לחיצה על בית מתוך נגן, אתחול וחזרה לבית המקורי. אם היצרן חסם בחירה, לשמור גישה דרך רשימת האפליקציות |
| ניהול ארגוני או שילוב יצרן | [מנהל מכשיר ייעודי](https://developer.android.com/work/dpc/dedicated-devices/cookbook) יכול לקבוע בית קבוע. הזרקת מקשים חופשית ועצירה כפויה תלויות ב[הרשאות מערכת נפרדות](https://android.googlesource.com/platform/frameworks/base/+/3e7d977/core/res/AndroidManifest.xml) | זהה | בהתקנה צרכנית רגילה אין להציע יכולות אלה, גם כשהמשתמש בחר במסך כבית |

בקוד הקיים, SystemMetrics.kt ו־HomeScreen.kt קוראים ל־killBackgroundProcesses. הקריאה אינה מחזירה אישור סגירה. עדיף להציע "חזרה לבית" כשאפשר או לפתוח את פרטי האפליקציה לעצירה ידנית.

## תנאי הפצה ובדיקות

לפי [מדיניות Google Play](https://support.google.com/googleplay/android-developer/answer/16558241?hl=en), לפני שילוב נגישות יש לבחון חלופה מצומצמת יותר. מסך מיועדת לקהל הרחב ולכן אין לסמן אותה ככלי ייעודי לאנשים עם מוגבלות. אם משלבים שירות כזה יש לתעד אותו בדף החנות, להגיש הצהרה וסרטון הדגמה, ולהסביר בתוך האפליקציה איזה מידע נגיש לשלט ולמי הוא מועבר. לקבל הסכמה מפורשת לפני ההפעלה. להגביל כל פעולה לפקודה ישירה של המשתמש. אין ודאות שהחנות תאשר את השימוש. לבדוק שוב את [דרישת היעד ל־TV](https://developer.android.com/google/play/requirements/target-sdk) לפני הגשה ולוודא שההפצה מסווגת כ־TV.

להריץ כל שורה על מכשיר פיזי מכל גרסה, לתעד דגם, גרסת קושחה, הרשאות ותוצאה בפועל. לבדוק גם שלט שלא צומד וניתוק צימוד בזמן שיתוף. בשני המקרים יש לחסום פקודות והעברת תמונות. כשאין אישור לביצוע, להציג "לא התקבל אישור" ולהימנע משליחה כפולה.
