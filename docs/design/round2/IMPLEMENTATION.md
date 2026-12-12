# מסך — יישום הייצוג הנבחר

**מקור:** `masach-cinematic.zip` (אושר ב־12.12.2026). הרפרנס הוויזואלי: `home.jpg`. הרפרנס ההתנהגותי: `reference.html`. הטוקנים כפי שנמסרו: `NOTES.md`.

**מה נבנה:** אפליקציית Kotlin/Compose מלאה. לא היה קוד אפליקציה לפני הסבב הזה, ולכן המסמך הזה מתאר גם את שלד הפרויקט.

---

## 1. מבנה

```
app/src/main/java/io/github/davidrotner/masach/
  MainActivity.kt          Activity יחיד, Home intent, fullscreen
  ui/HomeScreen.kt         מצב, קלט שלט, הרכבה
  ui/WallpaperStage.kt     רקע: cross-fade, drift, parallax, blur
  ui/Rail.kt               קרוסלת רקעים + השתקפות + נקודות
  ui/Dock.kt               סרגל הזכוכית המעושנת
  ui/Chrome.kt             שעון, מיתוג, Hero, רמזים, Toast
  ui/Tokens.kt             צבעים, מידות, משכי אנימציה
  data/ImageStore.kt       פענוח תמונות + blur מוקטן
  data/AppsRepository.kt   רשימת אפליקציות + שיגור
  data/Settings.kt         שמירת הרקע (SharedPreferences)
  util/HebrewDate.kt       שעון + תאריך עברי (ICU)
  util/Glyphs.kt           8 סמלי קטגוריה כנתיבים וקטוריים
app/src/main/assets/wallpapers/   5 רקעים + 5 תמונות ממוזערות
```

---

## 2. התאמה לרפרנס

כל המידות ברפרנס הן פיקסלים ב־1920×1080. הקוד כותב אותן כמו שהן וממיר ל־dp/sp דרך `Design` (1920px ⇒ 960dp ב־320dpi).

| אלמנט | רפרנס | קוד |
|---|---|---|
| קנבס | 1920×1080 | 960×540dp × `min(w/960, h/540)` |
| רקע בסיס | `#26242A` | `Palette.Base` |
| שעון | top 73 / left 94 / 104px / 300 / ls −5 | `TopEnd`, 94, 73, `sp(104)`, Light, `sp(-5)` |
| תאריך | 27px, מרווח 17 | `sp(27)`, `px(17)` |
| מיתוג "מסך" | top 70 / right 100 / 46px / 300 | `TopStart`, 100, 70, `sp(46)` |
| קו שמפניה | 43×3, radius 5, `#E8BD90`, מרווח 12 | `px(43)`, `px(3)`, `px(2.5)`, Champagne |
| Hero | right 100 / top 204 / רוחב 610 | `padding(start=100, top=204)`, `width(610)` |
| Eyebrow | 26px `#E8DACB` | `sp(26)` |
| כותרת | 70 / 500 / lh 1.14 / ls −1.2 | `sp(70)`, Medium, `sp(80)`, `sp(-1.2)` |
| תיאור | 31 / 400 / lh 1.5 / `#F3E9DF` | `sp(31)`, `sp(46)` |
| כפתור | r40 / padding 15×30 / 25 / radius pill / `#F5E9D8` | `px(40)`, `px(15)`,`px(30)`, `sp(25)` |
| צל כפתור | `0 6 18 rgba(0,0,0,.13)` | `shadow(px(6))` |
| קרוסלה | top 503 / sides 104 / h 215 / gap 24 | זהה |
| כרטיס | h 174 / r 27 / opacity .83 לא־פעיל | `px(174)`, `px(27)`, `alpha .83` |
| פוקוס כרטיס | 4px `#FFF2DC` + הילה + scale 1.045 + lift −3 | זהה (הילה בשתי טבעות) |
| השתקפות | +5px, h 52, opacity .15 | `px(179)`, `px(52)`, `alpha .15` |
| נקודות | top 763 / 12×9 / פעיל 38 / gap 10 | זהה |
| סרגל | top 820 / sides 104 / h 145 / r 48 / padding 12×18 / gap 6 | זהה |
| זכוכית | `#b7b1b431 → #b2a3a51a → #cdc3c824`, גבול 1px `#f6e5d440` | `drawBehind` עם `Brush.linearGradient` + `Stroke` |
| פריט | h 120 / r 34 / אייקון 48 / gap 11 / 25px | זהה |
| פוקוס פריט | scale 1.075 / lift −5 / inset 3px `#FFF3DF` / גרדיאנט שמפניה | זהה |
| רמזים | bottom 61 / right 106 / 20px | זהה |
| סטטוס | bottom 61 / left 106 / 20px / .8 | זהה |
| Toast | bottom 244 / r 28 / 16×30 / 25px / 1800ms | זהה |
| מעבר רקע | 520ms ease | `tween(520)` |
| פוקוס | 220–300ms `(.2,.75,.2,1)` | `CubicBezierEasing(.2,.75,.2,1)` |

גיאומטריה: 5 כרטיסים, הפעיל `flex-grow 1.3` (בקוד: `weight` מונפש), 8 פריטים בסרגל.

---

## 3. סטיות מכוונות

1. **Blur.** ברפרנס הרקע מיטשטש כשה־dock בפוקוס. ב־Compose on API 28 אין `RenderEffect`, ובלור חי לכל פריים הוא הדבר היקר במסך. בפועל: גרסה מוקטנת (320×180) ומטושטשת מראש, נטענת פעם אחת לרקע ומצטלבת ב־320ms. עלות: 0.23MB וציור אחד.
2. **זכוכית הסרגל.** גרדיאנט שמפניה שקוף + גבול שיער + צל, בלי blur חי. מעל ה־scrim ההבדל ויזואלי זניח.
3. **עוצמת התנועה.** ה־drift ברפרנס הוא `scale 1.03→1.09`. בקוד: `1.02→1.055`, כי המקור הוא 1280×720 וגדילה של 1.09 חושפת קצוות.
4. **רזולוציית רקע.** 1280×720 (המאסטרים שאושרו) ולא בהגדלה ל־1080p. ה־GPU מבצע את ההגדלה; זהה ויזואלית, 3.7MB במקום 8.3MB לכל תמונה.
5. **שמונה אפליקציות.** כמקובל ברפרנס. רשימה אמיתית מה־PackageManager, לא שמות קשיחים.

---

## 4. תקציב זיכרון (מחושב, לא נמדד)

| רכיב | גודל |
|---|---|
| רקע נוכחי 1280×720 ARGB | 3.69MB |
| רקע נכנס בזמן cross-fade | 3.69MB |
| גרסה מטושטשת 320×180 ×2 | 0.46MB |
| 5 תמונות ממוזערות 380×214 | 1.63MB |
| **סה"כ bitmaps** | **~9.5MB** |
| APK release | 2.1MB |

יעד: PSS מתחת ל־40MB ל־UI. שאר התקציב (Compose runtime, Skia, פונטים, dex) נמדד רק על המכשיר.

---

## 5. מה נבדק ומה לא

**נבדק כאן:**
- `assembleDebug`, `assembleRelease` (R8), `lintDebug`, `testDebugUnitTest` — כולם עוברים.
- APK חתום, 2.1MB, `minSdk 28`, תווית "מסך", הרשאת HOME, בלי הרשאת INTERNET.
- 3 בדיקות יחידה על מודל הרקעים (אינדקס ברירת מחדל, clamping, שלמות נכסים).

**לא נבדק כאן:** ריצה על המכשיר. בסביבה הזו אין התקן מחובר, אין אמולטור (אין `/dev/kvm`) ואין גישה לסטרימר בזמן צפייה. לכן **לא בוצעה השוואה חזותית על מסך אמיתי ולא נמדד PSS/פריימים.**

**איך מודדים על ה־Mi Box (3 פקודות):**

```bash
./gradlew :app:assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell dumpsys meminfo io.github.davidrotner.masach | head -20
```

לפריימים:

```bash
adb shell dumpsys gfxinfo io.github.davidrotner.masach reset
# חמש דקות ניווט בשלט
adb shell dumpsys gfxinfo io.github.davidrotner.masach | sed -n '/Janky frames/p;/50th/p;/90th/p;/95th/p;/99th/p'
```

לצילום מסך להשוואה:

```bash
adb exec-out screencap -p > /tmp/masach-device.png
```

---

## 6. סיכונים ידועים

| סיכון | למה | הקלה |
|---|---|---|
| 6 צללים (5 כרטיסים + סרגל) על S905X | צל＝שכבת רינדור נוספת | אם `gfxinfo` מראה מעל 16ms: להסיר צל מהכרטיסים, להשאיר רק לפוקוס |
| `drift` של 30 שניות | ציור מסך מלא בכל פריים | כל האנימציה נקראת בתוך `graphicsLayer`, אפס רקומפוזיציה; אם עדיין יקר, לכבות בקבוע אחד |
| פענוח הרקע הראשון | ~40ms ל־JPEG 1280×720 | מוצג צבע הבסיס עד שהתמונה מוכנה; אין הבהוב לבן |
| תאריך עברי | `android.icu` עם לוח עברי | נפילה חלקה ל־Gregorian בעברית אם ה־ICU לא תומך |
| רשימת אפליקציות | `queryIntentActivities` | מתרעננת ב־ON_RESUME; אין שירות רקע |

---

## 7. מה לא נכנס, במכוון

אין הגדרות, אין חיפוש, אין קטגוריות, אין "המשך צפייה", אין פרסומות, אין Play Services, אין WebView, אין טעינת תמונות מהרשת. המסך עושה שני דברים: בוחר רקע ומשיק אפליקציה.
