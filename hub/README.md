# Masach Hub 2.0 — שרת מקומי (מימוש ייחוס)

המימוש הזה חי בתוך `hub/**` בלבד. הוא לא שינה את `app/`, `remote/` או `contracts/`, ולא נגע במכשירים, ב־NUC, ברשת הבית או בשירותים קיימים.

המצב: שרת HTTP/HTTPS ו־WSS מקומי בפועל, עם SQLite, צימוד טלוויזיה בקונסולה מקומית, אישור פיזי לשיתוף טלפון/דפדפן, סשנים מאובטחים, בקרות פקודות סגורות ואידמפוטנטיות, קישורים בזיכרון בלבד, עדכונים לבעלים בלבד, פרופיל עם ETag וניתוב סטטי של `remote/`. הבדיקות המקומיות עוברות על loopback עם תעודות זמניות וחדרים סינתטיים.

## מה קיים בפועל

| קובץ | תפקיד |
|---|---|
| `hub/config.py` | הגדרות שרת, כתובות האזנה מפורשות, זמנים קבועים וחריגות בדיקה |
| `hub/contracts.py` | טעינת `contracts/v1` ואימות JSON Schema 2020-12 |
| `hub/crypto.py` | JWK ציבורי, חתימת ES256, תמליל צימוד, הנפקת תעודות לקוח ו־TLS |
| `hub/links.py` | מדיניות הקישור המדויקת מ־M4/M6 (46 מקרי שלילה) |
| `hub/store.py` | מסד SQLite מקומי (חדרים, מכשירים, הרשאות, סשנים, צימודים, פרופיל, עדכונים, יומן) |
| `hub/service.py` | הלוגיקה: צימוד, אישורים, הרשאות, ETag, פקודות, WSS, עדכונים, ביטולים וניקוי |
| `hub/web.py` | אפליקציית הרשת: HTTPS, Host/Origin/CSRF, קובץ סטטי מ־`remote/`, ניתובים |
| `hub/console_web.py` | אפליקציית הקונסולה על Unix socket מקומי בלבד |
| `hub/server.py` | הרצת שני השרתים, TLS עם אימות תעודת לקוח אופציונלי, ניקוי |
| `hub/console_cli.py` | פעולות קונסולה מקומיות משורת הפקודה |
| `hub/tls_dev.py` | יצירת PKI זמני ל־loopback לבדיקות בלבד |
| `hub/tests/` | בדיקות יחידה ואינטגרציה עם שני חדרים, שליליות אבטחה, פקיעה, replay ובידוד |

### משטח האינטגרציה המדויק

- **רשת TLS** (HTTPS/WSS, ללא HTTP): `GET /v1/session`, `DELETE /v1/session`, `GET /v1/devices`, `GET /v1/devices/{id}`, `GET /v1/devices/{id}/apps`, `POST /v1/devices/{id}/commands`, `GET /v1/devices/{id}/commands/{requestId}`, `GET/PUT /v1/devices/{id}/profile`, `GET /v1/devices/{id}/grants`, `DELETE /v1/devices/{id}/grants/{grantId}`, `GET /v1/devices/{id}/updates`, `POST /v1/devices/{id}/updates/commands`, `GET /v1/devices/{id}/updates/commands/{requestId}`, `POST /v1/pairings/challenges`, `POST /v1/pairings/claim`, `POST /v1/pairings/claims/{claimId}/status`, `GET /v1/tv` (WSS), `POST /v1/tv/pairing-sessions`, `GET /v1/tv/pairing-sessions/{pairingSessionId}`, `POST /v1/tv/pairing-claims/{claimId}/decision`, `POST /v1/tv/certificates/renewal-challenges`, `POST /v1/tv/certificates/renew`.
- **קונסולה מקומית** ב־Unix socket (`console.sock`, הרשאת 0600) עם כותרת `X-Masach-Console-Session`: `POST /v1/console/invitations`, `GET /v1/console/pairing-claims`, `POST /v1/console/pairing-claims/{claimId}/decision`, `POST /v1/console/devices/{deviceId}/revoke`, וגם `DELETE /v1/devices/{id}/grants/{grantId}`. נתיבי הקונסולה אינם מורכבים על מאזין הרשת ומחזירים `404` גנרי שם.
- **סטטי**: `/`, `/index.html`, `/pair`, `/pair/`, `/pair.html`, `/manifest.webmanifest` ו־`/assets/*` לפי רשימת ההיתר הסגורה שלהלן. כל נתיב אחר מחזיר `404`. `/pair` ללא סוד ב־URL. כותרות CSP, `Cache-Control: no-store`, `X-Content-Type-Options`, `Referrer-Policy`, `X-Frame-Options`, `Permissions-Policy` ו־HSTS. אין CORS ואין סקריפטים מצד שלישי.
- **העברות 2.2 (JPEG/PNG בלבד)**: נתיבי `/v1/devices/{id}/transfers`, `/v1/transfers/{id}`, `/complete`, `/content` ו־`POST /v1/tv/transfers/approvals/{requestId}` רשומים כעת ב־2.2 בלבד (עדיין כבויים ב־2.0) וממומשים דרך `hub/transfers/**`; פירוט מדויק של endpoints, `capabilities.transfers`, `transfer.ready`, אישור אורח פיזי, אימות worker ו־QA09 ב-[hub/transfers/README.md](transfers/README.md) וב-[contracts/TRANSFERS-2.2.md](../contracts/TRANSFERS-2.2.md). וידאו/HEIC נדחים סגור.
- **כשל סגור**: פעולה לא נתמכת על נתיב מוכר מחזירה `405` JSON; נתיב לא מוכר `404`; כותרת `Host` חייבת להיות בדיוק ה־host של `public_origin`; `Origin` אם קיים חייב להיות בדיוק `public_origin`; כל שינוי עם cookie דורש `Origin` מדויק ו־`X-Masach-CSRF` תואם סשן; העוגייה `__Host-masach_session` מוגדרת `Secure; HttpOnly; SameSite=Strict; Path=/` בלי `Domain`, `Max-Age` או `Expires`. התנתקות `DELETE /v1/session` דורשת cookie תקין, `Host`, `Origin` ו־CSRF, מוחקת רק את הסשן הנוכחי ומחזירה `Set-Cookie: __Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0`; היא אינה מבטלת grantים, מכשירים או סשנים אחרים.
- **צימוד**: קוד 8 ספרות בתוקף 120 שנ׳, עד 5 ניסיונות מצטברים, challenge חד־פעמי בתוקף 120 שנ׳; חתימת ES256 על התמליל `masach-pairing-claim-v1\nchallengeId\nnonce\npurpose\ncode` (ללא שורה אחרונה). אישור קונסולה או לחיצה פיזית בטלוויזיה צורך את הקוד פעם אחת; מסירת enrollment/grant+browser session מתבצעת פעם אחת ואז `consumed`. JWK עם `d` נדחה.
- **תעודות טלוויזיה**: תעודת לקוח EC P-256 נחתמת ב־CA הלקוחות המקומי של השרת, נשמרת טביעת SHA-256 ומוחזרת שרשרת PEM. `/v1/tv` ואימות mTLS בודקים את טביעת התעודה מול המכשיר ומוודאים שלא בוטל ולא פג. חידוש לפי החוזה המעודכן: `POST /v1/tv/certificates/renewal-challenges` ב־mTLS מחזיר challenge חד־פעמי מסוג `tv_renewal` עם `authCertificateFingerprintSha256`; ההוכחה ב־`POST /v1/tv/certificates/renew` היא ES256 במפתח החדש על השורות `masach-tv-certificate-renewal-v1`, `challengeId`, `nonce`, `purpose`, `deviceId`, `roomId`, טביעת תעודת האימות וטביעת ה־JWK החדש (RFC 7638, SHA-256 lowercase hex). הסיבוב אטומי, התעודה הפעילה מוחלפת מיד, והתעודה הישנה מתקבלת רק בנתיבי החידוש לחלון התאוששות של עד 300 שנ׳ ומוגבל ל־`notAfter` שלה; אחרי החלון נדרש צימוד מחדש מהקונסולה עם `deviceId` חדש.
- **WSS**: hello עם טווח פרוטוקול `1.0`, `hello.ack` עם הקבועים (15/45 שניות heartbeat, 2/10/5 שניות תפוגות, חלון דדופ 600 שניות) ו־`hubCapabilities.appCatalog`, heartbeat, `state` עם אימות אמת סמנטי (אין `playing` חיצוני או `playing` בלי פריים ראשון; מצב מודאל חייב לעצור קבלה), `app.catalog` מה־TV (היטל זמני של יישומים גלויים ניתנים להפעלה: `catalogRevision`, `reportedAt`, `visibleApps:[{packageId,label}]` מוגבל 512/128, ללא כפילויות או מזהים מוסתרים, נשמר בזיכרון החיבור בלבד ונמחק בניתוק/החלפה/heartbeat timeout/ביטול), `command.result`, `update.result`, `update.state`, `pairing.pending`, `revoked` וסגירות `4400`, `4401`, `4403`, `4408`. תור פקודות אחד לחיבור, `sequence` משותף ל־`command` ול־`update.command`, דדופ 10 דקות בזיכרון, `unknown` סופי בניתוק אחרי שליחה, ביטול פקודות במודאל מקומי. `command` ו־`update.command` נושאים `role` ו־`grantId` ברמה העליונה שנגזרו מההרשאה המאומתת בלבד (לא ב־`params`); `expiresAt` הוא UTC wall clock (`acceptedAt`+2/5/10 שנ׳) והבדיקה הפנימית monotonic. `openApp` מוגבל לקטלוג החי הגלוי בלבד (`GET /v1/devices/{id}/apps`; unknown/ריק/לא בו ⇒ `409 conflict`, אין fallback לפרופיל); `openLink` מעביר רק ללקוח המורשה עם `approvalMode` (`none` לבעלים, `tv_physical_per_item` לאורח), לא נשמר ב־SQLite, לא נרשם ביומן ולא מופיע בהודעת שגיאה.
- **קטלוג יישומים**: `GET /v1/devices/{id}/apps` Same-Origin עם cookie; owner/family (עם `apps.list_visible`) מורשים, אורח 403, חדר זר 404; `availability:"unknown"`+`catalog:null` מול `availability:"available"`+`visibleApps:[]`; no-store; ללא שינוי פרופיל או שמירה.
- **הרשאות**: `room_owner`, `family_remote`, `guest_share` לפי `constants.json`. יישום `guest_share` יוצר grant יחיד עם `remainingItems=1`, מכריח אישור פיזי לכל פריט, ומבטל את ה־grant והסשן אחרי פריט מוצלח. חדר זר או לא קיים מחזיר `404` גנרי זהה.
- **פרופיל 2.1**: ETag חזק `"masach-profile-v1:<revision>:owner|family"`, `GET` משאיר בעלים מלא ומשפחתי תצוגת `visibleApps` בלבד, `PUT` לבעלים עם `If-Match` בודד וחזק; חסר `428`, שגוי/חלש/כוכב `400`, אי־התאמה `412` עם `expectedEtag`, `currentEtag`, `currentRevision`, `conflictSide`, `conflictPaths`; טלוויזיה לא מחוברת `503`; נעילה מקומית `409 profile_locked`. שמירה אינה מחזירה 200 ואינה משנה SQLite לפני שליחת `profile.commit` ממתין וקבלת `profile.result` עם `status:"applied"`, `revision`/`etag` הבאים; timeout/ניתוק/ack שגוי/דחייה מחזירים 503/409 בלי mutation מיידי. לפני שליחה נשמרות ב-SQLite שורה אחת חסומה למכשיר (`pending_profile_commits`, TTL 10 דקות, עד 64, בלי סודות) עם הפעולה/מכשיר/חדר/grant/`expectedRevision`/תוכן מדויק; אחרי reconnect מאומת ה-hub ממתין ל-`state`, לא מסיק הצלחה מ-`profileRevision`, ומשחזר רק replay של אותה פעולה בדיוק עם אותו `requestId`/תוכן כשה-TV מקדים, רק אם התקבל `profile.result` מפורש עם `duplicate:true` ו-`revision`/`etag` תואמים; `duplicate:false`, mismatch, עריכה מקומית חדשה, דחייה, פגיעה או ביטול grant/מכשיר נכשלים סגור בלי דריסה. `POST /profile/copy-preview` ו-`POST /profile/copy` מוסיפים העתקה owner-only בין שני חדרים מורשים עם preview מפורש, חבילות משותפות בלבד, שמירת ייחודיים ליעד בסוף, preview חסרי יישומים, `confirmed:true`+`acknowledgedMissingPackageIds` מדויקים, ETag מקור/יעד ו-`conflictSide`; family/guest 403 וחדר זר 404; לפי SPEC P4 שדות אישיים (`roomName`, `nickname`, `wallpaperId`) אינם מועברים כברירת מחדל ומועברים רק בבחירה מפורשת, ומפתחות/בייטי תמונות פרטיות נדחים תמיד. פירוט ב-[contracts/PROFILE-2.1.md](../contracts/PROFILE-2.1.md).
- **שליטה מקומית 2.1**: `field.type` לבעלים בלבד (`remote.control`), capability-gated (`localFieldTyping`+`supportedActions`), רק לשדה `nickname` פעיל ב־`state.localField` כשהבית בחזית; פעולה שלמה שמחליפה טקסט (עד 32 תווים ללא תווי בקרה) ללא הזרקת מקשים/קלט גלובלי; blur/שינוי פוקוס/מודאל/ניתוק/ביטול grant/logout מבטלים מיד (`field_blurred`) ומנקים טקסט מהזיכרון. `POST /v1/devices/{id}/screenshots` לבעלים בלבד עם `homeScreenshot` capability (TV 2.0/ללא ⇒ `409 not_supported`), `202 pending_approval`, WSS `screenshot.request` לאישור פיזי חדש לכל צילום; `screenshot.result` לדחייה, ו־mTLS `POST /v1/tv/screenshots/{requestId}` להעלאת PNG יחיד של חלון Home עם שדות אישור פיזי; ה־hub מאמת PNG/SHA/גודל/ממד/חיבור, שומר בזיכרון בלבד (עד 4 MiB, TTL מסירה 15 שנ׳), `GET .../screenshots/{requestId}` סטטוס ללא בייטים ו־`GET .../content` מסירה חד־פעמית לסשן המבקש בלבד ומוחק מיד; ניתוק/ביטול/logout/פג תוקף/מעבר חזית מנקים, בלי SQLite/דיסק/לוג/audit/מטמון. family/guest 403 וחדר זר/סשן אחר 404. פירוט ב-[contracts/LOCAL-2.1.md](../contracts/LOCAL-2.1.md).
- **עדכונים**: `GET` ו־`POST updates/commands` לבעלים בלבד; פעולות `check`, `setMode`, `requestDownload`; אין `install` מרחוק (`400`); `update.state` נשמר רק אם הוא תקין סמנטית (`verified` רק עם דיווח קוד חדש תואם); ניתוק משאיר `stale=true` ולא מציג סטטוס מאומת כעדכני. פקודות עדכון חולקות תור ודדופ עם פקודות רגילות.
- **יומן**: טבלת `audit` עם `occurred_at`, `action_id`, `action_type`, `result` בלבד, ניקוי אחרי 7 ימים. אין לוג בקשות או לוגים עם קישורים, קודים, אסימונים, שמות אפליקציות או כינויים.

### פריסת קבצים סטטיים ציבוריים של `remote/`

ההגשה Same-Origin תחת HTTPS בלבד מתוך `remote_dir`, לפי רשימת היתר סגורה (default deny). `GET` ו־`HEAD` בלבד מותרים לנתיבים ציבוריים; מתודה אחרת מחזירה `405 JSON` (`method_not_allowed`). נתיב שאינו תואם למפה שלהלן מחזיר `404 JSON` (`not_found`).

| נתיב HTTP | קובץ ב־`remote_dir` | הערות |
|---|---|---|
| `/` או `/index.html` | `index.html` | אפליקציית השלט |
| `/pair`, `/pair/` או `/pair.html` | `pair.html` אם הוא קובץ רגיל וזמין, אחרת `index.html` | `/pair` עם query נדחה ב־`400 invalid_request`; הקוד מזהה גם rewrite ל־`index.html` |
| `/manifest.webmanifest` | `manifest.webmanifest` | `application/manifest+json` |
| `/assets/<name>.js` או `/assets/<name>.css` | `assets/<name>.js` או `assets/<name>.css` | קבצים ישירים בתיקיית `assets/` בלבד |
| `/assets/fonts/<name>.ttf` | `assets/fonts/<name>.ttf` | גופני Noto Sans Hebrew |
| `/assets/icons/<name>.png` | `assets/icons/<name>.png` | אייקוני מסך הבית |
| `/assets/licenses/<name>.txt` | `assets/licenses/<name>.txt` | קובצי רישיון והודעות גופנים |

החוקים שחלים על כל בקשה סטטית:

- רשימת ההיתר סגורה. תתי־תיקיות אחרות תחת `assets/` (למשל `tests/`, `fixtures/`, `docs/`, `src/`), סיומות אחרות (`.mjs`, `.json`, `.kt`, `.md`, `.map` וכו׳) וכל קובץ בשורש שאינו `index.html`, `pair.html` או `manifest.webmanifest` אינם נגישים. זה חוסם בין השאר `README.md`, `package.json`, `remote/links/**` (כולל Kotlin ו־docs), `remote/tests/**`, קוד מקור, fixtures ותיעוד.
- נדחים ב־`404` נתיבי traversal או קידוד אחוזים שמנסים לצאת מהתיקייה, מפריד `\`, תו null, כל רכיב מוסתר שמתחיל בנקודה (קובץ או תיקייה) וכל symlink. הבדיקה נעשית עם `lstat` על כל רכיב נתיב, כך שגם symlink לקובץ ציבורי בתוך העץ, symlink החוצה או תיקייה מקושרת נדחים. מותר רק קובץ רגיל (regular file) שאינו symlink.
- קובץ חסר, תיקייה או נתיב לא חוקי מחזירים `404`; גם `/assets` ו־`/assets/` עצמם אינם מוגשים.
- כל תגובה סטטית מקבלת `Cache-Control: no-store`, CSP עם `frame-ancestors 'none'`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, `X-Frame-Options: DENY`, `Permissions-Policy` ו־HSTS, ואין בה CORS. הגנות `/v1/*`, HTTPS, Host/Origin/CSRF והפרדת הקונסולה מהרשת נשארות ללא שינוי.

## הרצה מקומית

### תלויות

הבדיקות רצו עם התלויות המותקנות המקומיות (Python 3.13, aiohttp 3.14.1, cryptography 48.0.0, jsonschema 4.26.0). להתקנה נקייה בסביבה מבודדת:

```sh
python3 -m venv .venv-hub
. .venv-hub/bin/activate
python3 -m pip install -r hub/requirements.txt
```

אין להתקין את החבילות גלובלית ואין להוריד קובצי מפתח או תעודות אמיתיות למאגר.

### קובץ הגדרות

דוגמה ל־`hub/config.json` (הערכים לדוגמה; יש להחליף בכתובת בית ובתעודה אמיתיות שהופקו על ידי הבעלים):

```json
{
  "public_origin": "https://hub.example.com",
  "bind_hosts": ["192.168.1.20", "fd00::20"],
  "bind_port": 443,
  "data_dir": "/var/lib/masach-hub",
  "remote_dir": "../remote",
  "tls_cert": "/etc/masach-hub/server-fullchain.pem",
  "tls_key": "/etc/masach-hub/server-key.pem",
  "client_ca_cert": "/etc/masach-hub/client-ca-cert.pem",
  "client_ca_key": "/etc/masach-hub/client-ca-key.pem",
  "console_socket": "/run/masach-hub/console.sock",
  "console_token_file": "/run/masach-hub/console.token"
}
```

כללים מחייבים:

- `public_origin` חייב להיות `https://` עם host; אין path/query/fragment/userinfo. ה־`Host` בכל בקשה נבדק מול ה־netloc שלו, ובכל שינוי דפדפן גם `Origin` נבדק מולו במדויק.
- `bind_hosts` חייב לרשום כתובות מפורשות (IPv4/IPv6 של הרשת הביתית). כתובות wildcard כמו `0.0.0.0`, `::` או `*` נדחות. המימוש לא פותח פורט ציבורי ולא משנה חומת אש או NAT.
- `tls_cert` ו־`tls_key` חייבים להתקיים; השרת מסרב לעלות בלעדיהם. אין עקיפת אימות תעודה ואין HTTP.
- `client_ca_cert` ו־`client_ca_key` אופציונליים; אם שניהם חסרים נוצר CA מקומי בתיקיית הנתונים (הרשאת 0600 למפתח). לפריסה אמיתית יש לספק CA מנוהל ולגבות אותו.
- `remote_dir` מצביע על תיקיית `remote/`; השרת מגיש ממנה רק את הקבצים שנמצאים בפריסה הציבורית שלמעלה. אם `index.html` חסר, `/` מחזיר `404` סגור. המימוש אינו מייצר ממשק משתמש.
- `console_socket` הוא Unix domain socket בלבד; `console_token_file` נוצר אוטומטית בהרשאת 0600 ואינו מודפס ללוגים.

הרצה:

```sh
python3 -m hub serve --config hub/config.json
```

הקונסולה המקומית (מהמכונה שמריצה את השרת):

```sh
python3 -m hub console --config hub/config.json invitation --room-name "סלון"
python3 -m hub console --config hub/config.json pending
python3 -m hub console --config hub/config.json decision --claim-id <claimId> --verification-number <6 ספרות> --decision approve
python3 -m hub console --config hub/config.json revoke-device --device-id <deviceId>
python3 -m hub console --config hub/config.json revoke-grant --device-id <deviceId> --grant-id <grantId>
```

כלי בדיקה בלבד (ל־loopback זמני, לא לפריסה):

```sh
python3 -m hub gen-test-certs --dir /tmp/masach-dev-pki --hostname localhost --ip 127.0.0.1
```

`gen-test-certs` מסרב לדרוס קיימים; אין להעלות את הקבצים האלה למאגר.

### בדיקות

```sh
python3 -m unittest discover -s hub/tests -t . -v
python3 contracts/validate.py
```

הבדיקות משתמשות ב־TLS זמני על `127.0.0.1` בפורט אקראי, ב־Unix socket בתיקיית `tempfile`, בשני חדרים סינתטיים, במפתחות EC שנוצרים בזיכרון ובכתובת `localhost` בלבד. אין לוגים של סודות, אין שירות מתמשך ואין מאזין LAN.

הכיסוי כולל בין השאר: אכיפת Host/Origin/CSRF, עוגייה מדויקת, פקיעת סשן idle/absolute, קוד צימוד שפג, ניסיונות מצטברים, אישור קונסולה ואישור טלוויזיה כפולים במקביל, מסירה חד־פעמית, replay של poll, JWK פרטי, חסימת נתיבי קונסולה מהרשת, חסימת העברות 2.2, בידוד שני חדרים בכל הנתיבים וב־mTLS, מטריצת תפקידים, ביטול grant אידמפוטנטי, ביטול מכשיר עם `revoked` וסגירה `4403`, חידוש תעודה כבול־מכשיר/תעודה, דחיית תעודה ישנה מחיבורים רגילים, התאוששות בחלון החסד ופקיעתו, סדר ואידמפוטנטיות פקודות, תפוגת פקודות בתור ובטיסה, `unknown` בניתוק, heartbeat timeout `4408`, אימות אמת מצב, ETag/412/428/503/409, עדכונים ללא התקנה מרחוק, קישור לא נשמר ולא נרשם, ויומן מצומצם.

## פערים והחלטות שנותרו

1. **מסלול אמון T2:** בחירת דומיין בבעלות הבעלים, DNS מקומי, תעודה ציבורית/DNS-01 או CA פרטי מאושר, הפרדת VLAN/חומת אש IPv4+IPv6 ונוהל חידוש/גיבוי תעודות לא הוכרעו. השרת צורך תעודה קיימת ואינו מחדש אותה בעצמו.
2. **ממשק `remote/`:** שכבת הלקוח נמצאת תחת `remote/` (בבעלות סוכן אחר). השרת מגיש רק את הפריסה הציבורית המתועדת שלמעלה, ולכן קבצי פיתוח, בדיקות, תיעוד, `remote/links/**` ו־symlinks אינם נחשפים. בדיקות Safari/מכשיר אמיתי ותחזוקת הלקוח עצמו אינן חלק מ־`hub/**`; יש לוודא שה־UI אינו משתמש ב־`localStorage` לאסימונים ואינו טוען סקריפטים חיצוניים.
3. **אפליקציית הטלוויזיה:** צד הטלוויזיה (Android Keystore, יצירת JWK, צימוד, mTLS WSS יוצא, heartbeat, ביצוע פקודות עם sequence ודדופ, עצירת תור במודאל, ניתוב קישורים, בדיקת M6 של DNS/הפניות/טווח, נגן מובנה, דיווח update.state) אינו חלק מ־`hub/**`. השרת בודק מדיניות קישור ואינו מוריד תוכן או בודק DNS/הפניות; אכיפת M6 בצד המקלט ו־QA04/05/06/11/13/14 על מכשירים אמיתיים נותרו פתוחות.
4. **בדיקת פרופיל אטומית בטלוויזיה — החוזה נסגר, המימוש ב-Android טרם:** החוזה כולל כעת `profile.commit` (hub→TV) ו-`profile.result` (TV→hub) עם `expectedRevision`/`expectedEtag`, תוקף 5 שניות, קודי דחייה ומיפוי ל-HTTP; ה-hub מחייב ack אמיתי לפני שמירה/200. צד ה-Android טרם מיישם את המטפל האטומי ואת דיווח ה-`state.profileRevision` העוקב; עד אז `PUT`/copy מול טלוויזיה 2.0 נכשלים סגור ב-503/409 בלי שקר הצלחה. ראו [contracts/PROFILE-2.1.md](../contracts/PROFILE-2.1.md).
5. **סתירת סכימה ב־412 ראשון:** `ProfileConflictErrorResponse.details.currentRevision` מוגדר `minimum: 1`, אך גרסה ראשונית היא 0. השרת מחזיר את האמת (`currentRevision: 0`) גם אם דוגמה כזו אינה עוברת את סכימת השגיאה; יש לתקן את החוזה או להחליט על מוסכמה.
6. **מקור רשימת אפליקציות ותוויות — נסגר בחוזה ובשרת:** `app.catalog` (WSS TV→hub, `catalog.schema.json`) מספק היטל זמני של יישומים גלויים ניתנים להפעלה עם תוויות טקסט, ו־`GET /v1/devices/{id}/apps` חושף אותו ל־owner/family (unknown מול ריק). `openApp` מסתמך רק על הקטלוג החי; הפרופיל נשאר לצורכי עריכה/תאימות ואינו משמש כתחליף. הפער שנותר: חיבור Android TV שמיישם את הדיווח, הסינון והמעטפת `role`/`grantId` (לא נכתב קוד Android במשימה זו; ראו דרישות החיבור ב־`contracts/README.md`).
7. **קטלוג קונסולה ואיפוס שרת:** `reset` לשרת (מחיקת צימודים, מפתחות ומדיה וסיבוב מפתחות בחשד לפגיעה) אינו נחשף כ־API או כפקודת CLI ייעודית; בפועל עוצרים את השרת ומוחקים את תיקיית הנתונים/מפתחות ה־CA. אין ב־2.0 מדיה זמנית למחוק. אין גם endpoint לביטול יזום של pairing session פתוח; קוד פג או נדחה לפי החוזה.
8. **הגבלת קצב:** ההגבלות בזיכרון התהליך (חלונות של 60 שנ׳ כברירת מחדל) ומתאפסות בהפעלה מחדש; אין rate limit מבוזר או לפי IP/פרוקסי. יש להסתמך על רשת ביתית מוגנת, חומת אש ו־T2, ולהרחיב אם נדרש.
9. **אחסון וזיכרון:** פקודות ותוצאות פקודות חיות בזיכרון התהליך לפי v1; הפעלה מחדש מאבדת סטטוסי פקודות ודדופ של 10 דקות (סשנים, הרשאות, פרופיל, צימודים, מכשירים ועדכונים נשמרים ב־SQLite). יש להחליט אם נדרשת עמידות פקודות/דדופ מעבר לכך.
10. **תעודות וביטול:** ביטול מכשיר וחידוש מתבצעים בשכבת האפליקציה לפי טביעת התעודה (לאחר אימות שרשרת TLS), ללא CRL/OCSP. תעודה שנשללה עדיין יכולה להשלים TLS אם היא חתומה ב־CA, ואז נדחית לפני הפעולה או נסגרת ב־`4403`; חיבור WSS פעיל של מכשיר שחודש לו תעודה ממשיך עד להתנתקות/החלפה. מדיניות תוקף תעודה (ברירת מחדל 24 שעות), חלון חידוש זהיר ותוקף חלון ההתאוששות (ברירת מחדל 300 שנ׳) דורשים הכרעה תפעולית.
11. **העברות 2.2 וסטרימינג:** אינן מיושמות בכוונה; כל נתיביהן `404`. ביטול הרשאה מסיים סשן, מבטל פקודות ממתינות של ה־grant ומונע פקודות חדשות, אך אין כאן שידור חי או עצירת נגן מרוחקת מעבר לפקודת `stopPlayback` שנשלחת לטלוויזיה.
12. **דרישת Origin בצד דפדפן:** נתיבי צימוד דפדפן (`browser_claim`, claim/status מסוג browser) דורשים כותרת `Origin` מדויקת גם אם היא אינה מפורטת כפרמטר ב־OpenAPI לאותם נתיבים; לקוח דפדפן טבעי שולח אותה ב־POST. יש לתעד זאת מול צד ה־UI/טלוויזיה.
13. **בדיקות מכשיר:** כל הבדיקות כאן מקומיות וסינתטיות; אין בדיקה על Safari/iOS, על שני דגמי Android TV, על NUC אמיתי או על רשת ביתית. שערי T1/T2/QA במפרט עדיין דורשים אימות בפועל.

## מצב עבודה

העבודה בוצעה רק תחת `hub/**`; השינויים הקיימים במאגר (כולל `app/`, `docs/agent/`, `remote/`) לא נגעו. לא בוצע commit, פרסום, פריסה, פתיחת פורט LAN, פנייה ל־DNS או שימוש במפתחות אמיתיים.
