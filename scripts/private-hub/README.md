# Masach private hub: שירות קבוע ב־NUC

שירות פרטי קבוע שמפעיל את ה־hub של מסך על פורט 8454, נגיש רק מהאייפון (Tailscale) ומשתי הטלוויזיות (LAN), עם רשימת מקורות מפורשת. זה החליף את שרת הניסוי הזמני.

## שמירת החיבור בטלפון של בעל החדר

השדה האופציונלי `owner_session_days` בקובץ ההגדרות הפרטי קובע את משך החיבור. ברירת המחדל היא 0, כלומר 30 דקות ללא פעילות ועד 12 שעות בסך הכול. הערך `-1` משאיר חיבור בעלים פעיל עד ניתוק או ביטול הרשאה, בכפוף לשמירת העוגייה בדפדפן. הערך 1 מאפשר יום ללא פעילות ועד שבוע. הערך 7 מאפשר שבוע ללא פעילות ועד 30 יום.

הארכה חלה רק כאשר כל החדרים מחוברים בהרשאת בעלים. הטלפון שומר עוגייה מאובטחת גם לאחר סגירת הדפדפן. מי שיכול להשתמש בדפדפן הפתוח יוכל לשלוט בחדרים. יציאה מבטלת את החיבור. צירוף חדר אינו מאפס את המועד הסופי. הרשאות שפגו דורשות צימוד חדש.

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

### Optional paired YouTube navigation

Off by default. Use only after the TV owner approves pairing Google TV Remote Service to the host. The paired credential allows TV-wide remote control. Keep it outside the repo under the private state directory in `google-remote/{cert,key}.pem` (directory 0700, files 0600). Install androidtvremote2 0.3.3 with its dependencies in the service environment or under `navigation-deps/`. The private `paired-navigation.json` maps one enrolled `device_id` to its TV LAN `host`. Restart the private hub after configuration. Remove the mapping and restart to disable, then unpair the remote on the TV to revoke access.

Only owner arrows and Select explicitly rejected with `not_foreground` are eligible, within the original deadline. Both the launcher and paired service must report an eligible external app and YouTube respectively. Back remains native. No key replay on timeout. A successful write indicates dispatch, not confirmation that the focus moved.

For a paired room, the private hub also exposes an owner-only Home action. Sleep uses POWER only on a fresh positive power report. Wake uses POWER only on a fresh off report and otherwise sends HOME to dismiss the screen saver. Additional paired-home-*.json files use sibling credential directories and support Home and power only. It cannot reach a device whose network is asleep. Switching apps waits for a fresh Home state before using the normal visible-app command. A paired owner may request a single Home-only preview without a TV prompt when the TV reports requiresPhysicalApprovalPerCapture=false. Older builds retain the prompt.
