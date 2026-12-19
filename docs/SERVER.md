# שרת ו־Remote (קוד פיתוח 2.0; שירות פרטי קבוע ב־NUC) | Server and Remote (2.0 development code; private permanent service on NUC)

> **עדכון ל־1.2.2 · 18.12.2026** · [התקנה ועדכון](../README.md) · [מצב הגרסאות](agent/CURRENT_STATE.md)
>
> התיאורים בהמשך של גרסאות 1.0 ו־1.1, היעדר הפצה ציבורית ואישור צימוד בשלט הם היסטוריים. בחיבור טלפון סורקים בטלוויזיה את ה־QR ולוחצים על ״חיבור״ בטלפון. הקוד זמני ומקנה גישה. אין לשתף אותו. שירות הנגישות האופציונלי בודק את מבנה החלון במכשיר לצורך ניווט באפליקציות. ניתן לכבות אותו בהגדרות הנגישות.
>
> **1.2.2 · 2026-12-18** · Earlier release and TV pairing instructions below are historical. [Installation and updates](../README.md#english). Scan the TV QR and confirm on the phone. Keep this temporary code private. Optional app navigation inspects window structure locally and can be disabled in Accessibility settings.

[עברית](#hebrew) · [English](#english)

עודכן: 17.12.2026.

> **שירות פרטי קבוע ב־NUC (17.12.2026):** הוחלף שרת הניסוי הזמני בשירות systemd משתמש קבוע: `masach-private-hub.service` (רץ תמיד, `Restart=always`) וטיימר שבועי `masach-private-hub-cert.timer` לחידוש תעודת Tailscale. השירות מאזין רק על `100.64.0.10:8454` ו־`192.168.1.20:8454`, עם רשימת מקורות מפורשת (`approved_peers`) לאייפון ולשתי הטלוויזיות. ה־CA ל־mTLS, מסד הנתונים, הטוקן והקונסולה נשמרים בתיקייה פרטית `~/.local/share/masach/private-hub` (0700), כך שצימודים שורדים הפעלה מחדש ו־reboot. שתי הטלוויזיות עודכנו ל־**1.1.0, קוד 2** (חתום בתעודת הייצור) ולאפליקציית מקלט השיקוף הנפרדת. פרטי הפעלה, צימוד, בדיקות ומגבלות: [`scripts/private-hub/README.md`](../scripts/private-hub/README.md) ו־`docs/agent/CURRENT_STATE.md`. עדיין אין Release ציבורי, APK ציבורי או שיקוף עם שמע; השיקוף הוא וידאו בלבד ופועל רק כשדף השידור פתוח באייפון. חלק מהטבלאות והסעיפים שלמטה נכתבו בתמונת מצב קודמת ומתארים פערים היסטוריים; הסטטוס המעודכן נמצא ב־`docs/agent/CURRENT_STATE.md`.

> **מצב קוד הפיתוח (תמונת מצב 16.12.2026, לפני הפריסה הפרטית):** בשני המכשירים הייתה מותקנת גרסה **1.0, קוד 1**; בעץ העבודה המקומי יש קוד 2.0/2.1/2.2 תחת `hub/`, `contracts/`, `remote/` ורכיבי Kotlin תחת `app/src/main/java/.../remote/` ו־`ui/pairing/`; הבנייה מכריזה על **1.1.0, קוד 2**. מסך הבית נשאר מקומי ועובד גם כשה־hub, הרשת או האינטרנט אינם זמינים. המסמך שלמטה מתאר את מצב קוד הפיתוח ואינו מדריך לחשיפה ציבורית; אין לפתוח פורטים או Funnel לאינטרנט.

---

<a id="hebrew"></a>
## עברית

### מה קיים בקוד הפיתוח (לא Release ולא פרוס)

| רכיב | מה מיושם בקוד הפיתוח | מה נבדק ומה עוד לא |
|---|---|---|
| `hub/` | שירות Python/aiohttp מקומי עם SQLite, HTTPS/WSS בלבד (ללא HTTP), קונסולה מקומית על Unix domain socket בלבד, צימוד טלוויזיה בקונסולה, צימוד טלפון/דפדפן עם אישור פיזי בטלוויזיה, סשנים ועוגיית `__Host-masach_session`, Host/Origin/CSRF, תפקידים והרשאות, פקודות סגורות, פרופיל 2.1 עם ETag/`If-Match`, `profile.commit`/`profile.result` ואימות אטומי בטלוויזיה לפני שמירה/200, העתקה owner-only בין חדרים מורשים עם preview חסרי יישומים ואישור מפורש, קטלוג אפליקציות חי בזיכרון, עדכונים לבעלים בלבד, מדיניות קישורים בזיכרון, חידוש תעודות טלוויזיה, יומן מצומצם ורשימת היתר לקבצים סטטיים מ־`remote/`. | נבדק בבדיקות יחידה ואינטגרציה מקומיות על loopback עם SQLite זמני, PKI זמני וחדרים סינתטיים. לא נבדק על NUC, רשת ביתית, Safari/iOS, מכשיר Android TV או תעודות אמיתיות, ואינו פרוס. |
| `contracts/v1/` | סכמות JSON Schema 2020-12, OpenAPI 3.1, דוגמאות תקינות ושליליות, קבועי מדיניות ותפקידים, וקטורי פרוטוקול לצימוד ולחידוש, ותיעוד חידוש ב־[contracts/RENEWAL.md](../contracts/RENEWAL.md). | נבדק מקומית באופן אופליין עם `contracts/validate.py` ובדיקות החוזים. אינו מחייב יציבות API ל־2.0 ואינו מחליף בדיקות מכשיר. |
| `remote/` | ממשק דפדפן סטטי Same-Origin בעברית RTL ובאנגלית LTR: מסך צימוד `/pair` בלי סוד ב־URL, בחירת חדר מפורשת, מצב אמת עם `paused`/`approval_modal`/`unavailable`/`lastSeen`, שלט D-pad, פתיחת אפליקציות מהקטלוג החי, שליחת קישור בהדבקה ידנית, טאב עדכונים לבעלים (`check`, `setMode`, `requestDownload` בלבד), ביטול הרשאה לבעלים, התנתקות לכל התפקידים, נגישות ויעדי מגע 44px. אין קריאת לוח, אין סקריפטים מצד שלישי, אין Service Worker, CSRF בזיכרון בלבד ו־`localStorage` רק למפתח `masach.lang`. | נבדק ב־Node ובבדיקות DOM ב־Chrome headless סינתטי. לא נבדק ב־Safari/iOS אמיתי, ב־VoiceOver פיזי או ב־Home-Screen standalone; בדיקות האינטגרציה מול ה־hub חושפות פערים פתוחים (להלן). |
| רכיבי טלוויזיה בפיתוח | מודולי Kotlin לצימוד (מפתח EC P-256 ב־Android Keystore, JWK ציבורי בלבד, חתימת ES256, אימות שרשרת תעודות, חידוש, שמירה ב־`noBackupFilesDir/remote/pairing/identity.json` בהרשאות 0600, ניתוק מקומי), מסך `PairingScreen` עצמאי, שער פקודות סגורות עם תור/sequence/דדופ/מודאל אישור, לקוח WSS יוצא ב־mTLS, מדיניות קישורים ואימות DNS/הפניות, נגן Media3 מוגן, וגשר עדכונים לבעלים. | נבדקו בבדיקות JVM/סינתטיות ובהרצות מבודדות. **אינם מחוברים למסך הבית או ל־Release:** `PairingScreen` אינו ממוקם בשום מסך, הלקוח, השער, ניתוב הקישורים, הנגן וגשר העדכונים אינם מחווטים ב־Home/Application, אין יצירת QR, אין מתזמן חידוש תעודה תקופתי, וה־manifest חסר `<queries>` לדפדפן ול־YouTube. אין בדיקת מכשיר/אמולטור ל־2.0. |
| `integration/remote-hub/` | מתקן בדיקות חוצה־רכיבים על loopback: ה־hub האמיתי, מודולי `remote/` האמיתיים דרך Node, וקוד Kotlin של הפקודות מה־app. | ה־README שלו מתעד כשלים פתוחים בקוד הנוכחי: חישוב `expiresAt` ממונוטוני (תאריך 1970 שנדחה על ידי מנתח הטלוויזיה), ערבוב תפקידים על חיבור WSS אחד בלי תפקיד מאומת לכל פקודה, סשן דפדפן אחד שמכיל grant אחד בלבד כך שצימוד חדר שני דורס עוגייה ומשאיר סשן יתום, ואורח אינו מורשה לקרוא סטטוס פקודה. התנתקות מפורשת כבר מומשה בנפרד. |
| העברות מדיה (2.2) | סכמה שמורה ב־`contracts` בלבד. | כל נתיבי `/v1/devices/{id}/transfers`, `/v1/transfers/{id}`, `/complete` ו־`/content` אינם רשומים ומחזירים 404. אין העלאת מדיה, שיתוף קובץ, קליטה זמנית או מחיקה לאחר זמן מתן. |

המסמכים המפורטים למפתחים הם [hub/README.md](../hub/README.md), [remote/README.md](../remote/README.md), [contracts/README.md](../contracts/README.md) ו-[integration/remote-hub/README.md](../integration/remote-hub/README.md).

### מה עוד אין ב־2.0

- אין Release ציבורי של השרת ואין חשיפת פורט או NAT לאינטרנט. קיים שירות פרטי קבוע ב־NUC תחת systemd משתמש (`masach-private-hub.service`) עם תעודת Tailscale אמיתית, רשימת מקורות מפורשת לאייפון ולשתי הטלוויזיות, וגישה דרך Tailscale/LAN בלבד. פרטים ב-[`scripts/private-hub/README.md`](../scripts/private-hub/README.md).
- אין שיקוף חי, העלאת מדיה, שיתוף קובץ, צילום מסך מרוחק, טקסט חופשי מרוחק או עדכון מערכת Android.
- קיים מימוש 2.1 בקוד הפיתוח לעריכת סדר/הסתרה/שם/רקע ולהעתקה בין חדרים מורשים ב-`remote/`/`hub/`/`contracts/`, עם `profile.commit`/`profile.result`, ETag/`If-Match`, diff, preview חסרי יישומים ואישור מפורש; **צד ה-Android טרם מיישם את מטפל ה-`profile.commit` האטומי**, ולכן שמירה/העתקה מול טלוויזיה 2.0 נכשלות סגור (503/409) בלי הצלחה מדומה. אין בדיקת Safari/מכשיר אמיתי; צילום/הקלדה מקומית/מדיה/שיקוף עדיין מחוץ ל-2.1.
- אין התקנה מרחוק: `POST /updates/commands` מקבל רק `check`, `setMode` ו־`requestDownload`; `install` נדחה, והתקנה בטלוויזיה דורשת אישור מקומי בשלט בלבד. גשר העדכונים בטלוויזיה אינו מחווט, והעדכון נכשל סגור בגלל היעדר עוגן אמון מאושר (`assets/update/metadata-trust-anchor.txt` חסר).
- אין מימוש קצה־לקצה של שליטה, קישורים או עדכונים בגלל פערי האינטגרציה לעיל וכל עוד רכיבי הטלוויזיה אינם מחוברים ל־Home.

### הכרעות אמון, DNS ורשת שנדרשות מהבעלים (חוסמים)

1. **מסלול T2 טרם הוכרע:** צריך לבחור בין (א) דומיין בשליטת הבעלים, DNS מקומי שמפנה אותו ל־hub ותעודה ציבורית תקפה בחידוש DNS-01 (החידוש דורש אינטרנט חיצוני; שימוש מקומי צריך לשרוד הפסקת אינטרנט כשהתעודה בתוקף), לבין (ב) CA פרטי שאושר במפורש עם התקנת שורש אמון והסרה נפרדות בשני המכשירים וב־Safari. אין להשתמש ב־HTTP, כתובת IP בלבד, `localhost` או עקיפת אזהרת תעודה; `ServerOrigin` בצד הטלוויזיה דוחה `http`, כתובות IP ו־`localhost`. עד להכרעה אין להפיץ או להפעיל 2.0.
2. **תעודות ותוקף:** ה־hub צורך `tls_cert` ו־`tls_key` קיימים ומסרב לעלות בלעדיהם; הוא אינו מנפיק או מחדש את תעודת השרת בעצמו. תוקף תעודת לקוח ברירת המחדל הוא 24 שעות, חלון ההתאוששות לחידוש 300 שניות (או תום התעודה הישנה), ואין CRL/OCSP. יש להכריע תוקף, חלון חידוש יזום, תזמון/הפעלה מחדש של השרת לאחר החלפת תעודה, ונוהל כשל/פקיעה.
3. **זהות CA לקוח, שמירה וגיבוי:** `client_ca_cert`/`client_ca_key` אופציונליים; אם אינם מסופקים נוצר CA מקומי בתיקיית הנתונים (מפתח 0600, תעודה 0644, תוקף 10 שנים, שם "not production"). זו אינה תצורת ייצור. יש לספק CA מנוהל, להכריע מי מחזיק ומגבה את מפתח ה־CA בנפרד מתעודת השרת, ואיך מסתובבים/מבטלים אותו. איבוד מפתח ה־CA מחייב צימוד מחדש של כל הטלוויזיות; פגיעה בו מחייבת איפוס וסיבוב.
4. **בידוד רשת:** `bind_hosts` חייב לרשום כתובות IPv4/IPv6 מפורשות של הרשת הביתית; כתובות wildcard כמו `0.0.0.0`, `::` או `*` נדחות. הקוד אינו משנה חומת אש, NAT או VLAN. יש להכריע כתובות האזנה, חסימת IPv6/כלל firewall, הפרדת רשת אורחים, ואיסור העברת פורט מהנתב. אין להסתמך על כתובת IP כאימות.
5. **תפעול NUC ומינימום הרשאות:** יש להכריע חשבון OS מוגבל נפרד (לא root, בלי שינוי שירותים קיימים), בעלות והרשאות על תיקיית נתונים/מפתחות/קונפיגורציה, מכסת דיסק/CPU, פיקוח שירות, גיבוי, שחזור ואיפוס. הקוד יוצר `data_dir` בהרשאות 0700, קובץ טוקן קונסולה וסוקט ב־0600, אך אינו מנהל חשבון OS, הרשאות קובץ SQLite/מפתח שרת או מכסות.
6. **גיבוי, שחזור ונוהל חשד לפגיעה:** אין API או פקודת CLI לאיפוס שרת, לביטול סשן בודד או לניהול גיבוי. יש להכריע יעד גיבוי מוצפן מחוץ למכשיר, מחזיק סיסמה/מפתח נפרד, בדיקת שחזור במארח שני, ושחזור/סיבוב מפתחות לאחר חשד. אין לברר זאת מתוך הנחת "מחיקת תיקייה" כנוהל מוכן.
7. **פערי אינטגרציה פתוחים:** לפני הפעלה אמיתית יש לתקן את כשלי הבדיקות החוצות־רכיבים (תאריך תפוגה, תפקיד לכל פקודה, סשן לשני חדרים, סטטוס אורח), לחבר את מסך הצימוד והלקוח/השער/הקישורים/הנגן/העדכונים ל־Home, להוסיף `<queries>` ל־manifest, ולהחליט על שורש CA מוצמד בטלוויזיה. עד אז אין להפעיל את השירות מול רשת הבית.
8. **אמון עדכונים:** אין מפתח אימות מאושר ל־metadata של עדכונים (`assets/update/metadata-trust-anchor.txt` חסר) ואין Release חתום או metadata. לכן עדכון מהשרת/טלוויזיה נכשל סגור ואין להציג "מעודכן" או עדכון זמין.

### הפעלה מקומית ופקודות בדיקה (למפתחים בלבד, לא פריסה)

הפקודות שלהלן אומתו מול הקוד (`hub/console_cli.py`, `hub/config.py`, `hub/web.py`) ומתארות הרצה מקומית של מימוש ייחוס. **הן אינן הוראות התקנה או פריסה**, ואין להריץ אותן מול רשת הבית, תעודות אמיתיות או פורטים ציבוריים לפני סגירת החוסמים לעיל. אין להפעיל שירות אמיתי על סמך מסמך זה.

קובץ ההגדרות נקרא ב־`--config` ומכיל `public_origin` (רק `https://host` בלי path/query/fragment/userinfo), `bind_hosts` (כתובות מפורשות, ללא wildcard), `bind_port` ו־`data_dir`; `remote_dir` ו־`contracts_dir` ניתנים כברירת מחדל. להרצת השרת חייבים להיות מוגדרים וקיימים `tls_cert` ו־`tls_key`; אפשריים `client_ca_cert`/`client_ca_key` (שניהם או אף אחד), `console_socket` ו־`console_token_file`. קבצי CA מוגדרים חייבים להתקיים; הטוקן והסוקט נוצרים/נבדקים בהרשאות 0600. דוגמת שמות השדות נמצאת ב-[hub/README.md](../hub/README.md), ואינה אישור לערכי ייצור.

פקודות CLI מקומיות (נכון לקוד הנוכחי):

```sh
python3 -m hub serve --config hub/config.json
python3 -m hub console --config hub/config.json invitation --room-name "<room-name>"
python3 -m hub console --config hub/config.json pending
python3 -m hub console --config hub/config.json decision --claim-id <claimId> --verification-number <six-digits> --decision approve
python3 -m hub console --config hub/config.json revoke-device --device-id <deviceId>
python3 -m hub console --config hub/config.json revoke-grant --device-id <deviceId> --grant-id <grantId>
```

`--decision` מקבל `approve` או `reject`; `revoke-grant` דורש גם `deviceId` וגם `grantId`. כלי הבדיקה הזמני (loopback בלבד, מסרב לדרוס קבצים קיימים):

```sh
python3 -m hub gen-test-certs --dir /tmp/masach-dev-pki --hostname localhost --ip 127.0.0.1
```

בדיקות מקומיות (חלקן מרימות שירות זמני על loopback ומייצרות PKI/SQLite זמניים; אינן פונות לאינטרנט ואינן משתמשות במפתחות או מכשירים אמיתיים):

```sh
python3 -m unittest discover -s hub/tests -t . -v
python3 contracts/validate.py
python3 -m unittest discover -s contracts/tests -v
npm --prefix remote run test:unit
./integration/remote-hub/run.sh
```

`integration/remote-hub/run.sh` ידווח על הכשלים הפתוחים המתועדים ב־README שלו; אין להסתיר אותם או להתייחס אליהם כ־PASS. `npm --prefix remote test` מריץ גם בדיקות DOM ב־Chrome headless. אף פקודה מהפקודות שלמעלה לא הורצה לצורך עדכון מסמך זה, ואין בכך אישור להפעיל שירות.

### מה עובד היום בלי שרת

מסך הבית ב־1.0 ובקוד הפיתוח נשאר מקומי: אפליקציות, סדר, בחירה, רקע, תנועה, כינוי, גיבוי מקומי מוצפן (קוד פיתוח) ועדכון ידני/מכשיר אינם תלויים ב־hub. כשה־hub כבוי, כתובת/תעודה שגויה, אין אינטרנט או החיבור נופל, מסך הבית ממשיך לעבוד; פקודות מרוחקות נדחות או מוצגות כלא זמינות בלי להמציא סטטוס. ראו [מדריך המשתמש](USER-GUIDE.md) (כולל [עדכון, גיבוי ושחזור](USER-GUIDE.md#updates-backup) ו-[שחזור Home](USER-GUIDE.md#recovery)).

### פרטיות, שמירה ודיווח

ה־hub המקומי הוא גורם מהימן שיכול לתווך פקודות וקישורים בזיכרון; אין להציג את השירות כהצפנה מקצה לקצה. אין ענן להעברת תוכן ואין טלמטריה חיצונית. פקודות, קטלוג אפליקציות חי וקישורים חיים בזיכרון בלבד; קישור ב־`openLink` אינו נשמר ב־SQLite, אינו נרשם ביומן ואינו מוחזר בהודעת שגיאה. היומן המקומי מכיל רק זמן, מזהה פעולה אקראי, סוג ותוצאה ונשמר 7 ימים. אין לוג בקשות ואין רישום קודים, טוקנים, קישורים, שמות אפליקציות או כינויים. פירוט גבולות האמון, ההרשאות, השמירה והביטול ב-[אבטחה ודיווח](SECURITY.md); פירוט המקומי ב-[פרטיות](PRIVACY.md). אם יאושר ויפורסם מסלול 2.0, יפורסמו כאן מדריך התקנה, גבולות פרטיות ונוהל דיווח מעודכנים.

---

<a id="english"></a>
## English

### What exists in development code (not a Release and not deployed)

| Component | Implemented in development code | Tested and still pending |
|---|---|---|
| `hub/` | Local Python/aiohttp service with SQLite, HTTPS/WSS only (no HTTP), local console on a Unix domain socket only, TV pairing via console, phone/browser pairing with physical TV approval, sessions and `__Host-masach_session` cookie, Host/Origin/CSRF checks, roles and grants, closed commands, 2.1 ETag/`If-Match` profile with typed TV `profile.commit`/`profile.result` atomic ack before save/200, owner-only cross-room copy preview/commit with missing-app preview and explicit confirmation, transient live app catalog, owner-only update requests, in-memory link policy, TV certificate renewal, minimal audit log and a static allowlist serving `remote/`. | Tested by local loopback unit/integration tests with temporary SQLite, temporary PKI and synthetic rooms. Not tested on a NUC, home network, Safari/iOS, Android TV device or real certificates, and not deployed. |
| `contracts/v1/` | JSON Schema 2020-12 schemas, OpenAPI 3.1, valid/invalid examples, role and policy constants, pairing/renewal protocol vectors, and renewal notes in [contracts/RENEWAL.md](../contracts/RENEWAL.md). | Tested offline with `contracts/validate.py` and contract tests. Does not promise a stable 2.0 API and does not replace device testing. |
| `remote/` | Static Same-Origin browser interface in Hebrew RTL and English LTR: `/pair` without a secret in the URL, explicit room selection, truthful state (`paused`/`approval_modal`/`unavailable`/`lastSeen`), D-pad remote, app launch from the live catalog, manual-paste link send, owner-only Updates tab (`check`, `setMode`, `requestDownload` only), owner grant revocation, logout for all roles, accessibility and 44px touch targets. No clipboard read, third-party scripts, Service Worker; CSRF stays in memory and `localStorage` holds only `masach.lang`. | Tested with Node and synthetic Chrome headless DOM tests. Not tested on real Safari/iOS, physical VoiceOver or standalone Home-Screen mode; the integration suite exposes open gaps (below). |
| TV development components | Kotlin modules for pairing (EC P-256 key in Android Keystore, public JWK only, ES256 proof, certificate-chain validation, renewal, `noBackupFilesDir/remote/pairing/identity.json` 0600 storage, local unpair), standalone `PairingScreen`, closed-command gate with queue/sequence/dedupe/approval modal, outbound mTLS WSS client, link validation/DNS/redirect policy, guarded Media3 player, and owner update bridge. | Tested by JVM/synthetic tests and isolated runs. **They are not wired into Home or a Release:** `PairingScreen` is not mounted in any screen, the socket/gate/links/player/update bridge are not wired into Home or Application, there is no QR rendering, no periodic certificate renewal scheduler, and the manifest lacks `<queries>` for browser and YouTube. There is no device/emulator test of 2.0. |
| `integration/remote-hub/` | Loopback cross-component harness using the real hub, real `remote/` modules through Node, and the app's Kotlin command code. | Its README documents open failures in current code: `expiresAt` computed from a monotonic clock (1970 timestamp rejected by the TV parser), browser roles mixed on one WSS connection without an authenticated per-command role, one grant per browser session so pairing a second room overwrites the cookie and leaves an orphan session, and a guest not allowed to poll its own command status. Explicit logout has since been implemented separately. |
| Media transfers (2.2) | Reserved in `contracts` only. | All `/v1/devices/{id}/transfers`, `/v1/transfers/{id}`, `/complete` and `/content` routes are unregistered and return 404. No media upload, file sharing, temporary receive area or timed deletion exists. |

Detailed developer references are [hub/README.md](../hub/README.md), [remote/README.md](../remote/README.md), [contracts/README.md](../contracts/README.md) and [integration/remote-hub/README.md](../integration/remote-hub/README.md).

### Not available in 2.0 yet

- No public server Release, internet port opening or NAT change. A permanent private NUC service is active with a real Tailscale certificate and explicit source allowlisting; see [`scripts/private-hub/README.md`](../scripts/private-hub/README.md).
- No live mirroring, media upload, file sharing, remote screenshot, remote free text or Android OS update.
- 2.1 owner profile editing/reordering and cross-room copy are implemented in development source under `remote/`/`hub/`/`contracts/` with ETag/`If-Match`, `profile.commit`/`profile.result`, diff/missing-app preview and explicit confirmation. **The Android side does not yet implement the atomic `profile.commit` handler**, so saves/copies against a 2.0 TV fail closed (503/409) instead of falsely succeeding. No real Safari/device test; capture/local typing/media/mirroring remain outside 2.1.
- No remote install: `POST /updates/commands` accepts only `check`, `setMode` and `requestDownload`; `install` is rejected, and TV installation requires local physical-remote approval only. The TV update bridge is not wired, and updates fail closed because no approved trust anchor is packaged (`assets/update/metadata-trust-anchor.txt` is absent).
- No end-to-end control, link or update flow until the integration gaps above are fixed and the TV components are wired into Home.

### Owner trust, DNS and network decisions (blockers)

1. **T2 trust path is undecided:** choose either (a) an owner-controlled domain, local DNS resolving it to the hub, and a valid public certificate renewed via DNS-01 (renewal needs external internet; local use must survive an internet outage while the certificate is valid), or (b) an explicitly approved private CA with separate trust-root install and removal on both boxes and Safari. Do not use HTTP, an IP address alone, `localhost` or a certificate-warning bypass; the TV `ServerOrigin` rejects `http`, IP addresses and `localhost`. Do not distribute or run 2.0 before this decision.
2. **Certificates and validity:** the hub consumes existing `tls_cert` and `tls_key` and refuses to start without them; it does not issue or renew the server certificate itself. Default TV client-certificate validity is 24 hours, renewal recovery grace is 300 seconds (or the old certificate expiry), and there is no CRL/OCSP. Decide validity, proactive renewal window, server reload/restart after certificate replacement, and expiry/failure handling.
3. **Client CA identity, custody and backup:** `client_ca_cert`/`client_ca_key` are optional; when absent a local CA is generated in the data directory (key 0600, certificate 0644, 10-year validity, name "not production"). That is not a production setup. Provide a managed CA and decide who holds and backs up the CA key separately from the server key, and how to rotate/revoke it. Losing the CA key forces re-pairing all TVs; suspected compromise forces reset and rotation.
4. **Network isolation:** `bind_hosts` must list explicit home-network IPv4/IPv6 addresses; wildcard addresses such as `0.0.0.0`, `::` or `*` are rejected. The code does not change firewall, NAT or VLAN. Decide listen addresses, IPv6/firewall blocking, guest-network isolation and a ban on router port forwarding. An IP address alone is not authentication.
5. **NUC operations and least privilege:** decide a separate limited OS account (not root, no changes to existing services), ownership/permissions for the data directory/keys/config, disk/CPU quota, service supervision, backup, restore and reset. Code creates `data_dir` with 0700, console socket/token with 0600, but does not manage the OS account, SQLite/server-key file modes or quotas.
6. **Backup, recovery and suspected-compromise procedure:** there is no API or CLI for server reset, individual session management or backup. Decide an encrypted off-host backup destination, a separate password/key custodian, a restore drill on a second host, and key rotation/recovery after suspected compromise. Do not treat "delete the directory" as a ready procedure.
7. **Open integration gaps:** before real use, fix the cross-component failures (expiry timestamp, per-command role, two-room session, guest status polling), wire pairing/management, socket/gate, links/player and update bridge into Home, add manifest `<queries>`, and decide on pinned TV CA roots. Do not run the service on the home network until then.
8. **Update trust:** no approved update metadata key exists (`assets/update/metadata-trust-anchor.txt` absent), and there is no signed Release or metadata. Update checks therefore fail closed and must not claim "up to date" or show an available update.

### Local run and test commands (developers only, not deployment)

The commands below were verified against source (`hub/console_cli.py`, `hub/config.py`, `hub/web.py`) and describe a local reference implementation. **They are not installation or deployment instructions**, and must not be run against the home network, real certificates or public ports until the blockers above are closed. No real service is started on the basis of this document.

The config file passed to `--config` contains `public_origin` (`https://host` only, no path/query/fragment/userinfo), `bind_hosts` (explicit addresses, no wildcard), `bind_port` and `data_dir`; `remote_dir` and `contracts_dir` have defaults. To start the server, `tls_cert` and `tls_key` must be configured and exist; optional keys are `client_ca_cert`/`client_ca_key` (both or neither), `console_socket` and `console_token_file`. Configured CA files must exist; the token and socket are created/checked with 0600. A field-name example is in [hub/README.md](../hub/README.md) and is not approval for production values.

Local CLI commands (current source):

```sh
python3 -m hub serve --config hub/config.json
python3 -m hub console --config hub/config.json invitation --room-name "<room-name>"
python3 -m hub console --config hub/config.json pending
python3 -m hub console --config hub/config.json decision --claim-id <claimId> --verification-number <six-digits> --decision approve
python3 -m hub console --config hub/config.json revoke-device --device-id <deviceId>
python3 -m hub console --config hub/config.json revoke-grant --device-id <deviceId> --grant-id <grantId>
```

`--decision` accepts `approve` or `reject`; `revoke-grant` requires both `deviceId` and `grantId`. Temporary test-only helper (loopback only, refuses to overwrite existing files):

```sh
python3 -m hub gen-test-certs --dir /tmp/masach-dev-pki --hostname localhost --ip 127.0.0.1
```

Local tests (some start a temporary loopback service with temporary PKI/SQLite; none contacts the internet or uses real keys/devices):

```sh
python3 -m unittest discover -s hub/tests -t . -v
python3 contracts/validate.py
python3 -m unittest discover -s contracts/tests -v
npm --prefix remote run test:unit
./integration/remote-hub/run.sh
```

`integration/remote-hub/run.sh` reports the open failures documented in its README; do not hide them or treat them as PASS. `npm --prefix remote test` also runs Chrome headless DOM tests. None of these commands was run for this documentation update, and none authorises starting a service.

### What works today without a server

Masach Home in 1.0 and current development source stays local: apps, order, selection, wallpaper, motion, nickname, local encrypted backup (development code) and manual/device update do not depend on the hub. If the hub is off, the hostname/certificate is wrong, internet is down or the connection drops, Home keeps working; remote commands are rejected or shown unavailable without inventing status. See the [user guide](USER-GUIDE.md), including [update, backup and restore](USER-GUIDE.md#updates-backup-en) and [Home recovery](USER-GUIDE.md#recovery-en).

### Privacy, retention and reporting

The local hub is a trusted party that can broker commands and in-memory links; do not describe the service as end-to-end encrypted. There is no cloud content relay or external telemetry. Commands, the live app catalog and live links exist only in process memory; an `openLink` link is not stored in SQLite, not logged and not returned in an error message. The local audit table contains only time, random action id, type and result and is retained 7 days. There are no request logs and no logging of codes, tokens, links, app names or nicknames. Security boundaries, permissions, retention and revocation are detailed in [security and reporting](SECURITY.md); local data is in the [privacy policy](PRIVACY.md). If a 2.0 path is approved and released, updated installation, privacy and reporting documentation will be published here first.
