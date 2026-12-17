# הצהרות נכסים והודעות צד־שלישי | מסך

**עודכן:** 16.12.2026 · [ביקורת נכסים](spec/ASSET-AUDIT.md) · [README](../README.md)

המסמך הזה מרכז את הצהרת הבעלים על מקור נכסי האמנות והסמלים, ואת הודעות הזכויות והרישיונות של ארבעת הגופנים המצורפים. המלאי המלא, בדיקות ההתאמה והפערים הפתוחים נמצאים ב[ביקורת הנכסים](spec/ASSET-AUDIT.md).

## הצהרת הבעלים: רקעים, מוקאפים וסמלים

> הרקעים והמוקאפים של הפרויקט נוצרו במיוחד עבור מסך עבור הבעלים באמצעות מחולל התמונות של OpenAI ChatGPT. לא השתמשנו במלאי חיצוני (stock). חמשת הרקעים נחתכו מהמוקאפ שנוצר, יחד עם תמונותיהם הממוזערות. שמונת סמלי הקטגוריות הגנריים נכתבו עם ChatGPT, ללא ספריית אייקונים חיצונית, והותאמו מהרפרנס אל `Glyphs.kt`. הבעלים מאשר את השימוש בהם ואת הפצתם כחלק מהאפליקציה, בכפוף לזכויות צד־שלישי.

ההצהרה מתייחסת לשמונת ה־SVG ההיסטוריים שב־`docs/design/round2/reference.html`, ובהם `screen` המקורי — מלבן מעוגל עם משולש נגינה. בקוד הנוכחי `Glyphs.kt` הנתיב `screen` הוחלף לאחר מכן במוניטור ניטרלי עם רגל, בלי משולש נגינה; הוא אינו תואם עוד ל־SVG ההיסטורי ואין במסמכים שנבדקו הצהרת מקור נפרדת עבור נתיב ההחלפה. `generic` הוא רשומה תשיעית נפרדת, והאייקונים או הבאנרים המותקנים של האפליקציות ממשיכים לקבל עדיפות בקוד.

**ייחוס וגבול ההצהרה.** זו הצהרת הבעלים (David Rotner) שנרשמה לבקשתו. היא אינה הוכחה עצמאית למקור או לזכויות, אינה אישור, חסות או שותפות מצד OpenAI, ואינה ניקוי זכויות או אישור משפטי. אין בה הענקה של זכויות צד־שלישי, סימני מסחר או רישיון גורף. רישיון MIT של המאגר חל על קוד המאגר, אבל הוא אינו מחליף הודעות של צד־שלישי, תנאי שימוש או בדיקת זכויות וסימני מסחר (trademark clearance), ואין לקרוא בו רישיון גורף (blanket grant) לנכסים שהם צד־שלישי.

### מה נמצא בקוד ובאריזה

- **רקעים:** חמישה רקעים וחמש תמונות ממוזערות, 10 קובצי JPEG תחת `app/src/main/assets/wallpapers/`: `w1_horizon`, `w2_leaf`, `w3_mountains`, `w4_city`, `w5_jellyfish`, כל אחד עם `*_thumb.jpg`. לפי ההצהרה, הם נחתכו מהמוקאפ שנוצר. לפי `docs/design/round2/NOTES.md`, ארבעה מהרקעים הם תמונות ממוזערות מוגדלות.
- **סמלים:** ב[`Glyphs.kt`](../app/src/main/java/io/github/davidrotner/masach/util/Glyphs.kt) יש תשע רשומות: שמונה קטגוריות — `film`, `layers`, `screen`, `music`, `folder`, `tv`, `globe` ו־`gear` — ורשומת גיבוי נפרדת בשם `generic`. לפי הצהרת הבעלים, שמונת סמלי הקטגוריה הגנריים — 8 ה־SVG ההיסטוריים שב־`reference.html` — נכתבו עם ChatGPT, ללא ספריית אייקונים חיצונית, והותאמו מהרפרנס אל `Glyphs.kt`; במאגר הם מופיעים כנתיבי `Path` בקוד Kotlin ולא כקובצי SVG נפרדים. `screen` בקוד הנוכחי הוחלף במוניטור מעוגל עם רגל (`M12 16v4` ובסיס `M8 20h8`) ובלי משולש נגינה, ואינו זהה ל־SVG ההיסטורי של "יוטיוב" (מלבן מעוגל עם משולש); הוא גם נבדל מ־`tv`, שיש בו משולש, מסך צר וגבוה יותר ובסיס נמוך יותר. `generic` (מסגרת מעוגלת ונקודה) אינו ברפרנס. ב־`Dock.kt` האייקון או הבאנר המותקנים מוצגים קודם, והגליפ מוצג רק כשאין אייקון או באנר מותקן; המיפוי לחבילות לא השתנה (`screen` עדיין ממופה ל־`com.google.android.youtube`). אין הצהרת מקור נפרדת מתועדת לנתיב ההחלפה של `screen`. לביקורת הטכנית והחזותית ראו [ביקורת הנכסים](spec/ASSET-AUDIT.md) ו[ביקורת הגליפים](spec/GLYPH-REVIEW.md).

### תנאי השימוש של OpenAI

- מקור רשמי: <https://openai.com/policies/terms-of-use/>. הכתובת נבדקה ב־16.12.2026 בדומיין `openai.com` והחזירה HTTP 200. בעמוד מופיעים Published: January 1, 2026 ו־Effective: January 1, 2026.
- העמוד מחיל את התנאים על השירותים של OpenAI, ובהם ChatGPT. בסעיף "Content — Ownership of content" נכתב, בין השאר, שבמידה המותרת לפי הדין המשתמש שומר על זכויותיו בקלט ובעל הזכויות בפלט (Output), ו־OpenAI מקצה לו את זכויותיה בפלט. בסעיף "Similarity of content" מצוין שפלט עשוי להיות לא ייחודי ושההקצאה אינה חלה על פלט של משתמשים אחרים או פלט צד־שלישי.
- המסמך אינו אישור מצד OpenAI לשימוש בנכסים, אינו מבטיח בלעדיות או היעדר זכויות צד־שלישי, ואינו ייעוץ משפטי. לפני פרסום יש לבדוק את הנוסח המעודכן ואת הזכויות בפועל.

## גופנים: זכויות, גרסאות וקבצים

כל ארבעת קובצי ה־TTF מופצים תחת SIL Open Font License 1.1, והערך `OS/2 fsType` הוא `0x0000` בכולם. הטבלה משקפת את שדות ה־`name` שהוטמעו בקבצים עצמם ונבדקה מולם ב־16.12.2026.

| קובץ | גופן וגרסה | הודעת זכויות היוצרים המוטמעת | מעצב ויצרן מוטמעים | שימוש | SHA-256 |
|---|---|---|---|---|---|
| [`noto_sans_hebrew_light.ttf`](../app/src/main/res/font/noto_sans_hebrew_light.ttf) | Noto Sans Hebrew Light, גרסה 3.000 (`NotoSansHebrew-Light`) | Copyright 2019 Google Inc. All Rights Reserved. | מעצב: Ben Nathan; יצרן: Google LLC; סימן מסחר: "Noto is a trademark of Google Inc." | `Type.kt` — `HebrewFont`, Light | `73efb99d4476e4cfb632898015c55fce5352134bc77f05169016a8725f44aabd` |
| [`noto_sans_hebrew_regular.ttf`](../app/src/main/res/font/noto_sans_hebrew_regular.ttf) | Noto Sans Hebrew Regular, גרסה 3.000 (`NotoSansHebrew-Regular`) | Copyright 2019 Google Inc. All Rights Reserved. | מעצב: Ben Nathan; יצרן: Google LLC; סימן מסחר: "Noto is a trademark of Google Inc." | `Type.kt` — `HebrewFont`, Normal | `436900d5ad77d33e4234247f3076eaecd25b92b9bea0519514f684140e3566a7` |
| [`noto_sans_hebrew_medium.ttf`](../app/src/main/res/font/noto_sans_hebrew_medium.ttf) | Noto Sans Hebrew Medium, גרסה 3.000 (`NotoSansHebrew-Medium`) | Copyright 2019 Google Inc. All Rights Reserved. | מעצב: Ben Nathan; יצרן: Google LLC; סימן מסחר: "Noto is a trademark of Google Inc." | `Type.kt` — `HebrewFont`, Medium | `146f27948badbfe3553ac7e8c829b4bf96bc47106ff174323d16720f2615b4e0` |
| [`noto_sans_light.ttf`](../app/src/main/res/font/noto_sans_light.ttf) | Noto Sans Light, גרסה 2.004 (`NotoSans-Light`) | Copyright 2015 Google LLC. All Rights Reserved. | מעצב: Monotype Design Team; יצרן: Monotype Imaging Inc.; סימן מסחר: "Noto is a trademark of Google LLC." | `Type.kt` — `ClockFont`, Light | `cdba47164863da01cdff6368331cab9186d96678a475542d772666d9593d82ea` |

גדלי הקבצים בהתאמה: 27,556; 26,892; 27,016; 500,520 בתים. ההודעות המוטמעות משמרות את זכויות היוצרים של הגרסאות המקומיות (2019/2015) ואינן מוחלפות בכותרת העדכנית יותר של Noto ב־Google Fonts, "Copyright 2022 The Noto Project Authors".

### קבצי הרישיון וההודעות המצורפים

- [`app/src/main/assets/licenses/OFL-1.1.txt`](../app/src/main/assets/licenses/OFL-1.1.txt) — 4,129 בתים, SHA-256 `f05e84c3000faf09cf8e445d35018b01fc0d6026953840e9398aeab501b86da2`. זהו נוסח SIL OFL 1.1 המלא. ב־16.12.2026 אומת שהוא זהה בייטים לגוף הרישיון ב[Google Fonts / Noto Sans Hebrew](https://github.com/google/fonts/blob/main/ofl/notosanshebrew/OFL.txt) וב[Google Fonts / Noto Sans](https://github.com/google/fonts/blob/main/ofl/notosans/OFL.txt). הנוסח הרשמי זמין גם ב[Open Font License](https://openfontlicense.org/open-font-license-official-text/).
- [`app/src/main/assets/licenses/NOTO-FONTS-NOTICES.txt`](../app/src/main/assets/licenses/NOTO-FONTS-NOTICES.txt) — 7,843 בתים, SHA-256 `62da2d84d37b77a3ba5bfa9b3d302a044f8c5de48a2ac3731efea77f28bc4081`. הוא מרכז את הודעות הזכויות, הזיהוי, הסימנים המסחריים והרישיון המדויקות שהוטמעו בארבעת קובצי ה־TTF, יחד עם שמות הקבצים, הגדלים, הגיבובים ומקורות הרישיון.

## אימות מול המטא־דאטה ומול APK

הבדיקה נעשתה ב־16.12.2026 בקריאה בלבד:

- **מטא־דאטה:** טבלת ה־`name` של כל אחד מארבעת קובצי ה־TTF נקראה ישירות, כולל שם משפחה, גרסה, זכויות יוצרים, מעצב, יצרן, סימן מסחר והודעת הרישיון. הערכים תואמים לטבלה ולקובץ `NOTO-FONTS-NOTICES.txt`; `OS/2 fsType` הוא `0x0000` בכולם.
- **APK debug (אימות שתועד):** הקובץ `app/build/outputs/apk/debug/app-debug.apk` (21,476,471 בתים, SHA-256 `5789a958a4895d8ae9442535235788384bb92d9f9c81f7082d4b5a414b68e02f`) מכיל:
  - `assets/licenses/OFL-1.1.txt` — 4,129 בתים, SHA-256 `f05e84c3000faf09cf8e445d35018b01fc0d6026953840e9398aeab501b86da2`, זהה למקור;
  - `assets/licenses/NOTO-FONTS-NOTICES.txt` — 7,843 בתים, SHA-256 `62da2d84d37b77a3ba5bfa9b3d302a044f8c5de48a2ac3731efea77f28bc4081`, זהה למקור;
  - את ארבעת קובצי `res/font/*.ttf` — הגיבובים זהים למקור ולטבלה שלמעלה;
  - את עשרת קובצי `assets/wallpapers/*.jpg` — הגיבובים זהים למקור ול[ביקורת הנכסים](spec/ASSET-AUDIT.md).
- **עדכון debug נוכחי (16.12.2026, קריאה בלבד):** הקובץ המקומי `app/build/outputs/apk/debug/app-debug.apk` עודכן לאחר החלפת הגליפ ומאוחסן כעת ב־21,476,471 בתים, SHA-256 `4481978a429e1bea7c26df4efd968aa38ccf34373c89da2f58727a0e0f18b6ac`. גם בו שני קובצי `assets/licenses/`, ארבעת קובצי ה־TTF ועשרת קובצי ה־JPEG זהים ל־SHA-256 שלמעלה. זהו debug בלבד, לא אימות של release חתום.
- **פער באריזה ואריזת release לא חתומה קודמת:** קובץ ה־release המקומי הישן `app/build/outputs/apk/release/app-release.apk` (SHA-256 `a49a5ee0c7304578520298009debc980c27555cba9b48252182314f27e2b458b`) נבנה לפני הוספת קבצי הרישיון ואינו כולל את `assets/licenses/`. בנפרד נבנתה ב־16.12.2026 11:15 אריזת release לא חתומה מתיק זמני מבודד תחת `/tmp/opencode/masach-release-verify-20261216` (בלי מפתחות או קבצים פרטיים): `app-release-unsigned.apk`, 2,109,617 בתים, SHA-256 `c4f5c8fecf62f7d022a70cb38be645668a88b78f22b9da714bc323d54797584a`. היא אינה חתומה (`apksigner` — DOES NOT VERIFY; אין חתימות `META-INF`), אך אימתה התאמה מדויקת של שני קובצי `assets/licenses/` (`f05e84c3...` ו־`62da2d84...`), של ארבעת קובצי ה־TTF (תחת שמות מקוצרים: `res/Nz.ttf`, `res/oP.ttf`, `res/zK.ttf`, `res/Bs.ttf`) ושל כל עשרת קובצי `assets/wallpapers/*.jpg` ל־SHA-256 שבמקור. האריזה קדמה להחלפת `screen` ב־`Glyphs.kt` (11:22), ולכן אינה מוכיחה אריזה של הגליפ הנוכחי ואינה אימות של release חתום. לפני פרסום יש לבנות מחדש release חתום ולאמת בו את אריזת שני קובצי הרישיון, ארבעת הגופנים, עשרת הרקעים והגליפ הנוכחי; אימות סופי כזה טרם בוצע. המלאי, בדיקות ההתאמה והפערים הפתוחים מתועדים ב[ביקורת הנכסים](spec/ASSET-AUDIT.md).

## English summary

**Owner declaration (recorded at the owner's request):** Project backgrounds and mockups were created specifically for Masach for the owner via the OpenAI ChatGPT image generator. No external stock was used. The five backgrounds were cropped from the generated mockup, together with their thumbnails. The eight generic category SVGs were written with ChatGPT, with no external icon library, and adapted from the reference into `Glyphs.kt` (the file also contains a separate `generic` fallback path). This declaration refers to the eight historical SVGs in `docs/design/round2/reference.html`, including the original reference `screen` (rounded rectangle with play triangle). In the current code `screen` has been replaced by a neutral monitor with stand and no play triangle; it no longer matches that historical SVG, differs from `tv` (which retains the play triangle and has a narrower/taller screen), and no separate origin statement for the replacement path is recorded in the reviewed documents. `generic` remains the separate ninth entry. Installed app icons/banners still take precedence in `Dock.kt`; the glyph is only a fallback when no installed artwork is available, and package mapping is unchanged (`screen` still maps to `com.google.android.youtube`). The owner authorizes their use and distribution as part of the app, subject to third-party rights.

**Attribution and limits:** This is an owner declaration, not independent proof of origin or rights, not an OpenAI endorsement or approval, and not legal or trademark clearance. The repository MIT license is not a blanket grant covering third-party rights or trademarks.

**OpenAI Terms of Use:** <https://openai.com/policies/terms-of-use/> — official `openai.com` page checked 2026-12-16 (HTTP 200); Published and Effective January 1, 2026. "Ownership of content" assigns Output to the user as between the user and OpenAI; "Similarity of content" notes Output may not be unique. Not legal advice.

**Fonts (SIL OFL 1.1; embedded `OS/2 fsType=0x0000`):**

| File | Font / version | Embedded copyright | Designer / manufacturer | SHA-256 |
|---|---|---|---|---|
| `noto_sans_hebrew_light.ttf` | Noto Sans Hebrew Light 3.000 | Copyright 2019 Google Inc. All Rights Reserved. | Ben Nathan / Google LLC | `73efb99d4476e4cfb632898015c55fce5352134bc77f05169016a8725f44aabd` |
| `noto_sans_hebrew_regular.ttf` | Noto Sans Hebrew Regular 3.000 | Copyright 2019 Google Inc. All Rights Reserved. | Ben Nathan / Google LLC | `436900d5ad77d33e4234247f3076eaecd25b92b9bea0519514f684140e3566a7` |
| `noto_sans_hebrew_medium.ttf` | Noto Sans Hebrew Medium 3.000 | Copyright 2019 Google Inc. All Rights Reserved. | Ben Nathan / Google LLC | `146f27948badbfe3553ac7e8c829b4bf96bc47106ff174323d16720f2615b4e0` |
| `noto_sans_light.ttf` | Noto Sans Light 2.004 | Copyright 2015 Google LLC. All Rights Reserved. | Monotype Design Team / Monotype Imaging Inc. | `cdba47164863da01cdff6368331cab9186d96678a475542d772666d9593d82ea` |

Bundled files: [OFL-1.1.txt](../app/src/main/assets/licenses/OFL-1.1.txt) (4,129 bytes, SHA-256 `f05e84c3000faf09cf8e445d35018b01fc0d6026953840e9398aeab501b86da2`) and [NOTO-FONTS-NOTICES.txt](../app/src/main/assets/licenses/NOTO-FONTS-NOTICES.txt) (7,843 bytes, SHA-256 `62da2d84d37b77a3ba5bfa9b3d302a044f8c5de48a2ac3731efea77f28bc4081`). The notice file preserves the exact copyright and license notices embedded in the four bundled files; the newer upstream "Copyright 2022 The Noto Project Authors" header is not substituted. License text sources: [official OFL 1.1](https://openfontlicense.org/open-font-license-official-text/), [Google Fonts Noto Sans Hebrew OFL](https://github.com/google/fonts/blob/main/ofl/notosanshebrew/OFL.txt), and [Google Fonts Noto Sans OFL](https://github.com/google/fonts/blob/main/ofl/notosans/OFL.txt).

The documented debug verification of `app/build/outputs/apk/debug/app-debug.apk` (21,476,471 bytes, SHA-256 `5789a958a4895d8ae9442535235788384bb92d9f9c81f7082d4b5a414b68e02f`) confirmed both license files, all four TTFs and all ten wallpapers matched the sources. The current local debug APK was updated after the glyph change (21,476,471 bytes, SHA-256 `4481978a429e1bea7c26df4efd968aa38ccf34373c89da2f58727a0e0f18b6ac`) and a read-only check again shows both license files, all four TTFs and all ten wallpapers matching those hashes; it is still only a debug APK. The older local release APK `app/build/outputs/apk/release/app-release.apk` (SHA-256 `a49a5ee0c7304578520298009debc980c27555cba9b48252182314f27e2b458b`) predates these assets and does not package `assets/licenses/`. Separately, an unsigned release packaging check on 2026-12-16 11:15 from an isolated temporary tree (`/tmp/opencode/masach-release-verify-20261216`) produced `app-release-unsigned.apk` (2,109,617 bytes, SHA-256 `c4f5c8fecf62f7d022a70cb38be645668a88b78f22b9da714bc323d54797584a`): unsigned (`apksigner` DOES NOT VERIFY; no `META-INF` signatures), but both license files, all four TTFs (under shortened resource names `res/Nz.ttf`, `res/oP.ttf`, `res/zK.ttf`, `res/Bs.ttf`) and all ten wallpaper JPEGs matched the source SHA-256 values. That unsigned package predates the `screen` glyph replacement in `Glyphs.kt` (11:22), so it does not prove packaging of the current glyph and is not final signed-release verification. A fresh signed release rebuild and verification remain pending. See [ASSET-AUDIT.md](spec/ASSET-AUDIT.md) for the full asset inventory and remaining gaps.
