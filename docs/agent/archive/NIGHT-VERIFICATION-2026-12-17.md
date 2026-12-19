# אימות לילי ללא JVM

תאריך: 16 בדצמבר 2026. הרצה סדרתית מקומית בעומס נמוך, בלי JVM, דפדפן, מכשירים, שירותים חיים, רשת חיצונית, סודות, קומיטים או האצלה. לא שונו קבצי קוד או בדיקות.

## תוצאות

- `contracts/validate.py`: PASS, 16 סכמות, 140 דוגמאות תקינות, 82 דוגמאות שליליות, 6/46 מקרי מדיניות קישורים, 36 נתיבי OpenAPI.
- `contracts/tests`: 27/27 עברו.
- `hub/tests`: 146/146 עברו ב-56.543 שניות.
- `remote` unit: 73/73 עברו, 0 נכשלו, 0 דולגו.
- חבילות Node של Safari (core, sender, background): 44/44 עברו, 0 נכשלו, 0 דולגו.
- `integration/profile-21`: 7/7 עברו ב-6.410 שניות.
- `integration/local-control-21`: 7/7 עברו ב-4.733 שניות.
- `integration/video-22`: 2/2 עברו בהרצה חוזרת ב-4.367 שניות. בהרצה הראשונה נכשלו 3 כשלים בשתי בדיקות, בגלל מקום פנוי נמוך מדי במערכת הקבצים הזמנית, מתחת לסף שמירת 1 GiB של המנוע. לא שונו בדיקות או קוד. ההרצה חזרה עם תיקייה זמנית במערכת קבצים עם מקום פנוי ועברה.
- `integration/remote-hub` ללא Kotlin: 7/7 עברו ב-6.810 שניות. הוחרגו שתי בדיקות שתלויות בקומפילציית Kotlin: `test_emitted_wss_frames_parse_with_actual_android_command_wire_parser` ו-`test_mixed_role_commands_on_one_connection_with_android_gate`.

## עדות קודמת בנפרד (לא הורצתה מחדש)

- אפליקציה ראשית: 865 בדיקות JVM, 0 נכשלו, 0 דולגו. lintDebug עם 0 שגיאות ו-18 אזהרות (ופרטע מידע אחד). release לא חתום 1.1.0 קוד 2.
- `integration/video-receiver-22`: 3/3 בדיקות עם מנוע ניגון סינתטי בלבד. אין ראיה לשיקוף אמיתי מאייפון.

## מה נשאר פתוח

- דרוש מקום פנוי של יותר מ-1 GiB מעבר לגודל ההעברה במערכת הקבצים הזמנית כדי להריץ את `video-22`.
- שתי בדיקות remote-hub שתלויות בקומפילציית Kotlin לא הורצו במסגרת ללא JVM.
- לא הורצו JVM, אנדרואיד, מכשיר, דפדפן, Safari אמיתי, אייפון, שירות חי או רשת. לא נמצאה רגרסיה בבדיקות הלא-JVM שנכללו.

## בדיקת קיבולת ומיקום ריצה זמני (17 בדצמבר 2026)

בדיקה לקריאה בלבד. לא הוסרו, הוזזו או נגעו בחפצים קיימים; לא שונו קוד או בדיקות; לא שונו הגדרות מארח, התקנים, רשת (מלבד loopback זמני), JVM, סודות, קומיטים או האצלה.

### מצב מערכות הקבצים

- `/tmp`: tmpfs בגודל 6.9 GiB, כ־5.9 GiB בשימוש, פנוי כ־925–1000 MiB (נמדד 970,821,632 בתים בבדיקה האחרונה). זה מתחת לסף שמירת 1 GiB של מנוע ההעברות (1,073,741,824 בתים), ולכן הרצה עם TMPDIR בברירת מחדל עלולה להיכשל ב־`409 conflict`.
- תחת `/tmp/opencode` יש כ־4.4 GiB; מתוכם 110 פריטים בשם `masach-*` בגודל כולל כ־3.1 GiB (3,186 MiB), כולל snapshots בנייה. הגדולים: `masach-final-android-verify` כ־302 MiB, `masach-2.0-android-verify-20261216` כ־232 MiB, `masach-independent-verify-20261216` כ־147 MiB, `masach-wallpaper-d3-verify` כ־144 MiB, `masach-local21-verify-1` כ־136 MiB, `masach-trial-receiver-3.0-qVNcZ6` כ־133 MiB. כולם על tmpfs, כלומר תופסים גם זיכרון. לא נגעתי בהם.
- `/dev/sda2` (תיקיית הבית, הריפו ותיקיית התצורות): 439 GiB, כ־254 GiB בשימוש, כ־163 GiB פנויים (174,714,650,624 בתים), 61% שימוש.

### מיקום תצורת הניסוי

- קובץ התצורה הפרטי יושב תחת `$HOME/.local/share/masach/trials/<trial>/trial.json` (שם התיקייה אינו מופיע במסמך).
- הוא יושב על `/dev/sda2` עם מקום פנוי בשפע. התיקיות תחת `~/.local/share/masach`, `trials` והתת־תיקייה הן בבעלות המשתמש ובהרשאות 0700; הקובץ עצמו 0600 ובעל 437 בתים. תוכן התצורה לא נקרא.

### דרישות runtime-root של העוזר

- ברירת המחדל של `scripts/mirroring-trial/tailnet/tailnet_trial.py` היא `/tmp/masach-tailnet-trial-$UID`, כלומר על tmpfs הקטן והלא קבוע. כדאי תמיד להעביר `--runtime-root` מפורש.
- העוזר דורש נתיב אבסולוטי, לא `/`, תיקייה אמיתית ולא symlink, בבעלות המשתמש הנוכחי; אם יש הרשאות קבוצה או אחרים הוא מחזיר את ההרשאות ל־0700. תיקיית ריצה `run-<id>` נוצרת ב־0700, קובץ מצב `active-run.json` וה־marker ב־0600, מפתח CA זמני ב־0600 והגדרות hub ב־0600. הניקוי מסיר רק את תיקיית הריצה וקובץ המצב; תיקיית ה־runtime-root נשארת.

### אסטרטגיית runtime-root ו־TMPDIR

- לשימוש בעוזר: להעביר `--runtime-root` בתוך `$HOME/.local/share/masach/`, למשל `$HOME/.local/share/masach/tailnet-trial-runtime` (או תת־תיקייה תחת תיקיית `runtime` שתיווצר מראש ב־0700). כך זה על ext4 עם 163 GiB פנויים, בבעלות המשתמש, מחוץ לריפו ול־`/tmp`.
- לבדיקות ולאימות (כולל `integration/video-22`): ליצור תיקייה זמנית חדשה ופרטית תחת `$HOME/.local/share/masach/` (למשל `mktemp -d "$HOME/.local/share/masach/tmp-video22-XXXXXX"` כשהתיקייה האם 0700), להעביר אותה כ־`TMPDIR`, לוודא שיש יותר מ־1 GiB פנוי מעבר לגודל ההעברה (בבית יש בשפע), ולהסיר רק את התיקייה הזמנית שנוצרה בסוף.
- אין להשתמש ב־`/tmp` כברירת מחדל לבדיקות עם סף שמירה או לעוזר, כל עוד `/tmp` מתחת ל־1 GiB פנוי. אם בעתיד מפנים מקום, לעשות זאת רק באישור המשתמש.

### integration/video-22

- `integration/video-22/run.sh` לא מתעלם מ־`TMPDIR`: הוא לא מוחק ולא מחליף אותו, ו־`exec nice ... python3` מעביר את הסביבה כמו שהיא. לכן לא שונה קובץ זה או קוד אחר.
- עם `TMPDIR` זמני תחת `$HOME/.local/share/masach/tmp-video22-XXXXXX` (על `/dev/sda2`), `./integration/video-22/run.sh -v` עבר 2/2 בדיקות ב־4.724 שניות. התיקייה הזמנית הוסרה בסוף.
- הערה: `integration/video-22/test_video_22.py` עדיין בוחר `/tmp/opencode` כשיש תיקייה כזאת עבור ה־fixture הסינתטי והעתקת `remote` (כ־4.3 MiB), בלי קשר ל־TMPDIR. התיקייה הזמנית של מנוע ההעברות (`HubEnv`) כן משתמשת ב־TMPDIR. אם `/tmp` יתמלא לגמרי, גם יצירת ה־fixture עלולה להיכשל; זה לא קרה בהרצה הזאת ולא תוקן במסגרת המשימה.

### חסימות אפשריות

- `/tmp` פנוי פחות מ־1 GiB, ותופס tmpfs; לכן ברירת המחדל של `TMPDIR` ושל ה־runtime-root של העוזר עלולה להיכשל. הפתרון הוא TMPDIR ו־runtime-root תחת תיקיית הבית.
- קיימים כ־3.1 GiB של snapshots `masach-*` תחת `/tmp/opencode` שלא הוסרו או הוזזו לפי איסור המשימה. אין לשחרר אותם בלי אישור משתמש.
- אין לשנות את סף השמירה של המנוע ואין להחליש בדיקות.

## מוכנות בוקר לניסוי Tailscale 3.0 (17 בדצמבר 2026)

### עדות בוקר שדווחה (לא הורצתה מחדש כאן)

- בדיקת preflight חיה לקריאה בלבד בשעה 06:12 שעון ישראל עברה עם `explicit_opt_in` שסומן בזיכרון בלבד ועם `--allow-disjoint-existing-funnel` המוגבל. מיפוי ה־Serve הזמני על 8454 היה כבר לא קיים.
- אפליקציית הניסוי: strict lint עם 0 שגיאות ו־39 אזהרות, 26 בדיקות, ו־bootstrap 5/5. אלה עדויות שנמסרו מהרצה נפרדת; לא הורצו כאן JVM, Gradle, מכשיר, שירות חי או רשת חיצונית.

### מה נוסף ונבדק כאן

- תחת `scripts/mirroring-trial/tailnet/**` נוספו `tailnet_readiness.py`, `readiness.sh`, `MORNING-RUNBOOK.md` ו־`tests/test_tailnet_readiness.py`, ועודכנו `README.md` ו־`HANDOFF.md`.
- `readiness.sh` קורא קובץ תצורה קיים בלי לכתוב לו; אם `explicit_opt_in: false`, הוא מדמה `true` בזיכרון בלבד. הוא בודק runtime-root אמיתי ופרטי (`0700`) תחת תיקיית הבית (לא `/tmp`), מקום פנוי של לפחות 1 GiB, אימות SHA256 מלא ואופציונלי ל־APK, ואותו אימות Funnel מוגבל ומפורש. אין בו פקודת start, והוא אינו משנה את שערי ההפעלה: `explicit_opt_in: true` על הדיסק וגם `--confirm-live-start`.
- הרצות סינתטיות/loopback מקומיות: `PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s scripts/mirroring-trial/tailnet/tests -v` → 32 בדיקות עברו; `integration/tailnet-30/test_tailnet_30.py -v` → 4 עברו; `scripts/mirroring-trial/tests` → 23 עברו; `integration/mirroring-30/test_mirroring_trial_registration.py -v` → 7 עברו.
- לא בוצעו הפעלה חיה, פקודות Tailscale אמיתיות, קריאת קובץ תצורה פרטי, הנפקת תעודות, שינויי Serve/Funnel/שירותים, נגיעה במכשירים, רשת מחוץ ל־loopback, סודות, JVM, קומיטים או האצלה. אין במסמך זה שמות מארח, כתובות פרטיות, מזהים אישיים או גיבובי APK אמיתיים.
