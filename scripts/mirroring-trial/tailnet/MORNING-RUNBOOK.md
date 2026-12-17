# מסלול בוקר למפעיל לניסוי Tailscale 3.0 פרטי

מסמך תפעול קצר לבוקר. אין כאן הפעלה אוטומטית, אין שינוי ב־Tailscale, ב־Serve/Funnel, בשירותים קיימים או במכשירים, ואין כתיבה לקובץ התצורה הפרטי.

## הכנה

```sh
export CONFIG="$HOME/.local/share/masach/trials/<trial>/trial.json"
export RUNTIME_ROOT="$HOME/.local/share/masach/tailnet-trial-runtime"
export APK="/path/to/mirror-receiver-trial-debug.apk"
export APK_SHA256="<64-hex-exact-sha256>"

install -d -m 700 "$RUNTIME_ROOT"
```

- `RUNTIME_ROOT` חייב להיות תיקייה אמיתית, פרטית (`0700`), בבעלות המשתמש ובתוך תיקיית הבית. אין להשתמש ב־`/tmp`.
- `APK`/`APK_SHA256` אופציונליים. אם מוסרים את שניהם, בדיקת ה־APK מדולגת עם אזהרה. אם מספקים SHA256, הוא חייב להיות מלא ומדויק (64 תווי hex).
- את `explicit_opt_in` משנה הבעלים ידנית בקובץ הפרטי. אף עוזר כאן לא עושה זאת.

## 1. בדיקת מוכנות לקריאה בלבד

```sh
scripts/mirroring-trial/tailnet/readiness.sh \
  --config "$CONFIG" \
  --runtime-root "$RUNTIME_ROOT" \
  --live \
  --allow-disjoint-existing-funnel \
  --apk "$APK" \
  --apk-sha256 "$APK_SHA256"
```

- `readiness.sh` הוא לקריאה בלבד. אם בקובץ הפרטי `explicit_opt_in: false`, הוא מדמה `true` בזיכרון בלבד ומדפיס אזהרה. הקובץ לא נכתב ולא משתנה.
- הדגל `--allow-disjoint-existing-funnel` נדרש רק כשיש מיפוי Funnel קבוע ולא קשור ב־8443 שמאשרים במפורש. בלעדיו כל Funnel חוסם. אם אין מיפוי כזה, השאירו את הדגל בחוץ.
- בדיקה חיה אחרונה (06:12 שעון ישראל) עברה עם סימון opt-in בזיכרון ועם הדגל המוגבל; המיפוי הזמני של Serve על 8454 כבר לא קיים. אם תופיע שוב התנגשות 8454, עצרו.
- אין להמשיך אם `ok` אינו `true` או אם יש blocker, למשל `serve_port_8454_conflict`, `funnel_forbidden`, `insufficient_free_space`, `runtime_root_permissions_not_0700` או אי־התאמת SHA256.

## 2. הפעלת שרת זמנית

קודם הבעלים מוודא ש־`explicit_opt_in: true` בקובץ הפרטי. אחר כך:

```sh
scripts/mirroring-trial/tailnet/start.sh \
  --config "$CONFIG" \
  --runtime-root "$RUNTIME_ROOT" \
  --confirm-live-start \
  --allow-disjoint-existing-funnel
```

- בלי `explicit_opt_in: true` על הדיסק הפעלה נדחית גם אם `readiness.sh` הצליח בסימון בזיכרון.
- בלי `--confirm-live-start` הסקריפט מסרב מיד בלי תופעות לוואי.
- `start.sh` דורש גם את `--allow-disjoint-existing-funnel` אם קיים המיפוי הקבוע שאושר; אחרת מדלגים עליו. אין להוסיף דגלים אחרים.
- השרת רץ עד תום `lifetime_seconds` או עד Ctrl-C. משך הריצה מוגבל מראש (60–3600 שניות) וכל תיקיית הריצה, ה־CA הזמני וקובץ המצב נמחקים בסיום.

## 3. צימוד הטלוויזיה (Enrollment)

בטרמינל נוסף, כשהשרת רץ:

```sh
RUN_DIR="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["run_dir"])' "$RUNTIME_ROOT/active-run.json")"

python3 -m hub console --config "$RUN_DIR/hub_config.json" \
  invitation --room-name "<room-name>"
```

1. פותחים בטלוויזיה את אפליקציית הניסוי הנפרדת `io.github.davidrotner.masach.trial`.
2. מזינים את הכתובת המדויקת `https://<host>:8454` (אם נבנה מסלול LAN, היא ממולאת מראש) ואת קוד ההזמנה בן 8 הספרות.
3. לוחצים «צמד טלוויזיה באמצעות קוד הזמנה». הטלוויזיה מציגה מספר אימות בן 6 ספרות.
4. משווים מול המסך ומאשרים רק בקונסולה המקומית:

```sh
python3 -m hub console --config "$RUN_DIR/hub_config.json" pending

python3 -m hub console --config "$RUN_DIR/hub_config.json" decision \
  --claim-id "<claimId>" \
  --verification-number "<six-digits>" \
  --decision approve
```

הטלוויזיה מקבלת זהות mTLS נפרדת תחת ה־CA הזמני של הריצה.

## 4. צימוד פיזי של הטלפון (Owner Pairing)

1. בטלוויזיה לוחצים «צור קוד צימוד לטלפון בעלים». מוצגים קוד בן 8 ספרות, מספר אימות בן 6 ספרות והכתובת הקבועה `https://<host>:8454/pair`.
2. באייפון ב‑Safari פותחים את הכתובת הקבועה הזו, מזינים את הקוד בן 8 הספרות ושולחים.
3. משווים את מספר ההתאמה שמופיע בטלוויזיה מול מספר ההתאמה בטלפון.
4. מאשרים רק בשלט הפיזי של הטלוויזיה: הדיאלוג מוצג כברירת מחדל דחייה («דחה»), ולוחצים «אשר» רק אם המספרים זהים. אין אישור מהטלפון או מהמסך על ידי לחיצה בדפדפן.
5. אחרי האישור הטלפון מקבל סשן בעלים לאותו origin. אין לשתף את הקוד או את מספר האימות.

## 5. שיקוף מ‑Safari (Sender)

1. באותה ספארי פותחים `https://<host>:8454/mirroring-trial/safari/sender.html` (אותו origin, לא `file://` ולא דף סטטי חיצוני).
2. הדף נפתח במצב תצוגה מקדימה מקומית בלבד. לוחצים «בדוק התחברות וחדר נוכחי», בוחרים חדר, מסמנים הסכמה נפרדת לשליחה ולוחצים «צור בקשת שידור ממתינה». עדיין אין לכידה ואין WebRTC.
3. בטלוויזיה לוחצים «טען סשנים מהשרת» או «רענן רשימת סשנים», מוצאים את הבקשה הממתינה, לוחצים «אישור פיזי לבקשת שיקוף» ומאשרים שוב בשלט הפיזי («אשר», ברירת המחדל דחייה).
4. בספארי ממתינים שסטטוס הסשן יציג אישור פיזי (`tvPhysicalApproved: true`), ואז לוחצים «התחל שידור מפורש». בורר המערכת נפתח רק עכשיו; בוחרים מקור וידאו יחיד, בלי שמע. `getDisplayMedia({video:true,audio:false})` ו־`RTCPeerConnection` עם `iceServers: []` נוצרים רק בלחיצה המפורשת הזו.
5. בטלוויזיה מרעננים את רשימת הסשנים ולוחצים «התחל קליטה (פעולה מפורשת)» רק כשהסשן `active` וההצעה זמינה. אין הפעלה אוטומטית.
6. עצירה: «עצור» בספארי ו/או «עצור ונקה עכשיו» בטלוויזיה. אין חידוש אוטומטי; שידור חדש דורש סשן חדש, אישור פיזי חדש והסכמה חדשה.

## 6. ניקוי

עוצרים את `start.sh` ב־Ctrl-C או ממתינים לפקיעת הזמן, ואז:

```sh
scripts/mirroring-trial/tailnet/cleanup.sh --runtime-root "$RUNTIME_ROOT"
```

הניקוי עוצר רק תהליך שתואם למצב הרשום ומוחק רק את תיקיית `run-<id>` וקובץ המצב של אותה ריצה. הוא אידמפוטנטי; אם אין ריצה פעילה הוא מחזיר `no_active_run`. תיקיית `RUNTIME_ROOT` נשארת. אין כאן שינוי ב־Serve, Funnel או Tailscale.

## מגבלות שחייבות להישאר על השולחן

- אין הפעלה אוטומטית ואין הצפה/המרה של opt-in. `readiness.sh` מדמה רק בזיכרון; `start.sh` דורש `explicit_opt_in: true` בקובץ הפיזי וגם `--confirm-live-start`.
- ה־CA וה־SQLite נוצרים זמנית לכל ריצה ונמחקים בניקוי. לכן כל ריצה חדשה דורשת צימוד טלוויזיה מחדש, צימוד טלפון מחדש ואישור פיזי חדש. אין חידוש תעודה ב־UI הניסוי.
- הניסוי הוא וידאו בלבד, foreground-only, בלי שמע, מיקרופון, מצלמה, הקלטה או מדיה דרך השרת; `iceServers: []` בלי STUN/TURN/ממסר. מעבר לאפליקציה או נעילה עוצרים את ה־sender.
- זה אינו ניסוי S1/S2/QA10 ואין כאן ראיה למכשיר אמיתי, Safari אמיתי, 20 דקות, fps, שיהוי או איכות. תוכן מוגן/DRM עלול להישאר שחור; mDNS/`.local`, קודקים ו־ARM32 לא אומתו.
- הטלוויזיה חייבת לפתור את שם ה־`ts.net` המדויק לכתובת ה־LAN ולסמוך על תעודת Tailscale הציבורית, או להשתמש במסלול LAN שנבנה במפורש. פרטי DNS/trust ואמון Android אינם חלק מהעוזר.
- `--allow-disjoint-existing-funnel` מאשר רק את המיפוי הקבוע ב־8443. הוא אינו מכבה Funnel, אינו מסיר Serve ואינו מתיר Foreground או מיפוי ל־8454. כל ספק או התנגשות חדשה נחסמים.
- אם `/tmp` מלא או שהמאזין על 8454 תפוס, אין לעקוף את הבדיקות; יש לעצור, לפנות רק את מה שהבעלים אישר במפורש ולחזור ל־`readiness.sh`.
- אין לשנות את קובץ התצורה, את מפתחות ה־CA או את שירותי המארח מתוך הניסוי. כל שינוי כזה דורש אישור נפרד של הבעלים.
