# RUNBOOK — בנייה מקומית

[מפת הפרויקט](README.md) · [בדיקות הפצה](../spec/RELEASE-CHECKS.md) · [שחזור חתימה](../spec/SIGNING-RECOVERY.md)

לפני עבודה בדקו את הענף ואת הפער מול הגרסה הציבורית. לאחר שחרור עדכנו את [מצב הגרסאות](CURRENT_STATE.md) ואת [יומן השינויים](../CHANGELOG.md). התקנה על מכשיר דורשת אימות נפרד.

## דרישות

- **JDK מלא 17 או 21** עם `java`, `javac` ו-`jlink`. JRE בלבד (למשל ברירת המחדל של Host) אינו מספיק: Gradle נופל על `jlink` חסר או על `compileDebugJavaWithJavac`.
- Android SDK עם API 34 (`platforms/android-34`, `build-tools/34.0.0`), דרך `local.properties` או `ANDROID_HOME`/`ANDROID_SDK_ROOT`.
- Gradle wrapper 8.9 נכלל בריפו; אין צורך בהתקנת Gradle נפרדת.

## פקודות בנייה

השתמשו ב-[`scripts/build-local.sh`](../../scripts/build-local.sh) במקום `./gradlew` ישירות. הסקריפט בוחר JDK מלא ומפעיל את ה-wrapper עם אותם ארגומנטים, בלי לשנות הגדרות גלובליות או קבצי Gradle.

```sh
scripts/build-local.sh :app:assembleDebug --max-workers=1
scripts/build-local.sh :app:testDebugUnitTest --max-workers=1
scripts/build-local.sh :app:lintDebug --max-workers=1
scripts/build-local.sh :app:assembleRelease --max-workers=1
```

אימות מהיר:

```sh
scripts/build-local.sh --version
```

הפלטים: `app/build/outputs/apk/debug/app-debug.apk` ו-`app/build/outputs/apk/release/app-release.apk`. Release נחתם מקומית רק אם קיים `keystore.properties` (לא במעקב); בלעדיו ה-APK אינו חתום. אין להעלות מפתחות או סיסמאות למאגר.

## בחירת JDK ועקיפה מפורשת

סדר החיפוש של הסקריפט:

1. `JAVA_HOME` מפורש, אם הוגדר. אם הוא לא JDK מלא או לא בגרסה 17/21 — הסקריפט נעצר עם שגיאה ברורה ואינו נופל בשקט ל-JDK אחר.
2. Android Studio עם ה-JBR המצורף (`$ANDROID_STUDIO_HOME/jbr`, מיקומי התקנה נפוצים ו-Toolbox/Flatpak/Snap).
3. `javac` מלא ב-`PATH`, ואז JDK מלא מותקן תחת `/usr/lib/jvm`, `/opt`, `~/.jdks`, `~/.sdkman`, `~/.gradle/jdks` או macOS.

ל-JDK זמני או מותקן במקום אחר, הגדירו `JAVA_HOME` רק לפקודה:

```sh
JAVA_HOME=/path/to/full-jdk-21 scripts/build-local.sh :app:assembleDebug --max-workers=1
JAVA_HOME=/path/to/full-jdk-21 scripts/build-local.sh --version
```

הסקריפט אינו מוריד JDK, אינו מתקין חבילות ואינו נוגע ב-`JAVA_HOME` או ב-`PATH` של הסשן שמחוץ לפקודה.

## תקלות

| שגיאה | טיפול |
|---|---|
| `JAVA_HOME=... is not a full JDK (missing: javac jlink)` | ה-`JAVA_HOME` מצביע ל-JRE או ל-JDK חלקי. הפנו ל-JDK מלא 17/21 או ל-JBR של Android Studio. |
| `No full JDK 17 or 21 found ...` | אין JDK מלא במיקומים המוכרים. התקינו/חלצו JDK מלא 17/21 והפעילו עם `JAVA_HOME=...`. |
| `JAVA_HOME=... is not a supported full JDK` | הגרסה אינה 17 או 21. השתמשו ב-JDK 17/21. |
| Gradle לא מוצא SDK / `sdk.dir` | בדקו `local.properties` או `ANDROID_HOME`/`ANDROID_SDK_ROOT` ושה-API 34 מותקן. |

---
*עודכן: 2026-12-16*
