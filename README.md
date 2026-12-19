# מסך · Masach

[English](#english) · [הורדת 1.2.2](https://github.com/davidrotner/masach-launcher/releases/download/tv-v1.2.2/Masach-1.2.2.apk) · [כל הגרסאות](https://github.com/davidrotner/masach-launcher/releases)

מסך בית ל־Android TV: האפליקציות שלכם, שעון, תאריך וטפט. נבנה לשימוש בשלט, עם עברית ו־RTL כברירת מחדל. בלי פרסומות, המלצות או שורת ״המשך צפייה״.

**הגרסה היציבה: [1.2.2](https://github.com/davidrotner/masach-launcher/releases/tag/tv-v1.2.2), קוד גרסה 5.** החזרה מהערות הגרסה במסך העדכונים שומרת על השורה שנבחרה. נדרש Android TV 9 ומעלה (API 28).

[תיעוד הפרויקט](docs/agent/README.md) · [מה חדש](docs/CHANGELOG.md)

<a id="screenshots"></a>
## צילומי מסך

צילומים של גרסה 1.2.2 שרצה באמולטור Android TV נקי. אלו לא הדמיות.

![מסך הבית בגרסה 1.2.2: שעון, ברכה ושורת אפליקציות עם מסגרת פוקוס](docs/screenshots/1.2.2/home.png)

![מסך ההגדרות בגרסה 1.2.2: רשימת הגדרות מימין ותצוגה מקדימה משמאל](docs/screenshots/1.2.2/settings.png)

## שימוש בשלט

- **הגדרות:** לחצו MENU, או על החץ למעלה מהשורה העליונה במסך הבית. אפשר לבחור אילו אפליקציות יוצגו, להחליף טפט ולערוך את הברכה. בדיקת השלט ופרטי המכשיר נמצאים תחת ״אודות״.
- **סידור האפליקציות:** עמדו על אפליקציה והחזיקו OK. הזיזו עם החיצים; OK שומר, חזרה מבטלת.
- **מעבר בין אפליקציות:** לחיצה ארוכה על חזרה פותחת את המחליף. הרשאת גישה לנתוני שימוש היא אופציונלית ומשמשת להצגת אפליקציות אחרונות.

## התקנה ראשונה

1. הורידו את ה־APK החתום מ־[דף ההפצה הרשמי](https://github.com/davidrotner/masach-launcher/releases/tag/tv-v1.2.2) והעבירו אותו לטלוויזיה, למשל בכונן USB.
2. פתחו אותו במנהל קבצים. אם Android מבקש, אפשרו למנהל הקבצים להתקין אפליקציות ממקור זה.
3. פתחו את מסך כאפליקציה רגילה ובדקו ניווט ופתיחת אפליקציה. רק אז בחרו בו כמסך הבית, אם המכשיר מציע את הבחירה. אל תשביתו את הלאנצ׳ר המקורי.

## עדכון או הסרה

- **עדכון מהטלוויזיה:** הגדרות ← עדכונים ← ״בדוק עכשיו״. כשההורדה מסתיימת, יש לאשר את ההתקנה בטלוויזיה. המנגנון מאמת את חתימת פרטי העדכון ואת ה־APK; אין התקנה שקטה.
- **עדכון ידני:** התקינו את ה־APK הרשמי מעל ההתקנה הקיימת, בלי להסיר אותה. בגרסה ישנה ללא מנגנון עדכון פעיל, השתמשו במסלול הזה.
- **הסרה:** בחרו קודם מסך בית חלופי שעובד, בדקו שכפתור Home מגיע אליו, ורק אז הסירו את מסך. ההסרה מוחקת את הגדרות האפליקציה המקומיות.

ההפצה הציבורית היא של אפליקציית הטלוויזיה. חיבור טלפון דורש שרת מקומי שהוגדר בנפרד; הוא לא מגיע עם התקנת ה־APK. גרסה 2.0 עדיין בפיתוח, ושיקוף מסך הוא ניסוי נפרד.

[שינויונים](docs/CHANGELOG.md) · [פרטיות](docs/PRIVACY.md) · [אבטחה](docs/SECURITY.md) · [רישיונות ונכסים](docs/ASSET-NOTICES.md) · [MIT](LICENSE)

---

<a id="english"></a>
## English

[Actual Android TV screenshots](#screenshots)

**Masach** is a remote-first Android TV launcher with your apps, a clock, a date and a wallpaper. Hebrew and RTL by default. No ads, recommendations or Continue Watching row.

**Stable: [1.2.2](https://github.com/davidrotner/masach-launcher/releases/tag/tv-v1.2.2), version code 5.** Android TV 9+ (API 28). Returning from release notes now preserves the selected row on the Updates screen.

- **Use:** Press MENU or Up from the top row to open Settings. Hold OK on an app to reorder it; OK saves and Back cancels. Hold Back to see the app switcher. Usage access is optional and adds recent apps to the switcher.
- **Install:** [Download the signed APK](https://github.com/davidrotner/masach-launcher/releases/download/tv-v1.2.2/Masach-1.2.2.apk), transfer it to the TV, and open it with a file manager. If prompted, grant that file manager permission to install from this source. Test Masach as a regular app before choosing it as Home. Leave the original launcher enabled.
- **Update:** Open Settings → Updates → Check now. Masach verifies the signed update metadata and the APK. Installation requires approval on the TV. For an older build without in-app updates, install the official APK over the existing app.
- **Uninstall:** First choose and verify a working alternative Home. Uninstalling Masach deletes its local settings.

The public release contains the TV app. The phone remote requires a separately configured local hub. Version 2.0 is under development; screen mirroring is a separate experiment.

### Build from source

Use a full JDK 17 or 21 and Android SDK 34 with Build Tools 34.0.0.

```sh
scripts/build-local.sh :app:assembleDebug --max-workers=1
```

Debug builds use a separate package and do not replace a production install. See [release verification](docs/spec/RELEASE-CHECKS.md), the [specification](docs/spec/SPEC.md) and [license](LICENSE).
