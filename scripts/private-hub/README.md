# Masach private hub: שירות קבוע ב־NUC

שירות פרטי קבוע שמפעיל את ה־hub של מסך על פורט 8454, נגיש רק מהאייפון (Tailscale) ומשתי הטלוויזיות (LAN), עם רשימת מקורות מפורשת. זה החליף את שרת הניסוי הזמני.

## מה נשמר בין הפעלות

הכל נמצא בתיקייה פרטית `~/.local/share/masach/private-hub` (0700):

- `config.json`: כתובת המארח, ה־IP ב־Tailscale, ה־IP ב־LAN ורשימת המכשירים המורשים (`approved_peers`).
- `pki/client_ca_cert.pem`, `pki/client_ca_key.pem`: CA קבוע ל־mTLS של הטלוויזיות (10 שנים).
- `pki/server_cert.pem`, `pki/server_key.pem`: תעודת Tailscale הציבורית של `nuc-1.tailnet-name.ts.net`.
- `data/hub.sqlite3`: חדרים, מכשירים מצומדים, סשנים והרשאות.
- `console.token` + `console.sock`: קונסולה מקומית בלבד.

ה־hub מאזין רק על שני ה־IP שהוגדרו בפורט 8454. כל בקשה ממקור שאינו ברשימה מקבלת `403 peer_not_allowed`. אין bind על `0.0.0.0`, אין Funnel ואין חשיפה לאינטרנט.

## הפעלה ראשונה

```sh
export STATE="$HOME/.local/share/masach/private-hub"
python3 scripts/private-hub/private_hub.py init-config \
  --state-dir "$STATE" \
  --host nuc-1.tailnet-name.ts.net \
  --tailnet-ip 100.64.0.10 \
  --lan-ip 192.168.1.20 \
  --peer iphone:<iphone-tailnet-ip>:tailnet \
  --peer tv-living:192.168.1.50:lan \
  --peer tv-bedroom:192.168.1.51:lan \
  --explicit-opt-in
python3 scripts/private-hub/private_hub.py prepare --state-dir "$STATE"
scripts/private-hub/install-service.sh
```

`prepare` מייצר את ה־CA הקבוע, את ה־token ואת `hub_config.json`, ומנפיק תעודת Tailscale אם חסרה או שפגה בתוך 14 יום. `install-service.sh` מתקין ומפעיל שני unit־ים של systemd משתמש: `masach-private-hub.service` (רץ תמיד, `Restart=always`) ו־`masach-private-hub-cert.timer` (בודק פעם בשבוע אם התעודה מתקרבת לפקיעה ומחדש אותה; אם היא התחדשה השירות מופעל מחדש). אין צורך ב־root.

בדיקות:

```sh
python3 -m unittest discover -s scripts/private-hub/tests -v
python3 scripts/private-hub/private_hub.py status --state-dir "$STATE"
systemctl --user status masach-private-hub.service
journalctl --user -u masach-private-hub.service -n 50
```

## צימוד מכשירים אחרי הפעלה ראשונה

הצימוד נשמר ב־SQLite וב־CA הקבוע, כך שהוא נשאר לאחר restart, reboot והפעלה מחדש של השירות. אין צורך לצמד מחדש בכל הפעלה.

1. **הטלוויזיות (אפליקציית השיקוף הנפרדת `io.github.davidrotner.masach.trial`):**
   ```sh
   python3 -m hub console --config "$STATE/hub_config.json" invitation --room-name "סלון"
   ```
   מזינים בטלוויזיה את הכתובת המוצגת מראש (`https://nuc-1.tailnet-name.ts.net:8454`) ואת קוד ההזמנה, משווים את מספר האימות שמופיע בטלוויזיה מול
   `python3 -m hub console --config "$STATE/hub_config.json" pending`,
   ומאשרים בקונסולה המקומית:
   ```sh
   python3 -m hub console --config "$STATE/hub_config.json" decision \
     --claim-id "<claimId>" --verification-number "<six-digits>" --decision approve
   ```
2. **טלפון הבעלים:** בטלוויזיה לוחצים «צור קוד צימוד לטלפון בעלים», פותחים באייפון את `https://nuc-1.tailnet-name.ts.net:8454/pair`, מזינים את הקוד ומאשרים פיזית בשלט הטלוויזיה.
3. **האפליקציה הראשית (`io.github.davidrotner.masach`)**: צימוד הטלוויזיה לשרת מתבצע מהמסך «צימוד וניהול חיבור» עם אותה כתובת שרת (`nuc-1.tailnet-name.ts.net:8454`) וקוד הזמנה חדש מהקונסולה.

כתובת השלט באייפון: `https://nuc-1.tailnet-name.ts.net:8454/`  
כתובת השיקוף באייפון: `https://nuc-1.tailnet-name.ts.net:8454/mirroring-trial/safari/sender.html`

## שינוי רשימת מכשירים

עורכים את `config.json` הפרטי (0600), מריצים `prepare` ואז `systemctl --user restart masach-private-hub.service`. הקובץ נטען מחדש בכל הפעלה; אין צורך בצימוד מחדש כל עוד ה־CA והמסד נשמרים.

## מגבלות

- האייפון חייב להיות מחובר ל־Tailscale; הטלוויזיות פונות ל־LAN דרך הכתובת שבנויה באפליקציית הניסוי הנפרדת.
- תעודת הטלוויזיה (mTLS) תקפה שנה; אפליקציית הניסוי הנפרדת אינה מחדשת תעודה אוטומטית, ולכן אחרי שנה יש לצמד מחדש.
- השיקוף עצמו הוא וידאו בלבד, פועל רק כשדף השידור פתוח באייפון, ללא שמע וללא הקלטה; המדיה עוברת ישירות בין המכשירים בבית.
