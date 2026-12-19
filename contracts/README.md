# חוזי תקשורת v1 — מסך 2.0

חבילת חוזים בלבד (ללא מימוש השרת, הטלוויזיה או הממשק, ללא שירות רשת, מכשיר או פריסה). כל הדוגמאות סינתטיות: אין סודות, מפתחות פרטיים, תעודות אמיתיות או מזהים אישיים. הדומיין `*.example.com` והמזהים `*_synthetic_*` הם דummies בלבד. וקטורי הפרוטוקול ב־`v1/fixtures/protocol-cases.json` מכילים מפתחות ציבוריים וחתימות קבועות בלבד; מקרה השלילה של JWK פרטי משתמש במחרוזת סימון שאינה מפתח (`synthetic-private-field-forbidden-not-a-key`).

## מפת כניסות לאינטגרציה

| קובץ | תפקיד |
|---|---|
| `v1/openapi.json` | OpenAPI 3.1.0 לכל נתיבי HTTP/WSS, אבטחה, קודי שגיאה והערות 2.0/2.2 |
| `v1/schemas/*.schema.json` | JSON Schema 2020-12: `common`, `pairing`, `session`, `grant`, `device`, `command`, `link`, `profile`, `catalog`, `update`, `transfer`, `audit`, `error`, `ws-client`, `ws-server` |
| `v1/policies/constants.json` | קבועים מחייבים: זמנים, מכסות, סשן, צימוד, חידוש תעודה, מדיניות קישורים, מטריצת תפקידים, קטלוג יישומים חיים |
| `v1/examples/valid/*.json` | דוגמאות חוזה תקינות סינתטיות (כולל תשובת התנתקות וקטלוג חי) |
| `v1/examples/invalid/*.json` | 59 דוגמאות שליליות (סכמה/סמנטיקה/אבטחה) |
| `v1/fixtures/manifest.json` | מיפוי כל דוגמה לסכמה ולציפייה |
| `v1/fixtures/policy-cases.json` | בדיקות מדיניות קישורים, Cookie, ETag, זמני חידוש ומגבלות |
| `v1/fixtures/protocol-cases.json` | וקטורי פרוטוקול דטרמיניסטיים לצימוד ולחידוש: בתים מדויקים, מפתחות ציבוריים סינתטיים, חתימות קבועות ומקרי חיוב/שלילה |
| `RENEWAL.md` | הכרעת חידוש תעודה (purpose, transcript, mTLS binding, replay, rotation/recovery) ודלתות מימוש לשרת ולטלוויזיה |
| `PROFILE-2.1.md` | חוזה 2.1 לעריכת/סידור פרופיל בעלים, העתקה בין חדרים מורשים, preview חסרי יישומים, אישור מפורש, `profile.commit`/`profile.result` האטומיים בטלוויזיה, ETag/If-Match, מיפוי שגיאות ותאימות 2.0 |
| `TRANSFERS-2.2.md` | חוזה 2.2 להעברת JPEG/PNG ו־MP4/H.264/AAC מאומת: נתיבי phone/TV mTLS, חלקים מסודרים, אימות worker מלא על FD מחוץ ל־event loop עם concurrency מוגבל, `capabilities.transfers.video=true` במפורש, טווח יחיד 200/206/416 כולל moov-at-end ללא buffering, receipt/cleanup ב־stop/disconnect/expiry/revoke, `transfer.ready`, אישור אורח פיזי, מגבלות throughput/זמן ו־QA09; HEIC/MOV/HEVC/HDR נכשלים סגור |
| `LOCAL-2.1.md` | חוזה 2.1 להקלדה מקומית בשדה Home (`field.type` על שדה `nickname` פעיל בלבד, ללא הזרקת מקשים) ולצילום Home נייח באישור פיזי חדש לכל צילום, העברה חד־פעמית בזיכרון בלבד לסשן המבקש, ללא עותק/לוג/מטמון, כולל חוזה Android מדויק ו־fixtures |
| `tests/test_protocol_contract.py` | בדיקות ממוקדות אופליין ל־JSON schemas, OpenAPI, בתי transcript ו־recovery |
| `validate.py` | בדיקה מקומית אופליין: `python3 contracts/validate.py` ובדיקות ממוקדות `python3 -m unittest discover -s contracts/tests -v` |

שינוי בגרסה השבירה דורש major חדש (v2). ב־v1 אין לשנות משמעות של שדה קיים; שדה אופציה חדש חייב להתעלם בלקוחות ישנים, פעולה לא מוכרת נדחית, וכל חוזה סגור (actions/roles/permissions) נדחה. כל ה־JSON בקידוד UTF-8.

## T1/T2/T4 — תחבורה, סשן ואבטחה

- HTTPS/WSS בלבד מול שם בבעלות הבעלים עם תעודה תקפה; אין HTTP, אין עקיפת אזהרת תעודה, אין CORS פתוח, אין סקריפטים מצד שלישי ואין מטמון לתוכן פרטי (`Cache-Control: no-store`). השרת מאזין ברשת הבית בלבד (IPv4+IPv6) ומחייב זהות; IP לבדו אינו אימות.
- חריג פרטי לבעלים בלבד עם `owner_session_days=-1` משתמש בעוגייה מתמשכת עם Expires שמתחדש בפתיחת השלט. תאריך סוף שנת 9999 בשדות התפוגה מציין חיבור ללא תפוגה אוטומטית. ברירת המחדל מפורטת להלן.
- עוגיית דפדפן: `__Host-masach_session=<אקראי>` עם `Secure; HttpOnly; SameSite=Strict; Path=/`, בלי `Domain`, `Max-Age` או `Expires` (חריג יחיד: ניקוי מפורש `Max-Age=0` ב־`DELETE /v1/session`). פקיעה שרתית אחרי 30 דקות חוסר פעילות או 12 שעות מוחלטות. אין טוקן קבוע ב־localStorage; אין refresh token. חידוש = הזדהות מקומית מחדש מול הטלוויזיה (זרימת צימוד דפדפן חדשה המסתיימת באישור פיזי וב־Cookie חדש).
- כל בקשת דפדפן בודקת `Host` מדויק. כל שינוי (POST/PUT/DELETE) דורש `Origin` מדויק וכותר `X-Masach-CSRF` תואם־סשן (מתקבל מ־`GET /v1/session`, נשמר בזיכרון בלבד). הפרה: 403 (`host_not_allowed`, `origin_not_allowed`, `csrf_invalid`).
- התנתקות מפורשת: `DELETE /v1/session` עם `Host`, `Origin`, `X-Masach-CSRF` ועוגיית הסשן. השרת מוחק רק את הסשן הנוכחי (כולל כל חיבורי ה־grantים של הסשן ויכולות קבלת הקישור שלו), אינו מבטל grantים/מכשירים/סשנים אחרים, ומחזיר `200 SessionLogoutResponse` עם `Set-Cookie: __Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0`. עוגייה ישנה נדחית ב־401; `Max-Age=0` מותר רק כפקודת ניקוי בהתנתקות.
- סשן דפדפן יכול להחזיק כמה grantים לחדרים שונים (grant פעיל אחד לכל חדר/מכשיר), כל אחד עם התפקיד וה־`grantId` שלו. צימוד חדר נוסף בדפדפן קיים מותר רק כאשר בקשת ה־claim נוצרה עם עוגיית סשן תקפה (authenticated continuity); במסירה נדרשת אותה עוגיית סשן פעילה, ה־grant מתווסף לאותו סשן, ה־session token וה־CSRF מסובבים, והעוגייה הישנה נדחית מיד. עוגייה חסרה/שגויה/שונה או claim לא־מאומת אינם ממזגים grantים לסשן קיים (fail closed; claim לא־מאומת יוצר סשן נפרד). ביטול grant אחד מסיים רק את החדר שלו ומשמר grantים אחרים באותו סשן.
- יומן מקומי מצומצם: `AuditRecord` מכיל רק `occurredAt`, `actionId` אקראי, `actionType`, `result`, ונשמר 7 ימים. אין לרשום מפתחות, קודים, טוקנים, קישורים, טקסטים, שמות אפליקציות, כינויים, תמונות או תוכן. הודעת שגיאה לעולם אינה מכילה קישור או קוד. איפוס שרת מוחק צימודים ומדיה; חשד לפגיעה מחייב החלפת מפתחות וצימוד מחדש.

## T3 — צימוד מדויק ואישור פיזי

### צימוד טלוויזיה (אישור בקונסולה המקומית)

1. בקונסולה המקומית בלבד (לא על מאזין רשת): `POST /v1/console/invitations {protocolVersion:"1.0", roomName}`. מתקבל קוד 8 ספרות אקראי בתוקף 120 שניות, עד 5 ניסיונות מצטברים, עם הגבלת קצב ליצירה ולניסיונות.
2. הטלוויזיה מייצרת זוג מפתחות EC P-256 ב־Android Keystore (המפתח הפרטי לא יוצא מהמכשיר). `POST /v1/pairings/challenges {purpose:"tv_claim"}` **לצימוד בלבד** מחזיר `challengeId` ו־`nonce` חד־פעמי בן 32 בייט (43 תווי base64url, בתוקף 120 שנ׳). אחר כך `POST /v1/pairings/claim` עם `kind:"tv"`, הקוד, `clientPublicKey` (JWK ציבורי בלבד; JWK עם `d` נדחה), ו־`proof` ES256.
3. חתימת ההוכחה היא על הטקסט הקנוני ב־UTF-8, שורה לכל שדה: `masach-pairing-claim-v1`, `challengeId`, `nonce`, `purpose`, `code`. החתימה היא raw `R||S` של 64 בייט בקידוד base64url ללא padding (86 תווים).
4. תשובה `202`: `pending_console_approval` בלבד, עם `verificationNumber` בן 6 ספרות ו־`pollSecret` (נשלח רק בגוף בקשה, לא ב־URL/לוג). המנהל משווה בקונסולה (`GET /v1/console/pairing-claims`) את מספר ההתאמה שמוצג בטלוויזיה ומאשר ב־`POST /v1/console/pairing-claims/{claimId}/decision` עם אותו `verificationNumber`.
5. אישור צורך את ההזמנה אטומית פעם אחת; שני ניסיונות מקבילים מייצרים לכל היותר אישור אחד. `POST /v1/pairings/claims/{claimId}/status {pollSecret}` מחזיר פעם אחת `enrollment`: `deviceId` אקראי חדש, `roomId`, שרשרת תעודות לקוח, טביעת SHA-256, `notBefore`/`notAfter`. התעודה קשורה למפתח ה־Keystore. תשובה חוזרת = `consumed`.
6. חידוש תעודה לפני פקיעה נפרד לגמרי מצימוד: `POST /v1/tv/certificates/renewal-challenges` בערוץ mTLS בלבד עם `purpose:"tv_renewal"` מחזיר אתגר חד־פעמי (32 בתים, 120 שנ׳) הקשור למכשיר/חדר/טביעת התעודה המאומתת, ואז `POST /v1/tv/certificates/renew` באותו מבנה קיים עם מפתח ציבורי חדש והוכחת ES256 מעל `masach-tv-certificate-renewal-v1` (domain-separated, ללא `code`, כולל deviceId/roomId/טביעות התעודה והמפתח החדש). `tv_claim` וחתימת code ריק נדחים, כולל replay/expiry/binding. סיבוב התעודה והצריכה אטומיים עם rollback; תעודה ישנה מקובלת רק לשחזור במסלולי החידוש עד 300 שנ׳ או תום התעודה. פירוט מלא ודלתות מימוש: [RENEWAL.md](RENEWAL.md). איבוד מפתח = צימוד מחדש עם `deviceId` חדש. ניתוק מקומי בטלוויזיה מוחק מפתח ופרטי צימוד; אין חיבור חוזר עד צימוד חדש, ומסך הבית נשמר.

### צימוד טלפון/דפדפן (אישור פיזי בטלוויזיה)

1. הטלוויזיה (mTLS) `POST /v1/tv/pairing-sessions {requestedRole}`. החדר נקבע מתעודת הטלוויזיה בלבד. השרת מחזיר קוד 8 ספרות (120 שנ׳, 5 ניסיונות), `verificationNumber`, ו־`fixedUrl` קבוע `https://<host>/pair` ללא סוד, שאילתה או fragment. QR מכיל את הכתובת הקבועה; הקלדת אותה כתובת היא חלופה.
2. הדפדפן פותח את הכתובת הקבועה, מייצר מפתח EC P-256, מבקש challenge (`purpose:"browser_claim"`), ושולח `POST /v1/pairings/claim` עם הקוד וההוכחה (אותה שורת transcript עם `browser_claim`). תשובה `202`: `pending_physical_approval` + `verificationNumber` + `pollSecret`.
3. הטלוויזיה קוראת `GET /v1/tv/pairing-sessions/{pairingSessionId}` (או מקבלת `pairing.pending` ב־WSS). היא פותחת חלון אישור מקומי שמציג חדר, סוג גישה (`owner`/`family_remote`/`guest_share`) ומספר התאמה, עוצרת ומנקה את תור פקודות השליטה מהרשת. **רק לחיצה פיזית בשלט** (OK/Back) שולחת `POST /v1/tv/pairing-claims/{claimId}/decision` בערוץ mTLS נפרד עם `physicalRemoteConfirmed:true` ו־`approvalChannel:"physical_remote_local_modal"`. הדפדפן אינו יכול לקרוא לנתיב הזה, ואין להשתמש בנתיב פקודות רשת לאישור.
4. אישור יוצר grant לחדר/תפקיד וצורך את הקוד פעם אחת. רק אז תשובת ה־poll מחזירה grant + `Set-Cookie` לעוגיית הסשן. דחייה/פקיעה/צימוד כפול אינם מחזירים Cookie או grant. חדר נוסף מחייב אישור פיזי נפרד.
5. `guest_share`: grant יחיד עם `scope.kind="single_link_item"`, `remainingItems<=1`, `requiresTvApprovalPerItem=true`, הרשאת `link.share` בלבד. אין רשימת יישומים, אין גישה חוזרת; כל פריט דורש אישור קבלה פיזי בטלוויזיה.

הרשאות קבועות ב־`constants.json`:

| תפקיד | הרשאות |
|---|---|
| `room_owner` | שלט, פתיחת יישומים, שיתוף קישור, קריאה/כתיבה של פרופיל, ניהול grantים, קריאה/בקשה של עדכונים; `transfer.create` שמור ל־2.2 |
| `family_remote` | שלט ופתיחת יישומים זמינים בחדר אחד + רשימת יישומים גלויים בלבד; ללא קישור/פרופיל/עדכונים/ניהול |
| `guest_share` | `link.share` לפריט אחד עם אישור פיזי לכל פריט |

אישור פיזי נוסף נדרש גם להוספת טלפון, צילום (2.1), התקנת עדכון ושחזור. `GET /v1/devices` מחזיר רק חדרים מורשים; חדר זר/unknown מחזיר 404 גנרי זהה ואינו חושף קיום.

### ביטול הרשאה וניתוק

- `DELETE /v1/devices/{id}/grants/{grantId}` owner (דפדפן עם Origin+CSRF), טלוויזיה בעלת החדר (mTLS) או קונסולה מקומית. תשובה זהה לחלוטין גם בקריאה חוזרת (כולל `revokedAt`). הביטול מסיים סשנים ותזרימים, מוחק קבצים זמניים ועוצר פקודות חדשות מיד.
- ביטול מכשיר טלוויזיה בקונסולה (`POST /v1/console/devices/{deviceId}/revoke`) idempotent; נשלח `revoked` ב־WSS ונסגר חיבור בקוד 4403; התעודה אינה מתקבלת יותר, נדרש צימוד חדש עם `deviceId` חדש.

- קריאת סטטוס קישור אורח: `guest_share` פעיל רשאי לקרוא רק את ה־`openLink` שלו. לאחר שהטלוויזיה החילה אותו וה־grant החד־פעמי נצרך, הסשן/הבקרה אינם זמינים יותר, אך נשמרת יכולת קריאה מוגבלת (`session.guestReceipt`, ברירת מחדל 600 שנ׳ ומוגבלת גם לתום תוקף ה־grant והסשן המוחלט) שמחזירה רק את קבלת הסיום של אותו `openLink` — בלי URL, בלי שליטה נוספת ובלי גישה לבקשות/מכשירים אחרים. פקיעה או יציאה מוחקות את היכולת.

## C1–C3 — WSS יוצא, heartbeat, פקודות סגורות ומצבי אמת

- הטלוויזיה פותחת יוצא `wss://<host>/v1/tv` עם mTLS של תעודת הלקוח; אין מאזין נכנס בטלוויזיה. אימות TLS לשם המקורי; אין עקיפת תעודה.
- `hello` מכיל טווח פרוטוקול, `instanceId` אקראי לכל הפעלת תהליך, `deviceId`, גרסה, יכולות ו־`stateRevision` עולה. `hello.ack` מחזיר טווח, `negotiatedProtocol:"1.0"`, `connectionId`, זמנים ויכולות hub. אין חפיפה: `hello.reject` (`protocol_version_mismatch`), סגירה 4400, הפסקת תקשורת והנחיית שדרוג. `instanceId` ישן נדחה.
- heartbeat כל 15 שניות; לאחר 45 שניות ללא תשובה/פעילות מסמנים `unavailable` עם `lastSeen`. אין להסיק שינה. חיבור מחדש בהשהיה מעריכית עם אקראיות עד 60 שניות, בלי wake lock.
- פקודות HTTP (`POST /v1/devices/{id}/commands`) מקבלות `requestId` ייחודי, פעולה מרשימה סגורה, פרמטרים ותפוגה שהשרת קובע: 2 שניות ללחיצה, 10 שניות ל־`openLink` להתחלת טיפול. `202` = קליטה בלבד. אין חיבור חי ⇒ 503 מיידי.
- סדר: ל־hub מותר חלון פקודה אחד לא מסתיים לכל חיבור; `sequence` עולה מ־1 לכל `(connectionId, targetInstanceId)` ונשלח רק אחרי תוצאה סופית/ביטול/פקיעה של הקודמת. `command` ו־`update.command` חולקים אותו זרם סדר ודדופ; `command.cancel` נושא את ה־sequence של הפקודה שבוטלה. הטלוויזיה מבצעת רק `sequence = lastApplied+1`; עתידי/חסר נדחה בלי ביצוע. `command.cancel` מבטל פקודה שטרם החלה (`cancelled`).
- אידמפוטנטיות: `requestId` זהה עם אותו יעד/פעולה/פרמטרים בתוך 10 דקות מחזיר receipt מקורי (`duplicate:true`) ואינו מבצע שוב; אותו `requestId` עם מטען שונה ⇒ 409. הטלוויזיה זוכרת תוצאה 10 דקות ומשיבה `duplicate:true` בלי ביצוע חוזר.
- מצבי סטטוס: `pending`, `applied`, `rejected`, `expired`, `cancelled`, `unknown`. ניתוק אחרי ביצוע ולפני אישור ⇒ `unknown` סופי; הממשק מציג "לא התקבל אישור" וטוען מחדש `GET /v1/devices/{id}`, בלי ניסיון חוזר אוטומטי.
- פקודות סגורות: `nav.left/right/up/down`, `select`, `back`, `openApp` (חבילה מהקטלוג החי הגלוי בלבד, הבית בחזית), `openLink`, `stopPlayback` (נדרש ל־C2/QA11; אם אין בו תמיכה הוא לא ב־capabilities). אין shell, Intent חופשי, KeyDown פתוח או קלט לסיסמאות/בוררי הרשאות. כל `command` ו־`update.command` נושאים ברמה העליונה `role` ו־`grantId` שנגזרו בשרת מההרשאה המאומתת בלבד; לעולם לא ב־`params` ולא מהלקוח. התפוגה ב־`expiresAt` מחושבת מ־UTC wall clock (`issuedAt`/`acceptedAt` + 2/5/10 שנ׳), והאכיפה הפנימית משתמשת בשעון monotonic.
- אמת מצב ב־`state` (נשלח מיד בכל שינוי):
  - `foreground`: `home` רק כשמסך הבית באמת בחזית; `external_app`, `builtin_player`, `approval_modal`, `screen_off`, `unknown`.
  - `remote.status=active` ⇔ `acceptingCommands:true`, `foreground:home` או `foreground:external_app`, בלי חלון אישור. באפליקציה חיצונית רק בעל החדר יכול לנווט בחצים, באישור ובחזרה לאחר הפעלה מקומית של שירות הנגישות. `paused` ⇒ `acceptingCommands:false`, `reason:"home_not_foreground"` (מציגים "השליטה במסך הבית הושהתה"). `ended` ⇒ `control_ended`.
  - בכל חלון אישור מקומי (צימוד, שיתוף אורח, התקנת עדכון, צילום, שחזור, אישור אורח להעברה `transfer_guest`): `foreground:"approval_modal"`, `remote.status:"approval_modal"`, `acceptingCommands:false`, `localApproval.active:true`; הטלוויזיה מנקה את התור והשרת מבטל פקודות ממתינות. רק שלט פיזי מאשר. ביטול הרשאה ו־`stopPlayback` נשארים זמינים.
  - `playback.status:"playing"` מותר **רק** אחרי אירוע פריים ראשון מהנגן המובנה (`route:"built_in_player"`, `firstFrameAt` לא null). העברה ליישום/דפדפן ⇒ `handed_off_to_app`, `firstFrameAt:null`, ותווית "הועבר ליישום". `stopPlayback` מול נגן חיצוני נדחה `handoff_not_controllable`, לא מדווח כהצלחה.
  - שדה חסר נשאר `null`/`unavailable` עם `lastSeen`; אין המצאת מצב.

## M4–M6 — קישור ישיר, אימות צד מקלט והעברה לא־קבועה

- הרשאת `link.share` נפרדת משלט משפחתי. owner מצומד שולח פעם אחת ללא אישור נוסף כשהבית בחזית וזמין (`approvalMode:"none"`); אורח תמיד עם `approvalMode:"tv_physical_per_item"` ופתיחת חלון `guest_link` פיזי לכל פריט; משפחתי נדחה 403. השרת מעביר את הקישור בזיכרון ליעד המאושר בלבד, בלי שמירה, היסטוריה, יומן או משיכת תוכן; שגיאה לעולם אינה מחזירה את הקישור.
- אימות קלט לפני שליחה ולפני קבלה בטלוויזיה: HTTPS ציבורי בלבד, פורט 443 בלבד, עד 4096 תווים, ללא userinfo/תווי בקרה/רווח גולמי/אחוז־מקודדים של תווי בקרה/backslash; ללא `localhost`, `.local`, `.internal`, `.home.arpa` וכדומה; ללא IPv4/IPv6 פרטיות, loopback, link-local, multicast, reserved, CGNAT, IPv4-mapped או צורות IP מעורפלות; אין `intent/file/data/javascript`. הדגים והבדיקות ב־`policy-cases.json` (`6` תקינים, `46` שלילים).
- צד המקלט (M6): מאמת כל תשובות DNS ב־IPv4/IPv6, מקבע את החיבור לכתובת שאומתה עם TLS לשם המקורי, עד 3 הפניות עם אימות חוזר לכל יעד; אותה מדיניות ל־HLS (רשימות, מקטעים, מפתחות, כתוביות); אין העברת כותרות אימות למקור אחר; אם ספריית הנגן אינה מאפשרת אכיפה עוצרים את מסלול הנגן.
- ניתוב (M5): שירות מוכר (כולל כתובת קצרה תקינה) ⟵ אימות מזהה ופתיחה באפליקציית השירות אם מותקנת, אחרת דפדפן מאושר; קובץ/זרם נתמך (MP4/HLS, כולל כתובת חתומה ללא סיומת לפי Content-Type וחתימת קובץ) ⟵ נגן מובנה במסך מלא עם `playWhenReady` וקריאה בטווחים, בלי הורדת הקובץ כולו ל־RAM; אחרת דפדפן שנבחר מראש. כתובת לא מוכרת: HEAD מוגבל בזמן ואז עד 64 KiB GET Range, סה״כ עד 2 שניות לסיווג; בלי ראיה למדיה ⟵ דפדפן. שירות נתמך/כתובת חד־פעמית עם סוג ידוע אינם עוברים preflight כפול. מצב ידני `auto|player|browser`. אין הבטחה לניגון מכל HTML/תוכן מוגן/אתר חשבון; אין העברת עוגיות מהאייפון; הטלוויזיה זקוקה לאינטרנט שלה; דפדפן חיצוני אחראי להמשך הניווט (Home פיזי לחזרה) ואין להתחייב שהלאנצ׳ר מפקח עליו. אין תור פתיחה אחרי ניתוק.

## עדכונים 2.0 — בעלים בלבד, אישור התקנה בטלוויזיה בלבד

- `GET /v1/devices/{id}/updates` owner בלבד מחזיר `UpdateState` אחרון עם `availability`, `lastSeen`, `stale`; disconnected ⇒ stale/unverified, לעולם לא "מעודכן".
- `POST /v1/devices/{id}/updates/commands` owner בלבד עם פעולות סגורות: `check`, `setMode` (`manual|check_notify|check_auto_download`), `requestDownload`. אין פעולת `install` מרחוק; `installPolicy:"tv_physical_remote_only"` קבוע ב־schema ובמצב. `202`/`acknowledged` פירושם שהטלוויזיה קיבלה את הבקשה, לא שהעדכון הצליח.
- מצב העדכון נשלח ב־`update.state` וסטטוסים: `approval_available`, `awaiting_tv_approval`, `installing`, `installed_unverified`, `verified`, `failed`. `verification.status:"verified"` מותר רק אחרי דיווח קוד גרסה חדש מהטלוויזיה לאחר התקנה/הפעלה מחדש, ועם התאמה ל־`expectedVersionCode`; ניתוק משאיר `awaiting_report`/`installed_unverified`/stale, בלי הצלחה מדומה. בזמן חלון אישור מקומי פקודות עדכון נדחות (`approval_modal_active`) ואינן נכנסות לתור. הטלוויזיה מונעת הורדה כפולה (מצב אחד משותף לטלפון ולשלט) ומחזירה `update_busy`/`download_not_needed`. אין עדכון מערכת Android.

## קטלוג יישומים גלויים חיים (TV → hub → phone) — 2.0

- **מקור אמת זמני:** הטלוויזיה מדווחת ל־hub את היטל היישומים הניתנים להפעלה והגלויים כרגע דרך הודעת WSS יוצאת `app.catalog` (סכימה `catalog.schema.json#/$defs/AppCatalogMessage`), לפי הזיכרון של החיבור החי בלבד. אין שמירה ב־SQLite, אין שינוי פרופיל (`order`/`hidden`/`label` בפרופיל אינם משתנים), ואין שימוש בפרופיל כמקור חלופי ליישומים או לתוויות.
- **מטען מדויק וגבולות:** `{type:"app.catalog", protocolVersion:"1.0", deviceId, instanceId, catalogRevision, reportedAt, visibleApps:[{packageId,label}]}`. `catalogRevision` שלם עולה/לא־יורד לכל חיבור (0..2147483647); `reportedAt` חותם UTC; עד 512 יישומים; `packageId` לפי `PackageName`; `label` טקסט פשוט 1..128 תווים ללא תווי בקרה C0/DEL וללא רווחים בלבד; אין כפילויות `packageId`; אין מזהים מוסתרים; אין שדות סודיים. מסגרת WSS כולה ≤65536 בתים. `visibleApps: []` הוא קטלוג ריק ידוע, לא "לא ידוע".
- **שיוך ואימות:** ההודעה מתקבלת רק מחיבור mTLS חי של המכשיר הרשום, עם `deviceId`/`instanceId` התואמים ל־`hello` ול־`connectionId` הנוכחי ו־`roomId` מהתעודה. חיבור שהוחלף/נותק/פג heartbeat או מכשיר שבוטל אינו יכול לעדכן; הקטלוג נמחק מיד בניתוק, בהחלפה, בסגירה ובביטול ולא נשלף מחדש מישן. `catalogRevision` קטן מהנוכחי ⇒ `out_of_order`; כפילות/גודל/תווים/מזהה מוסתר ⇒ `invalid_message` לא־קטלני והקטלוג הקודם נשמר.
- **קריאה Same-Origin:** `GET /v1/devices/{id}/apps` עם העוגייה ומגבלות Host/Origin/CSRF הקיימות; `Cache-Control: no-store`. מותר ל־`room_owner` ולמשפחתי עם `apps.list_visible`; אורח נדחה `403`; חדר זר/לא קיים `404` גנרי; ללא סשן `401`. התשובה `AppCatalogResponse`: `{protocolVersion:"1.0", deviceId, availability:"available"|"unknown", catalog:{revision, reportedAt, visibleApps:[...]}|null}`. `availability:"unknown"` עם `catalog:null` = אין חיבור חי/טרם דווח/נותק; `availability:"available"` עם `visibleApps:[]` = חדר ריק ידוע. מזהים ב־`hidden` של הפרופיל מסוננים תמיד גם בקריאה.
- **openApp:** `POST /v1/devices/{id}/commands` עם `openApp` נבדק רק מול הקטלוג החי הגלוי של החיבור הנוכחי לאותו חדר. קטלוג לא ידוע, ריק, או חבילה שאינה בו (גם אם מופיעה ב־`profile.order` או ב־`profile.visibleApps` הישן) ⇒ `409 conflict`; אין נפילה לאחור לפרופיל ואין שינוי פרופיל. אחרי ניתוק/החלפה/ביטול לא נשמר קטלוג ישן.
- **דרישות חיבור Android TV (לא נכתב קוד Android במשימה זו):** הטלוויזיה חייבת (1) לבנות את ההיטל מאותו קטלוג יישומים ניתן־להפעלה שגלוי בבית אחרי סינון `hidden` ובחירת מצב/סדר, ללא עצמה/מפעיל מערכת/לא מותקן/לא ניתן־להפעלה; (2) לשלוח `app.catalog` מיד אחרי `hello.ack` כאשר `hubCapabilities.appCatalog === true`, ואחרי כל שינוי התקנה/הסרה/הפעלה/השבתה/תווית/הסתרה/מיון/סנכרון פרופיל; (3) להעלות `catalogRevision` בכל עדכון באותו חיבור, לאפס בבניית חיבור חדש, ולשלוח מחדש אחרי כל התחברות מחדש (אחרת `openApp` יידחה `conflict` עד לדיווח); (4) לקרא `label` מ־`loadLabel` טקסט פשוט מנוקה ומקוצר ל־128 תווים ללא תווי בקרה, לשמור על סדר התצוגה, ולעולם לא לכלול מזהים מוסתרים או את מסמך הפרופיל; (5) להתעלם משגיאת `unknown_type`/`appCatalog` חסר מול hub ישן בלי לנתק, ולטפל ב־`invalid_message`/`out_of_order` הלא־קטלניים בלי לרשום תוויות/שמות באגים; (6) להעביר ל־CommandGate את `role`/`grantId` שבעלי המעטפת של `command`/`update.command` בלבד, לא מ־`params`.
- **תרחישי בדיקה מחייבים:** שני חדרים עם קטלוגים שונים; בעלים/משפחתי/אורח; חבילה כפולה, תווית ריקה/בקרה/ארוכה, יותר מ־512, מסגרת ענקית; חיבור שהוחלף, heartbeat שפג, ניתוק וביטול הרשאה/מכשיר; `unknown` מול ריק; `openApp` על חבילה שנמצאת רק בפרופיל/מוסתרת/שהוסרה מהקטלוג; רינדור תוויות נמלט כטקסט (ללא HTML/סקריפט) ושמירת דגלי יציאה ועץ העבודה הקיים.

## פרופיל — ETag, If-Match ואישור אטומי 2.1

מימוש 2.1 המלא, כולל חוזה ה-WSS המדויק ל-Android (`profile.commit`/`profile.result`), כללי העתקה ו-preview, מיפוי שגיאות ודוגמאות, נמצא ב-[PROFILE-2.1.md](PROFILE-2.1.md). להלן עיקרי הנתיבים הקיימים:

- `GET /v1/devices/{id}/profile`: owner מקבל `ProfileDocument` מלא; `family_remote` מקבל `ProfileFamilyView` עם יישומים גלויים בלבד; אורח 403. ETag חזק: `"masach-profile-v1:<revision>:owner|family"`, `Cache-Control: no-store`. הפרופיל נשמר לצורכי עריכה/גיבוי/תאימות לאחור ואינו קטלוג חי; הלקוח קורא יישומים חיים מ־`GET /v1/devices/{id}/apps` בלבד.
- `PUT /v1/devices/{id}/profile`: owner בלבד, דורש `If-Match` עם ETag חזק בודד וזהה (ללא `*` או weak) + Origin+CSRF. חסר ⇒ 428; לא תואם ⇒ 412 עם `expectedEtag`, `currentEtag`, `currentRevision`, `conflictPaths` ו-`conflictSide` אופציונלי (לרענן ולחדש אישור). ה־hub בודק revision ושולח `profile.commit` לטלוויזיה שמאמתת מחדש אטומית ומחזירה `profile.result`; רק `applied` תקין נשמר ומוחזר כ-200. timeout/ניתוק/דחייה ⇒ 503/409 בלי שינוי SQLite; נעילה מקומית בסידור ⇒ 409 `profile_locked`; אין דריסה שקטה.
- `POST /v1/devices/{id}/profile/copy-preview` ו-`POST /v1/devices/{id}/profile/copy`: owner בלבד בשני החדרים (יעד עם `profile.read`+`profile.write`, מקור עם `profile.read`); family/guest 403; חדר זר 404 גנרי. Preview מחזיר `current`/`proposed`, `changedFields`, חבילות משותפות, `missingFromTargetPackageIds` (יישומים שלא יועתקו כי חסרים ביעד) ו-`preservedTargetOnlyPackageIds`; נדרשים `confirmed:true` ו-`acknowledgedMissingPackageIds` מדויקים ב-commit, בתוספת `If-Match` ליעד ו-`sourceEtag`. לפי SPEC P4 שדות אישיים `roomName`, `nickname` ו-`wallpaperId` אינם מועברים כברירת מחדל (`order`+`hidden`); הם מועברים רק בבחירה מפורשת, ומפתחות/בייטי תמונות פרטיות/סודות נדחים גם בבקשה מפורשת. אין העברת מפתחות, סשנים, grantים, היסטוריה, צימוד או נתוני שימוש, ואין התקנת יישומים.
- **התאוששות dropped-ack (פרופיל 2.1):** לפני שליחת `profile.commit` נשמר pending קבוע וחסום (`requestId`, מכשיר/חדר, פעולה, grant מקור, `expectedRevision`/`expectedEtag`, תוכן פרופיל מדויק וגיבוב, TTL 10 דקות, מקסימום 64 ושורה אחת למכשיר; בלי סודות). timeout/ניתוק אינם משנים פרופיל. אחרי reconnect מאומת ה-hub ממתין ל-`state`; `profileRevision == expected` בחיבור חדש מנקה pending בלי replay, ו-`>` מפעיל replay של אותה פעולה בדיוק עם אותו `requestId`/תוכן/`expectedRevision`. רק `profile.result` עם `status:"applied"`, `duplicate:true` ו-`revision`/`etag`/`requestId` תואמים מאשר שמירה אטומית; `state.profileRevision` לבדו, `duplicate:false`, עריכה מקומית חדשה, דחייה, פגיעה או ביטול grant/מכשיר נכשלים סגור בלי דריסה. פירוט ב-[PROFILE-2.1.md](PROFILE-2.1.md) §2.4–2.6.
- `ProfileWriteRequest` אינו כולל `revision` (If-Match הוא האמת); `hidden` חייב להיות תת־קבוצה של `order`; `order`/`hidden` ללא כפילויות; אין תווי בקרה בכינוי/שם חדר.

## שליטה מקומית 2.1 — הקלדה בשדה וצילום Home מאושר

החוזה המלא, חוזה ה־Android המדויק, ה־fixtures והמיפוי נמצאים ב-[LOCAL-2.1.md](LOCAL-2.1.md). עיקרי הנתיבים:

- **הקלדה מקומית (`field.type`)**: פעולה סגורה נוספת ב־`commands` לבעלים בלבד (`room_owner`+`remote.control`), capability-gated דרך `DeviceCapabilities.localFieldTyping` (`supported:true`, `fieldTokens:["nickname"]`, `maxTextLength<=32`) ו־`supportedActions` הכולל `field.type`; TV 2.0/ללא יכולת ⇒ `409 not_supported`. `DeviceState.localField` מכיל רק `{token:"nickname", focusId}` לא־סודי ורק כשהבית בחזית, remote active וללא מודאל. `FieldTypeParams` סגור `{fieldToken, focusId, text}` (פעולה שלמה שמחליפה טקסט, עד 32 תווים ללא תווי בקרה; אין KeyDown/מקשים גלובליים/IME/נגישות/סיסמאות). blur/שינוי פוקוס/מעבר חזית/מודאל/ניתוק/ביטול grant/logout מבטלים מיד פקודות ממתינות (`field_blurred`) ומנקים טקסט מהזיכרון; תוצאה `outcome:"field_typed"` ללא טקסט בסטטוס/לוג/audit.
- **צילום Home נייח**: `POST /v1/devices/{id}/screenshots` (בעלים בלבד, Origin+CSRF, capability `homeScreenshot.supported:true`; 2.0/ללא ⇒ `409 not_supported`) ⇒ `202 pending_approval` ⇒ WSS `screenshot.request` עם `approvalMode:"physical_remote_per_capture"`, `captureScope:"masach_home_window"`, `format:"png"`, תוקף 30 שנ׳. TV פותח חלון אישור פיזי חדש לכל צילום (`localApproval.kind:"screenshot"`, עצירת פקודות); Back ⇒ `screenshot.result rejected approval_rejected`; OK ⇒ צילום יחיד של חלון Home בלבד (ללא תוכן מוגן/אפליקציה חיצונית/MediaProjection/נגישות) והעלאת PNG יחידה ב־mTLS `POST /v1/tv/screenshots/{requestId}` עם `physicalRemoteConfirmed:true`, `approvalChannel:"physical_remote_local_modal"`, `foreground:"home"`, `captureScope:"masach_home_window"`, `protectedContentExcluded:true`, `externalAppExcluded:true`. ה־hub מאמת PNG (מבנה chunks מוגבל כולל CRC/IEND בלי פענוח פיקסלים), גודל/ממדים/SHA/בקשה חיה ומחזיק את הבייטים **בזיכרון בלבד** (עד 4 MiB, TTL מסירה 15 שנ׳); `GET .../screenshots/{requestId}` מחזיר סטטוס+מטא־נתונים ללא בייטים ו־`GET .../content` מוסר פעם אחת לסשן המבקש בלבד ואז מוחק את הבייטים. אין שמירה ב־SQLite/דיסק/לוג/audit/מטמון; ניתוק/החלפה/ביטול grant/logout/פקיעת סשן/מעבר לאפליקציה חיצונית או מודאל אחר/פג תוקף מנקים מיד. לפני `transfer.ready`/`transfer.approval_required` יוצאים ה־hub מבטל צילום ממתין/מוכן שטרם נמסר ומנקה focus של nickname (כולל `command.cancel` `field_blurred`) לפני פריים ההעברה; העלאת/מסירת צילום שבוטל נדחות. family/guest/חדר זר ⇒ 403/404; סשן אחר ⇒ 404.

## העברות — 2.2 JPEG/PNG ו־MP4 מאומת, כבוי ב־2.0

- כל נתיבי `/v1/devices/{id}/transfers`, `/v1/transfers/{id}`, `/complete`, `/content` מסומנים ב־`openapi.json` ב־`x-masach-enabled-in:"2.2"` ו־`x-masach-enabled-in-2.0:false`. **אסור לרשום/לחשוף אותם ב־2.0**. ב־2.2 המימוש בשרת הפיתוח תומך ב־JPEG/PNG מאומתים (עד 25 MiB ו־50 MP) וב־MP4/H.264/AAC מאומת (עד 500 MiB, 1080p30 SDR, זרם H.264 אחד ו־0/1 AAC), עם `capabilities.transfers.supported=true` ו־`images=true` לתמונות או `video=true` במפורש לוידאו; TV של תמונות בלבד נשאר כבוי לוידאו (`409 not_supported`). HEIC, MOV/HEVC/HDR/4K, DRM/מקטוע/מפוצל נדחים סגור (`415`/worker). פירוט מדויק של הנתיבים, `Range` יחיד 200/206/416 כולל `moov`-at-end/סטרימינג ללא buffering, אימות FD מלא מחוץ ל־event loop עם concurrency ברירת מחדל 1, receipt שנשמר על פני טווחים רבים, ניקוי ב־stop/disconnect/cancel/expiry/revoke, `transfer.ready`, אישור אורח פיזי ב־mTLS, מגבלות throughput/זמן ו־QA09 נמצא ב-[TRANSFERS-2.2.md](TRANSFERS-2.2.md).
- ה־schema והמגבלות: העלאה אחת לחדר ושתיים לבית, 2 GiB מכסה זמנית ושמירת 1 GiB פנוי, חלקים עד 4 MiB עם מיקום וגיבוב, המשך מאותו דפדפן/יעד, סיום מפורש ב־`complete`, אימות SHA-256 מלא ומבנה בתהליך מוגבל מחוץ ל־event loop (worker וידאו: 30s CPU/45s wall/1GiB/64 FDs/16MiB fsize/64MiB tmpfs/16MiB moov, concurrency ברירת מחדל 1), מחיקה לאחר 10 דקות נטישה/15 דקות חוסר שימוש/2 שעות מוחלט, בלי גיבוי לתיקיית הקליטה, קבלה קשורה ל־`targetDeviceId`, וקריאת תוכן רק ל־mTLS של הטלוויזיה היעד.

## מיפוי מקוצר ל־QA

| דרישה | חוזה/בדיקה |
|---|---|
| QA04 ניתוק NUC/אינטרנט/תעודה שגויה | חוזה משאיר את הבית עצמאי; טלוויזיה מחליפה ל־WSS/TLS מאומת בלבד, `unavailable`+`lastSeen`, חיבור חוזר מנוהל; אין HTTP/עקיפת תעודה |
| QA05 צימוד/אישור מרחוק/קוד פג/כפול/חדר אחר | `pairing.schema.json` + fixtures: 8 ספרות/120s/5 ניסיונות, `pairing_failed`/429, `pending` לפני אישור, אישור TV mTLS נפרד עם `physicalRemoteConfirmed`, consume אטומי, grant לחדר בלבד, 404 גנרי לזר |
| QA06 100 פקודות/החלפת יעד/כפילות/ניתוק | `command.schema.json` + `ws-server`: `requestId`, `sequence`, 2s/10s, dedupe 10 דקות, `unknown` סופי, cancel, no live ⇒ 503 |
| QA11 סיום שליטה בניגון | `DeviceState.remote/playback/localApproval`, `stopPlayback`, `revoked`, `grant` idempotent; אין דיווח סגירה מוצלחת מדומה |
| QA13 קישורים | `link.schema.json` + `policy-cases.json` (46 שלילים), `LinkDisposition`, `firstFrameAt` בלבד ל־playing, `handoff_not_controllable`, אין שמירת קישור/לוג |
| QA14 עדכונים 2.0 | `update.schema.json`: owner-only, שלושה מצבים, אין install מרחוק, `verified` רק אחרי דיווח קוד חדש, stale/unverified בניתוק, התנגשות `update_busy` |

## בחירות פתוחות (דורש הכרעת בעלים לפני מימוש/הפצה)

1. **T2 מסלול אמון:** שם דומיין בבעלות הבעלים + DNS ביתי + תעודה ציבורית DNS-01 מול CA פרטי (התקנת שורש/הסרה בשני המכשירים ובאייפון), והגדרת VLAN לאורחים/wirewall IPv6. עד הכרעה אין להפיץ 2.0. החוזה תומך בכל מקור HTTPS בבעלות הבעלים; הדוגמאות משתמשות רק ב־`hub.example.com`.
2. **תעודות TV:** פרוטוקול החידוש הוכרע ב־[RENEWAL.md](RENEWAL.md): purpose `tv_renewal`, אתגר mTLS מקושר למכשיר, transcript נפרד, single-use, סיבוב אטומי ו־recovery grace של 300 שנ׳ במסלולי חידוש בלבד. עדיין לא נקבעו ב־SPEC תוקף התעודה, חלון החידוש, זהות ה־CA ושמירת מפתח שורש/מחזורו; הסכמה פתוחה ל־`notBefore/notAfter` ונדרשת מדיניות תפעולית.
3. **אורך מספר ההתאמה:** SPEC אינו קובע; החוזה בחר 6 ספרות (`^[0-9]{6}$`). יש לאשר מול חוויית הקלדה בשלט/קונסולה.
4. **זמן חלון אישור אורח/עדכון פיזי:** החוזה קובע תוקף התחלת טיפול 10 שנ׳ ל־openLink ופקודה אחת; זמן ההמתנה בחלון הפיזי עד OK/Back אינו מוגדר ב־SPEC (הטלוויזיה מנהלת אותו; נדרש timeout מוסכם). כמו כן `stopPlayback` נוסף כפעולה סגורה כדי למלא "פקודת עצירת שידור"; יש לאשר שהוא נדרש ב־2.0 ושמותר בזמן חלון אישור.
5. **חידוש סשן דפדפן:** החוזה מחייב הזדהות מקומית מחדש דרך זרימת צימוד דפדפן חדשה (Cookie חדש), ללא refresh token. SPEC אינו אומר אם Grant קיים מוחלף/ממוחזר או נוצר Grant חדש, ואין מגבלת מספר Grantים לחדר/לדפדפן.
6. **עדכונים/GitHub R2a:** מטא־נתוני Release, מפתח אימות ציבורי, מקור tag מדויק ותזמון בדיקה יומי שייכים ל־1.2; החוזה חושף רק version/size/releaseTag ואינו קובע מבנה Release. גם `updateCommandExpiryMs=5000` הוחלט בחוזה (SPEC נותן 2s ללחיצה ו־10s ל־openLink בלבד).
7. **openLink preflight וספריית נגן:** רשימת ראיות המדיה המדויקת (MIME/חתימה), אופן מימוש DNS pinning+SNI ו־Range/HLS ב־API 28/34 תלויים בספרייה שתיבחר; אם לא ניתן לאכוף, החוזה מחייב עצירת מסלול הנגן. נדרש דוח היתכנות.
8. **העברות 2.2:** JPEG/PNG ואימות worker מומשו בפיתוח; וידאו MP4/H.264/AAC, פיענוח HEIC, הסרת EXIF/GPS ויישום סיבוב בטלוויזיה, נגן/range UI ומדיניות מכשיר אמיתי נשארים מחוץ לבאטצ' זה ונכשלים סגור (ראו `TRANSFERS-2.2.md`); אין להפעיל אף נתיב העברה ב־2.0.
9. **תפעול NUC (T1):** חשבון OS מוגבל, תיקיית נתונים נפרדת, מכסת דיסק/CPU, גיבוי/איפוס שרת ונוהל חשד לפגיעה—דרושים הכרעה תפעולית; החוזה מגדיר רק את חובת ה־API והלוג המצומצם.
