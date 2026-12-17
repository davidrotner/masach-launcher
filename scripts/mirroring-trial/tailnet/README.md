# כלי הכנה לניסוי שיקוף 3.0 דרך Tailscale

התיקייה הזאת מכילה כלי הכנה ובדיקה בלבד לניסוי פרטי של מסך 3.0, בלי התקנה על iPhone ובלי שינוי בשירותים קיימים.האייפון כבר מחובר ל־Tailscale והטלוויזיה נמצאת ברשת הביתית.התוכנית היא שרת hub ישיר ומאומת ב־TLS על שם ה־NUC המדויק ב־`ts.net`, בפורט 8454, כשהמאזין כבול רק לכתובת ה־Tailscale המפורשת של ה־NUC ולכתובת LAN פרטית מסוג RFC1918.

**מה לא בוצע במשימה הזאת:** לא הופעל שרת אמיתי, לא הונפקו תעודות אמיתיות, לא נקראו סודות, לא הורצו פקודות Tailscale משנות, לא נפתח מאזין על כתובת לא־loopback, לא שונו רשת או חומת אש, לא נגענו בטלפון או בטלוויזיה ולא בוצעו commits.הבדיקות משתמשות ב־PKI סינתטי זמני וב־loopback בלבד.

## מה הכלי עושה ומה הוא לא עושה

- מחשב תוכנית הפעלה (dry-run) ומריץ preflight לקריאה בלבד.
- בודק שהתצורה opt-in מפורשת, שהשם הוא בדיוק `<nuc>.<tailnet>.ts.net`, שהפורט הוא 8454, שכתובת ה־Tailscale היא CGNAT או ULA של Tailscale, שכתובת ה־LAN היא RFC1918, ושאין כתובת wildcard או CIDR.
- שומר על רשימת עמיתים מאושרים מדויקת.בזמן הפעלה אמיתית נכנס middleware לפני ה־hub ודוחה כל בקשה שהכתובת המקורית שלה אינה ברשימה.זה לא מחליף חומת אש, אבל הוא חוסם גישה גם אם המאזין נגיש ברשת.
- משאיר את בדיקות `Host` ו־`Origin` המקוריות של ה־hub ללא שינוי.אין proxy, אין שכתוב כותרות ואין Funnel.
-ברירת המחדל נשארת קפדנית: מסרב לעלות אם Tailscale מציג Funnel פעיל מכל סוג, אם קיימת הגדרת Serve או Foreground שמתנגשת בפורט 8454, או אם ה־Serve מפנה אל פורט 8454.הגדרות Serve אחרות לא נגעות ואינן משתנות.
- אופציה מפורשת נפרדת `--allow-disjoint-existing-funnel` מאשרת רק מיפוי Funnel קיים וקבוע אחד (פורט 8443, host תואם ל־`nuc_host`, TCP HTTPS בלבד, נתיב `/` בלבד, Proxy קבוע ל־loopback שונה שאינו 8454); כל פורט אחר, יעד אחר, arbitrary proxy, path alias/forwarder, wildcard, Foreground, מפתח Funnel מקונן או תצורה לא ידועה/עמומה נדחים. גם באופציה זו בדיקת 8454, בדיקות העמיתים, Host/Origin ודחיית loopback נשארות בתוקף.
- בזמן הפעלה מפורשת מייצר client CA זמני ונפרד לכל ריצה, תחת תיקיית הריצה.ה־hub משתמש בו ל־mTLS של הטלוויזיה.ה־CA אינו נשען על תעודת ה־Tailscale ואינו נשמר אחרי הניקוי.
- מבקש תעודת Tailscale רק בזמן `start` מפורש באמצעות `tailscale cert` על שם ה־NUC המדויק, ומייצר קובץ הגדרות hub זמני עם `mirroring_trial_enabled: true`.
- מגביל את זמן הריצה מראש: בין 60 ל־3600 שניות, עם טיימר עצמאי בתוך Python ועם `timeout` קשיח בעטיפת ה־shell.בסיום או בעצירה מוחק את תיקיית הריצה ואת קובץ המצב שלו בלבד.
- אינו נוגע ב־Serve, ב־Funnel, ב־`tailscale up`, בחומת אש, ב־systemd או בשירותי hub קיימים.הפקודה היחידה של Tailscale שיש לה תופעת לוואי היא `tailscale cert`, ורק ב־`start` מפורש.

מחוץ לתחום הכלי: מיפוי DNS מדויק בטלוויזיה משם ה־NUC לכתובת ה־LAN שלו.זה נעשה בנפרד בצד Android בטלוויזיה.כמו כן אין כאן התקנה על iPhone, אין לכידה, אין מדיה, ואין קוד מקלט לטלוויזיה.

## קבצים

| קובץ | תפקיד |
|---|---|
| `tailnet_trial.py` | ספרייה ו־CLI ל־preflight, ל־start ול־cleanup |
| `preflight.sh` | dry-run/preflight לקריאה בלבד |
| `tailnet_readiness.py` / `readiness.sh` | בדיקת מוכנות לקריאה בלבד לתצורה קיימת, כולל סימון opt-in בזיכרון, runtime-root פרטי בבית, מקום פנוי, SHA256 ל־APK אופציונלי ואימות Funnel מוגבל |
| `start.sh` | הפעלה זמנית מפורשת עם הגבלת זמן קשיחה |
| `cleanup.sh` | עצירת הריצה הרשומה וניקוי תיקיית הריצה שלה |
| `config.example.json` | דוגמת תצורה עם `explicit_opt_in: false`; אין להפעיל לפני שהמשתמש משנה אותה במכוון |
| `MORNING-RUNBOOK.md` | מסלול בוקר קצר למפעיל: מוכנות, הפעלה, enrollment, צימוד פיזי, Safari, ניקוי ומגבלות |
| `tests/test_tailnet_trial.py` | בדיקות סינתטיות ואינטגרציית loopback מבודדת |
| `tests/test_tailnet_readiness.py` | בדיקות סינתטיות ל־wrapper של המוכנות |
| `HANDOFF.md` | תיאור קצר של מה נבדק ומה נותר |

## תצורה

העתיקו את `config.example.json` למקום פרטי וערכו את הערכים.התצורה נטענת כ־JSON נוקשה: אין מפתחות כפולים, אין `NaN`, אין שדות מיותרים ואין שדות סודיים.

```json
{
  "schema": "masach-tailnet-trial/v1",
  "explicit_opt_in": true,
  "nuc_host": "nuc.tailnet.ts.net",
  "bind_port": 8454,
  "tailnet_ip": "100.101.102.103",
  "lan_ip": "192.168.1.20",
  "approved_peers": [
    {"label": "iphone", "address": "100.101.102.104", "network": "tailnet"},
    {"label": "tv", "address": "192.168.1.50", "network": "lan"}
  ],
  "lifetime_seconds": 900
}
```

כללים:

- `explicit_opt_in` חייב להיות `true` באופן מפורש.
- `nuc_host` חייב להיות שם `ts.net` קטן, מדויק, בלי נקודה בסוף ובלי wildcard.
- `bind_port` הוא תמיד 8454.
- `tailnet_ip` חייבת להיות בכתובת Tailscale (`100.64.0.0/10` או `fd7a:115c:a1e0::/48`) וכתובת `lan_ip` חייבת להיות IPv4 פרטית (`10/8`, `172.16/12` או `192.168/16`).
- `approved_peers` הוא רשימה לא ריקה של עד 16 עמיתים.כל כתובת חייבת להיות IP מדויק בלי `/mask`, בלי `*`, לא זהה לכתובות ההאזנה ולא חוזרת.`network` קובע אם הכתובת היא Tailscale או LAN.
- `lifetime_seconds` הוא מספר שלם בין 60 ל־3600.

## בדיקת מוכנות לקריאה בלבד לבוקר

```sh
install -d -m 700 "$HOME/.local/share/masach/tailnet-trial-runtime"

scripts/mirroring-trial/tailnet/readiness.sh \
  --config /path/to/trial.json \
  --runtime-root "$HOME/.local/share/masach/tailnet-trial-runtime" \
  --live \
  --allow-disjoint-existing-funnel \
  --apk /path/to/mirror-receiver-trial-debug.apk \
  --apk-sha256 "<64-hex-exact-sha256>"
```

- העוזר קורא את קובץ התצורה הקיים בלי לכתוב לו. אם `explicit_opt_in` בו הוא `false`, הוא מדמה `true` בזיכרון בלבד ומחזיר אזהרה. הפעלה חיה עדיין דורשת `explicit_opt_in: true` על הדיסק וגם `--confirm-live-start`; העוזר אינו מאפשר ואינו כותב את השינוי.
- ברירת המחדל ל־runtime-root היא `~/.local/share/masach/tailnet-trial-runtime`, והוא נבדק כתיקייה אמיתית, פרטית (`0700`), בבעלות המשתמש ובתוך תיקיית הבית. נתיב תחת `/tmp`, `/var/tmp` או `/dev/shm` נחסם, וגם מקום פנוי מתחת ל־1 GiB נחסם.
- `--apk` ו־`--apk-sha256` אופציונליים. כשמספקים SHA256 הוא חייב להיות מלא ומדויק (64 תווי hex), והעוזר משווה אותו לגיבוב בפועל של קובץ ה־APK.
- `--live` מריץ רק `tailscale status --json` ו־`tailscale serve status --json`. אפשר להזין במקום זאת fixtures עם `--tailscale-status-json` ו־`--serve-status-json`.
- `--allow-disjoint-existing-funnel` עובר לאותה בדיקה מוגבלת ומפורשת של מיפוי 8443 הקבוע; בלעדיו כל Funnel חוסם. אין כאן שינוי ב־Serve/Funnel ואין כתיבה לקובץ התצורה או ל־runtime-root.
- העוזר אינו כולל פקודת `start`. למסלול המפעיל המלא ראו [`MORNING-RUNBOOK.md`](MORNING-RUNBOOK.md).

## Preflight לקריאה בלבד

```sh
scripts/mirroring-trial/tailnet/preflight.sh --config /path/to/trial.json
```

ברירת המחדל אינה מריצה פקודות Tailscale ואינה נוגעת ברשת.היא מדפיסה JSON עם התוכנית ועם אזהרה שלא נבדק מצב Tailscale חי.אפשר להריץ בדיקה חיה לקריאה בלבד עם `--live`, שמריצה רק `tailscale status --json` ו־`tailscale serve status --json`.אפשר גם להזין קבצי JSON סינתטיים לבדיקות או לסביבה מנותקת עם `--tailscale-status-json` ו־`--serve-status-json`.

רק כאשר נדרש במפורש, אפשר להוסיף `--allow-disjoint-existing-funnel` (גם ל־`preflight` וגם ל־`start`) כדי להפעיל את הבדיקה המוגבלת שלמעלה; בלעדיו כל Funnel נשאר חסימה.הבדיקה אינה משנה Serve/Funnel ואינה מסירה מיפוי קיים, והיא עדיין נכשלת אם קיים Foreground או מיפוי שמתנגש בפורט 8454.

קודי יציאה:

- `0`: התצורה תקינה ואין חסימה.
- `1`: יש חסימה, למשל Funnel פעיל, התנגשות Serve בפורט 8454, שם NUC לא תואם או עמית Tailscale לא נראה.
- `2`: שגיאת שימוש או תצורה לא תקינה.

הפלט אינו כולל את תוכן סטטוס Tailscale מלבד השדות הנדרשים לבדיקה, ואינו קורא קובצי מפתח פרטיים.

## הפעלה זמנית מפורשת

```sh
scripts/mirroring-trial/tailnet/start.sh \
  --config /path/to/trial.json \
  --confirm-live-start \
  --runtime-root "$HOME/.local/share/masach/tailnet-trial-runtime"
```

אין להשתמש ב־`/tmp` כברירת מחדל כשהוא מלא או קטן מ־1 GiB פנויים; צרו את תיקיית הריצה בבית בהרשאות 0700.

בלי `--confirm-live-start` הסקריפט מסרב מיד, לא קורא תעודות ולא יוצר תיקיות.עם האישור הוא מריץ קודם בדיקת Tailscale לקריאה בלבד, יוצר תיקיית ריצה חדשה עם הרשאות 0700, מייצר client CA זמני, מריץ `tailscale cert` על שם ה־NUC המדויק, בודק שה־SAN של התעודה תואם ואינו wildcard, ומוודא שהתעודה תקפה לאורך כל זמן הריצה.לאחר מכן הוא כותב קובץ הגדרות hub זמני, בודק אותו מול `HubConfig`, ומפעיל את השרת עם מגן העמיתים.

השרת מאזין רק לכתובת ה־Tailscale ולכתובת ה־LAN שהוגדרו, בפורט 8454, ישירות ב־TLS.ה־Host וה־Origin המקוריים נבדקים בדיוק מול `https://<nuc_host>:8454`.תעודת הטלוויזיה נחתמת ב־CA הזמני הנפרד.

בסיום הריצה, בעצירה ב־SIGINT/SIGTERM או בתום הזמן, השרת נעצר, תיקיית הריצה וקובץ המצב מוסרים אם הם שייכים לאותה ריצה.אין שינוי בשירותים קיימים.

## ניקוי מפורש

```sh
scripts/mirroring-trial/tailnet/cleanup.sh \
  --runtime-root "$HOME/.local/share/masach/tailnet-trial-runtime"
```

הניקוי קורא רק את קובץ המצב של הריצה.הוא עוצר רק תהליך שה־PID, זמן ההתחלה ב־`/proc` ושורת הפקודה שלו תואמים לריצה הרשומה.אם ה־PID הוחלף או שאינו שייך לכלי, הוא לא הורג אותו.הוא מוחק רק תיקיית `run-<id>` שנמצאת תחת תיקיית הריצה, שהיא תיקייה אמיתית ולא symlink, ושקובץ הסימון שלה מכיל את אותו מזהה ריצה.הפעלה חוזרת היא אידמפוטנטית ומחזירה `no_active_run`.

## בדיקות

```sh
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s scripts/mirroring-trial/tailnet/tests -v
```

32 בדיקות עוברות מקומית ללא JVM:

- אימות תצורה, תצורת hub מחוללת, מניעת wildcard, סודות ושדות מיותרים.
- בדיקת קונפליקטים של Serve 8454 ו־Funnel, אי־הדפסת תוכן סטטוס מיותר, קודי יציאה ו־dry-run.
- ברירת מחדל קפדנית ל־Funnel, ואימות מפורש ומוגבל למיפוי הישן והקבוע ב־8443 עם בדיקות חיוביות ושליליות ל־port, proxy, path aliases, wildcard, Foreground, nested keys ותצורה עמומה.
- wrapper מוכנות: סימון opt-in בזיכרון בלי כתיבה לקובץ, דחיית opt-in לא בוליאני, שמירת שער `explicit_opt_in: true` וגם `--confirm-live-start` ב־start, runtime-root פרטי בבית וחסימת `/tmp`/מקום פנוי נמוך, אימות SHA256 מלא ל־APK אופציונלי, ואותו אימות Funnel מוגבל ומפורש.
- אימות תעודות סינתטיות, CA זמני נפרד, אי־דריכה על קיים והרשאות מפתח.
- שרת loopback מבודד עם TLS, בדיקת `Host`/`Origin` מקוריים, דחיית עמית לא מאושר, קבלת mTLS מ־CA הזמני ודחיית CA אחר, ועצירה בתום טיימר.
- ניקוי בטוח: מצב פג, symlink, נתיב מחוץ לתיקייה, סימון לא תואם והגנה מפני הריגת PID שאינו שלנו.

כל הבדיקות סינתטיות או loopback.הן אינן הוכחה ל־iPhone, ל־Android TV, ל־Tailscale אמיתי או ליכולת שיקוף.

## חסימות ורמזים לשלב האמיתי

- התצורה והבדיקות לא הורצו על NUC אמיתי, על Tailscale אמיתי, על iPhone או על הטלוויזיה.צריך אישור מפורש של המשתמש לפני `start` אמיתי.
- `tailscale cert` דורש שהתכונה המותרת ב־tailnet admin ותעודה תואמת שם; אם היא לא זמינה, `start` ייכשל סגור.
- ה־hub עדיין דורש תהליך צימוד ואישור פיזי בטלוויזיה.ה־CA הזמני נמחק בניקוי, ולכן ריצה חדשה דורשת צימוד מחדש של הטלוויזיה.
- מיפוי ה־DNS בטלוויזיה משם ה־NUC לכתובת ה־LAN וטיפול ב־trust בצד Android הם נפרדים ואינם מיושמים כאן.
- אימות על טלוויזיות, Safari, מדידות S1/S2/QA10, מדיה ועומס אמיתי עדיין לא בוצעו.
