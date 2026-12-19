# Handoff: Tailscale trial helper

הוסף תחת `scripts/mirroring-trial/tailnet/**` בלבד:

- `tailnet_trial.py`: תצורה נוקשה, dry-run/preflight, קונפליקטים של Funnel/Serve 8454, תצורת hub מחוללת עם opt-in, client CA זמני נפרד, אימות תעודה ציבורית, שרת עם מגן עמיתים מאושרים, טיימר מוגבל ושחרור בטוח.
- `preflight.sh`, `start.sh`, `cleanup.sh`: עטיפות דקות. `start.sh` דורש `--confirm-live-start` ומסרב בלי אישור מפורש.
- `config.example.json`: דוגמה עם `explicit_opt_in: false`.
- `tests/test_tailnet_trial.py`: 23 בדיקות סינתטיות/loopback בלבד, כולל בדיקות חיוביות ושליליות לאימות ה־Funnel המוגבל.
- `README.md`: תיעוד בעברית.

אימות שבוצע: `PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s scripts/mirroring-trial/tailnet/tests -v`: 23 בדיקות עברו. `PYTHONDONTWRITEBYTECODE=1 nice -n 5 python3 integration/tailnet-30/test_tailnet_30.py -v`: 4 בדיקות עברו.

בדיקת Tailscale חיה לקריאה בלבד (ללא הדפסת endpoints פרטיים): ברירת המחדל מחזירה `funnel_forbidden` ו־`serve_port_8454_conflict`; גם עם `--allow-disjoint-existing-funnel` יש Foreground זמני על 8454 שנדחה (`funnel_disjoint_scope_rejected:foreground_present`) ובנוסף `serve_port_8454_conflict`. אם קובץ `trial.json` הפרטי נבדק בזיכרון בלבד, הוא נכשל כרגע ב־`explicit_opt_in_true_required`; העתק בזיכרון עם `explicit_opt_in: true` עובר אימות, ובלעדי ה־Foreground הזמני מיפוי ה־Funnel הקבוע ב־8443 עובר רק עם הדגל המפורש. לא נכתב לקובץ הפרטי ולא בוצעה המרה/המתנה לפקיעה.

לא בוצע: הפעלה אמיתית, `tailscale cert`, שינוי Tailscale/Serve/Funnel, מאזין לא־loopback, נגיעה במכשירים, שימוש ב־JVM, commits או delegations.לא נקראו סודות אמיתיים.

נותרו חסימות: הקובץ הפרטי עדיין `explicit_opt_in: false`; בבדיקת המוכנות החיה האחרונה (06:12) ה־Serve הזמני על 8454 כבר לא היה קיים, ואם הוא חוזר הוא חוסם (אין לשנותו מכאן); אין בדיקה על NUC/Tailscale/iPhone/TV אמיתיים; צימוד הטלוויזיה מחדש נדרש לכל ריצה בגלל CA זמני; מיפוי DNS בטלוויזיה וטיפול ב־trust בצד Android מטופלים בנפרד; נדרש אישור משתמש לפני הפעלה חיה. החלופה הפרטית ללא שינוי Tailscale: להסיר/לעצור את ה־Serve הזמני ברישיון מפורש של הבעלים אם יחזור, ולהפעיל `explicit_opt_in: true` בקובץ הפרטי; אחרת להישאר בחסימה הקפדנית הרגילה.

## מוכנות בוקר (17 בדצמבר 2026)

- נוספו תחת `scripts/mirroring-trial/tailnet/**`: `tailnet_readiness.py`, `readiness.sh`, `MORNING-RUNBOOK.md`, `tests/test_tailnet_readiness.py`; עודכנו `README.md` וגם `docs/agent/archive/NIGHT-VERIFICATION-2026-12-17.md`.
- `readiness.sh` קורא תצורה קיימת בלי לכתוב לקובץ. אם `explicit_opt_in: false`, הוא מדמה `true` בזיכרון בלבד. הוא בודק runtime-root אמיתי ופרטי (`0700`) תחת תיקיית הבית (לא `/tmp`), מקום פנוי של לפחות 1 GiB, אימות SHA256 מלא ואופציונלי ל־APK, ואותו אימות Funnel מוגבל ומפורש. אין בו `start`.
- שערי ההפעלה נשמרו: `start.sh` עדיין דורש `explicit_opt_in: true` בקובץ הפיזי וגם `--confirm-live-start`; אין הדלקה אוטומטית ואין כתיבה לקובץ המשתמש.
- עדות בוקר שדווחה (לא הורצתה מחדש כאן): preflight חי לקריאה בלבד בשעה 06:12 שעון ישראל עבר עם opt-in שסומן בזיכרון בלבד ועם `--allow-disjoint-existing-funnel` המוגבל, והמיפוי הזמני של Serve על 8454 כבר לא היה קיים. אפליקציית הניסוי דווחה עם strict lint 0 שגיאות ו־39 אזהרות, 26 בדיקות, ו־bootstrap 5/5.
- בדיקות סינתטיות/loopback מקומיות: `python3 -m unittest discover -s scripts/mirroring-trial/tailnet/tests -v` → 32 עברו; `integration/tailnet-30/test_tailnet_30.py -v` → 4 עברו; `scripts/mirroring-trial/tests` → 23 עברו; `integration/mirroring-30/test_mirroring_trial_registration.py -v` → 7 עברו.
- לא בוצעו הפעלה חיה, פקודות Tailscale אמיתיות, קריאת קובץ תצורה פרטי, הנפקת תעודות, שינויי Serve/Funnel/שירותים, נגיעה במכשירים, רשת מחוץ ל־loopback, סודות, JVM, קומיטים או האצלה. המסמכים אינם מכילים שמות מארח, כתובות פרטיות, מזהים אישיים או גיבוב APK אמיתיים.
