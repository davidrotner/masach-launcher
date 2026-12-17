# חוזה שליטה מקומית 2.1 — הקלדה בשדה Home וצילום Home מאושר

מסמך זה משלים את `v1/openapi.json`, `v1/schemas/{common,device,command,error,audit,ws-server,ws-client,screenshot}.schema.json` ואת `v1/policies/constants.json` (`localFieldTyping`, `screenshots`). הוא מגדיר את שני ההיבטים של SPEC D3 שהוטמעו ב־2.1 בלבד: **הקלדה מקומית בשדה של מסך** ו**בקשת צילום מסך Home נייח באישור פיזי חדש**. שאר D3 (צילום מסך מערכת/אפליקציה חיצונית, מקלדת מערכת, חזרה גלובלית, HDMI-CEC, נגישות, הערה) אינם נכללים ואינם מיושמים כאן.

הפרוטוקול נשאר `v1` / `"1.0"`. כל השדות, ההודעות והפעולות שנוספו הם אופציונליים מבחינת לקוח 2.0: טלוויזיה 2.0 שאינה מכריזה על היכולות ממשיכה לעבוד בכל זרימות 2.0, וה־hub מסרב לפעולות 2.1 מולה ב־`409 not_supported` (fail closed). אין שינוי במשמעות של שדות/פעולות/תפקידים קיימים, ואין שינוי בסכמות הפרופיל או בהעברות.

## 1. הרשאות, בעלים ובידוד חדרים

| פעולה | דרישת הרשאה | family_remote | guest_share | חדר זר/לא קיים |
|---|---|---|---|---|
| `field.type` דרך `POST /v1/devices/{id}/commands` | `room_owner` עם `device.read`+`remote.control`, טלוויזיה חיה, Home בחזית, שדה פעיל תואם | 403 | 403 | 404 גנרי |
| `POST /v1/devices/{id}/screenshots` | `room_owner` עם `device.read`+`remote.control`, טלוויזיה חיה, Home בחזית, ללא מודאל, יכולת `homeScreenshot` | 403 | 403 | 404 גנרי |
| `GET /v1/devices/{id}/screenshots/{requestId}` | הסשן המדויק שיצר את הבקשה + ה־grant הפעיל של בעל החדר לאותו חדר | 404 | 404 | 404 גנרי |
| `GET /v1/devices/{id}/screenshots/{requestId}/content` | כמו status; מסירה חד־פעמית בלבד | 404 | 404 | 404 גנרי |
| `POST /v1/tv/screenshots/{requestId}` | mTLS של הטלוויזיה הרשומה בחדר, חיבור WSS חי תואם `connectionId`/`instanceId` | — | — | 404 |

- כל שינוי בדפדפן דורש `Host` מדויק, `Origin` מדויק ו־`X-Masach-CSRF` תואם־סשן; `Cache-Control: no-store` בכל תשובה.
- סשן עם כמה חדרים (למשל `room_owner` בסלון ו־`family_remote` בחדר שינה) נבדק לפי ה־grant של החדר הספציפי. grant של בעלים בחדר א׳ אינו מקנה הקלדה או צילום בחדר ב׳; grant משפחתי/אורח נדחה גם אם הסשן מחזיק grant בעלים במקום אחר.
- `GET` של צילום על ידי סשן אחר (גם בעלים אחר של אותו חדר) מחזיר `404 not_found` זהה לבקשה לא קיימת, בלי לחשוף את ה־`requestId` או תוכן.

## 2. יכולות (capabilities)

`DeviceCapabilities` הורחב בשדות אופציונליים (לקוח 2.0 מתעלם):

```json
{
  "supportedActions": ["nav.left", "nav.right", "nav.up", "nav.down", "select", "back", "openApp", "openLink", "stopPlayback", "field.type"],
  "localFieldTyping": {
    "supported": true,
    "fieldTokens": ["nickname"],
    "maxTextLength": 32
  },
  "homeScreenshot": {
    "supported": true,
    "format": "png",
    "maxBytes": 4194304,
    "maxWidth": 4096,
    "maxHeight": 4096,
    "requiresPhysicalApprovalPerCapture": true,
    "homeWindowOnly": true
  }
}
```

- `localFieldTyping`: `supported` חייב להיות `true`, `field.type` חייב להופיע ב־`supportedActions`, `fieldTokens` סגור ל־`["nickname"]`, ו־`maxTextLength` בין 1 ל־32.
- `homeScreenshot`: `format` חייב `"png"`, `requiresPhysicalApprovalPerCapture` ו־`homeWindowOnly` חייבים `true`, `maxBytes <= 4194304`, `maxWidth/maxHeight <= 4096`.
- היעדר השדה, `supported:false`, ערך לא תקין או טלוויזיה 2.0 ⇒ היכולת לא קיימת וה־hub מחזיר `409 not_supported`; אין ניסיון לשלוח הודעה או לבצע צילום.
- `hello.ack.hubCapabilities` כולל `localFieldTyping:true` ו־`homeScreenshot:true` כאופציות; לקוח 2.0 מתעלם.

## 3. הקלדה מקומית בשדה (`field.type`)

### 3.1 מצב שדה ב־`state`

`DeviceState` כולל שדה אופציונלי `localField`:

```json
{
  "localField": {"token": "nickname", "focusId": "fld_synthetic_0001"}
}
```

- `token` הוא מזהה שדה סגור ולא־סודי של מסך הבית: כרגע רק `"nickname"` (שדה הכינוי בעורך הפרופיל המקומי). אסורים שדות סיסמה, שדות מערכת, שדות של אפליקציה אחרת, שמות תווים/מקשי מערכת או טקסט חופשי.
- `focusId` הוא מזהה אטום (לפי `OpaqueId`) שנוצר אקראית בכל קבלת מיקוד לשדה; הוא מתחלף בכל פוקוס חדש ונעלם (`null`) ברגע שהשדה מאבד מיקוד.
- `localField` יכול להיות לא־`null` **רק** כאשר `foreground:"home"`, `remote.status:"active"`, `remote.acceptingCommands:true`, `localApproval.active:false`. בכל מעבר ל־`external_app`/`builtin_player`/`approval_modal`/`screen_off`/`unknown` או פתיחת מודאליש לשלוח `localField:null`; ה־hub דוחה semantically מצב אחר ומבטל מיד פקודות הקלדה ממתינות.
- אין לשלוח את תוכן השדה או טקסט שהוקלד ב־`state`; רק `token`+`focusId`.

### 3.2 פעולה סגורה: `field.type` (`CommandRequest`, `CommandMessage`)

```json
{
  "protocolVersion": "1.0",
  "requestId": "req_synthetic_field_0001",
  "action": "field.type",
  "params": {
    "fieldToken": "nickname",
    "focusId": "fld_synthetic_0001",
    "text": "כינוי בדיקה"
  }
}
```

- `params` סגור בדיוק לשלוש שכוות אלה (`additionalProperties:false`): `fieldToken` מתוך `LocalFieldToken`, `focusId` לפי `OpaqueId`, `text` מחרוזת עד 32 תווי Unicode (נקודות קוד) ללא תווי בקרה C0/DEL (`U+0000–U+001F`, `U+007F`). מותר טקסט ריק (ניקוי השדה).
- זו **פעולה שלמה** שמחליפה את תוכן השדה הפעיל בערך `text`; אין `KeyDown`, `keyCode`, `commitText` חופשי, shell, Intent, אירוע מקלדת פתוח או קלט גלובלי. ה־NUC אינו מזריק מקשים ואינו דורש הרשאת נגישות או IME מערכת.
- ה־hub מאמת בעת הקבלה: grant פעיל של בעל החדר עם `remote.control` לאותו מכשיר; Capability `localFieldTyping`; מצב סמנטי תקין עם Home פעיל וללא מודאל; `fieldToken` נתמך; אורך הטקסט לפי `min(maxTextLength,32)`; `conn.local_field.token/focusId` שווה ל־params. כשל הרשאה ⇒ `403 forbidden`; חוסר יכולת/טוקן לא נתמך ⇒ `409 not_supported`; אין מיקוד תואם/blur ⇒ `409 field_not_active`; טלוויזיה לא חיה ⇒ `503 no_live_connection`; מודאל ⇒ `409 approval_modal_active`; Home לא בחזית ⇒ `409 control_paused`; טקסט לא תקין ⇒ `400 invalid_request`.
- בפקודה היוצאת ל־TV נשמרים `role` ו־`grantId` המאומתים ברמה העליונה (כמו כל `command`), `sequence` משותף, `expiresAt` UTC של 2 שניות (`commandExpiryMs`) ודדופ 10 דקות (`requestId` זהה/מטען זהה ⇒ receipt כפול בלי ביצוע; מטען שונה ⇒ `409 request_id_reused`).

#### חוזה Android המדויק ל־`field.type`

1. בקבלת `command` עם `action:"field.type"` עבור `connectionId`/`targetInstanceId` הפעילים, בדקו תוקף מונוטוני מול `expiresAt`, `sequence` הבא בלבד ודדופ 10 דקות כמו כל פקודה סגורה.
2. דרשו `role === "room_owner"` ושהטלוויזיה הכריזה על `localFieldTyping` תואם; אחרת החזירו `command.result` `rejected` עם `rejection.code` `"field_not_supported"` או `"action_not_supported"` (`retryable:false`).
3. דרשו `foreground === "home"`, `remote.status === "active"`, `remote.acceptingCommands === true`, `localApproval.active === false`, ושהשדה המקומי הפעיל (focus) הוא בדיוק `token === params.fieldToken` ו־`focusId === params.focusId`; אחרת החזירו `rejected` עם `"field_not_active"` (`retryable:true`) בלי לשנות דבר.
4. החליפו את תוכן השדה הפעיל ב־`params.text` לאחר ניקוי/אימות זהה לכלל המקומי (עד 32 נקודות קוד, ללא תווי בקרה; אין שדה סיסמה או שדה שאינו של מסך). אין לגעת בשדה אחר, במקלדת המערכת או בחלון אפליקציה. לאחר החלה החזירו `command.result` `status:"applied"` עם:

```json
{
  "type": "command.result",
  "protocolVersion": "1.0",
  "deviceId": "dev_synthetic_living",
  "instanceId": "instance_synthetic_0001",
  "requestId": "req_synthetic_field_0001",
  "sequence": 7,
  "status": "applied",
  "completedAt": "2026-12-16T10:00:00.250Z",
  "duplicate": false,
  "result": {"outcome": "field_typed", "disposition": null, "handedOff": false},
  "rejection": null
}
```

5. **ביטול מיידי:** ברגע שה־focus עוזב/משתנה (Back, מעבר שדה, סגירת העורך), או שהבית מאבד חזית, נפתח מודאל, מנותק החיבור או מבוטל ה־grant — שלחו `state` חדש עם `localField:null`/`focusId` חדש, הפסיקו כל פקודת `field.type` תלויה והתעלמו מכל `field.type` ישן. ה־hub מבטל מיד פקודות ממתינות/בטיסה ומחזיר `status:"cancelled"`/`command.cancel` עם `reason:"field_blurred"`, ומוחק את טקסט ההקלדה מהזיכרון לאחר מצב סופני. אין לבצע פקודה שהגיעה לאחר blur או ב־connection/disconnect אחר.
6. אין לכלול טקסט מוקלד, כינוי או תוכן שדה ביומן, בשגיאות, ב־audit או בהודעת `state`. צילום/הקלדת שדה סיסמה או כל שדה לא ברשימת `fieldTokens` אסורים תמיד.

### 3.3 תוצאה ודחיות

- `CommandStatusResponse` ל־`field.type`: `result.outcome:"field_typed"`, `result.disposition:null`, `result.handedOff:false`; אין החזרת `params`/טקסט בסטטוס.
- קודי דחייה מותרים שנוספו: `field_not_active`, `field_not_supported`; `action_not_supported` הקיים תקף לטלוויזיה ותיקה. קודי ביטול: `field_blurred` נוסף ל־`CommandCancelReason`.
- בניתוק אחרי שליחה ולפני אישור הסטטוס `unknown` (אין ניסיון חוזר אוטומטי); פקודות שטרם נשלחו מבוטלות והטקסט נמחק מה־hub.

### 3.4 דוגמאות מחייבות (Android fixtures)

- `v1/examples/valid/ws-client-hello-local-2.1.json` — hello עם היכולות והפעולה.
- `v1/examples/valid/ws-client-state-local-field.json` — state עם `localField`.
- `v1/examples/valid/command-request-field-type.json` — בקשת HTTP.
- `v1/examples/valid/ws-server-command-field-type.json` — מעטפת WSS hub→TV.
- `v1/examples/valid/ws-client-command-result-field-typed.json` — תוצאת TV.
- `v1/examples/valid/command-status-applied-field-typed.json` — סטטוס HTTP.
- שליליים תחת `v1/examples/invalid/`: `command-request-field-type-{bad-token,control-char,extra-param}.json`, `ws-server-command-field-type-{family-role,too-long-expiry}.json`, `device-state-local-field-while-paused.json`.

## 4. צילום מסך Home נייח באישור פיזי חדש

### 4.1 זרימה ומצבים

1. בעלים שולח `POST /v1/devices/{id}/screenshots` (Origin+CSRF) עם `{"protocolVersion":"1.0","requestId":"shot_synthetic_0001"}`.
2. ה־hub מאמת grant/יכולת/מחוברות/מצב Home פעיל ללא מודאל, בודק שאין בקשה `pending_approval` או `ready` אחרת לאותו מכשיר (אחת בכל רגע), שומר רשומה בזיכרון בלבד (ללא SQLite/דיסק/לוג/מטמון), ומחזיר `202` עם `ScreenshotReceiptResponse` (`status:"pending_approval"`, `acceptedAt`, `expiresAt` בתוקף `screenshots.approvalTimeoutMs=30000`).
3. ה־hub שולח ב־WSS היוצא `screenshot.request`:

```json
{
  "type": "screenshot.request",
  "protocolVersion": "1.0",
  "connectionId": "conn_synthetic_0001",
  "targetInstanceId": "instance_synthetic_0001",
  "requestId": "shot_synthetic_0001",
  "issuedAt": "2026-12-16T10:00:00Z",
  "expiresAt": "2026-12-16T10:00:30Z",
  "role": "room_owner",
  "grantId": "grant_synthetic_owner_001",
  "approvalMode": "physical_remote_per_capture",
  "captureScope": "masach_home_window",
  "format": "png",
  "maxBytes": 4194304
}
```

4. הטלוויזיה פותחת **חלון אישור מקומי חדש לכל בקשה** (לא אישור שנשמר מבקשה קודמת), מעדכנת `state` ל־`foreground:"approval_modal"`, `remote.status:"approval_modal"`, `acceptingCommands:false`, `reason:"approval_modal_active"`, `localApproval:{active:true,kind:"screenshot"}`, `localField:null`, ומנקה את תור הפקודות (ה־hub עוצר פקודות רשת ברגע שמתקבל מודאל). רק לחיצה פיזית על OK/Back בשלט הפיזי מותרת; רשת/טלפון/דפדפן אינם יכולים לאשר.
5. **Back/דחייה:** אל תצלמו דבר; שלחו `state` חזרה ל־Home פעיל (אם רלוונטי) ו־WSS `screenshot.result` `status:"rejected"`, `rejection:{code:"approval_rejected", retryable:true}`. ה־hub מסיים `rejected` ומוחק כל עותק שיכול היה להיות.
6. **OK פיזי:** צלמו **פעם אחת בלבד** את חלון מסך הבית של מסך (`captureScope:"masach_home_window"`) לאחר שהציור הושלם. מותר PixelCopy לחלון של מסך בלבד או צילום ה־View/Compose של מסך; **אסור** MediaProjection, שירות נגישות, GLOBAL_ACTION_TAKE_SCREENSHOT, צילום מסך מערכת, צילום חלון אחר/אפליקציה חיצונית, או צילום תוכן מוגן (`FLAG_SECURE`/מגן DRM). אם החלון אינו Home/יש אפליקציה חיצונית/מגן/תוכן מוגן/הציור נכשל — אין להעלות תמונה; שלחו `screenshot.result` `status:"rejected"` או `"failed"` עם קוד `protected_content`, `external_app`, `not_foreground`, או `capture_failed`, בהתאמה.
7. קודדו PNG אחד בגודל `<= min(homeScreenshot.maxBytes, 4194304)` ובממדים `<= min(maxWidth,maxHeight,4096)`; חשבו `bytes`, `sha256` ו־`width/height` מ־PNG בפועל. שלחו `POST /v1/tv/screenshots/{requestId}` בערוץ mTLS של הטלוויזיה (אותו חיבור WSS חי; אין להשתמש ב־HTTP אחר או בשליחה חוזרת):

```json
{
  "protocolVersion": "1.0",
  "requestId": "shot_synthetic_0001",
  "deviceId": "dev_synthetic_living",
  "instanceId": "instance_synthetic_0001",
  "capturedAt": "2026-12-16T10:00:05Z",
  "format": "png",
  "width": 1,
  "height": 1,
  "bytes": 68,
  "sha256": "142713a69bfc68969e9a205fceb95605d696cbf18ecc083c13a6b5e95ee53c8c",
  "imageBase64": "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9RYVFHYAAAAASUVORK5CYII=",
  "physicalRemoteConfirmed": true,
  "approvalChannel": "physical_remote_local_modal",
  "foreground": "home",
  "captureScope": "masach_home_window",
  "protectedContentExcluded": true,
  "externalAppExcluded": true
}
```

8. ה־hub מאמת את הסכמה, זהות המכשיר/מופע/חיבור/בקשה, סטטוס `pending_approval`, תוקף, מצב TV (`home` פעיל או `approval_modal` kind `screenshot`), PNG (חתימה, מבנה chunks מוגבל כולל אורך/CRC/IEND וללא בתים אחרי IEND, IHDR/ממדים/צבע/עומק/שיטות, אורך, SHA-256, גבולות; **ללא פענוח פיקסלים ב־hub**), שהבקשה לא הועלתה כבר ושהחיבור חי. הצלחה ⇒ `200 ScreenshotUploadResponse {status:"ready"}` והתמונה נשמרת בזיכרון בלבד עם `deliveryTtlSeconds=15`; כשל/כפילות/פג תוקף ⇒ `400/409/413/415`, אין שמירה.
9. הדפדפן המבקש בלבד polling ל־`GET /v1/devices/{id}/screenshots/{requestId}` (`pending_approval|ready|delivered|rejected|expired|cancelled|failed`, מטא־נתונים בלבד ללא בייטים). כש־`ready`, `GET .../content` מחזיר פעם אחת `ScreenshotContentResponse` עם `imageBase64`, ומנקה מיד את הבייטים מהזיכרון (`delivered`); קריאה שנייה/מבקש אחר/פג תוקף אינם מקבלים תמונה.

### 4.2 חוזה Android המדויק ל־`screenshot.request` / `screenshot.result`

- בדקו `connectionId`, `targetInstanceId`, `expiresAt` מונוטוני, `requestId` ייחודי, `role:"room_owner"`, `approvalMode:"physical_remote_per_capture"`, `captureScope:"masach_home_window"`, `format:"png"`, `maxBytes <= capability.maxBytes`, ושהטלוויזיה הכריזה `homeScreenshot` נתמך. אחרת שלחו `error` `unknown_type`/`action_not_supported` או `screenshot.result` `failed` עם `unsupported` (`retryable:false`) ואל תפתחו מודאל/al תצלמו.
- דרשו מצב Home פעיל (`foreground:"home"`, remote active, accepting, no modal) בעת קבלת הבקשה; אחרת דחו עם `screenshot.result` `rejected` קוד `not_foreground`/`external_app` (`retryable:true`).
- לכל בקשה חלון אישור מקומי נפרד שמציג שהצילום הוא של מסך הבית בלבד; אישור פיזי OK/Back בלבד. אין לשמור אישור, אין לבצע שני צילומים לאותה בקשה, ואין להעלות תמונה לפני OK פיזי של אותה בקשה.
- לפני צילום: אם `FLAG_SECURE`/תוכן מוגן/חלון לא של מסך/אפליקציה חיצונית בחזית — אין לצלם ואין לשלוח תמונה; שלחו `screenshot.result` `rejected` עם `protected_content`/`external_app`/`not_foreground`.
- צילום יחיד לאחר OK: רק חלון ה־Home של מסך, PNG מוגבל; אין שמירה מקומית קבועה, אין העלאה לשרת חיצוני, אין העברת התמונה ל־WSS (`screenshot.result` נושא רק סטטוס/דחייה, לא בייטים). חיווי מקומי בטלוויזיה (למשל הודעת ״הצילום נשלח״ או ״הצילום נדחה״) נדרש, ואינו נשמר בהיסטוריה.
- אחרי העלאה מוצלחת או דחייה/כשל שלחו `state` חזרה למצב Home אמיתי (אם החלון נסגר) וביטלו `localField`; אם הטלוויזיה איבדה חיבור/הוחלפה/בוטלה הרשאה — אין להעלות ואין להשלים בקשה ישנה.
- הודעת דחייה/כשל ב־WSS:

```json
{
  "type": "screenshot.result",
  "protocolVersion": "1.0",
  "deviceId": "dev_synthetic_living",
  "instanceId": "instance_synthetic_0001",
  "requestId": "shot_synthetic_0001",
  "status": "rejected",
  "completedAt": "2026-12-16T10:00:05Z",
  "duplicate": false,
  "rejection": {"code": "approval_rejected", "retryable": true}
}
```

- `status`: `rejected` (נדרש `rejection`), `failed` (נדרש `rejection`, למשל `capture_failed`/`invalid_request`), `cancelled` (`rejection:null`, ה־hub שומר סטטוס `cancelled` עם קוד `cancelled`). קודי דחייה סגורים: `approval_rejected`, `approval_expired`, `delivery_expired`, `protected_content`, `not_foreground`, `external_app`, `capture_failed`, `unsupported`, `invalid_request`, `expired`, `cancelled`, `stale_instance`, `out_of_order`.

### 4.3 גבולות אחסון, פרטיות וביטול ב־hub

- התמונה נשמרת בזיכרון התהליך בלבד (`hub.screenshots`), מוגבלת ל־4 MiB ותקופת מסירה 15 שנ׳; אין כתיבה ל־SQLite, לדיסק, לקובץ זמני, ליומן, ל־audit או למטמון HTTP. ה־audit רושם רק `screenshot.request`/`screenshot.result` ותוצאה, בלי תמונה/base64/טקסט.
- גבול: עד בקשה `pending_approval`/`ready` אחת למכשיר; לאחר `approvalTimeoutMs` ללא אישור ⇒ `expired`/`approval_expired`; לאחר `deliveryTtlSeconds` ללא מסירה ⇒ `expired`/`delivery_expired` וניקוי בייטים; רשומות סופניות מנוקות מהזיכרון לאחר חלון קצר (מדיניות sweep/‏prune) ותמיד נשמרות רק האחרונות (cap 64).
- **ביטול מיידי וניקוי בייטים:** ניתוק/החלפת חיבור WSS, `close`, ביטול grant, logout, פקיעת סשן, סיבוב טוקן סשן, ביטול מכשיר, מעבר חזית ל־`external_app`/`builtin_player`/`screen_off`/`unknown` או מודאל שאינו `screenshot` — מבטלים בקשה ממתינה/מוכנה, מנקים בייטים ותואמים, ולא מאפשרים מסירה או העלאה לאחר מכן. בקשת `screenshot.request` נשלחת רק בטלוויזיה חיה; timeout/disconnect/העלאה מאוחרת/כפולה נדחים.
- **בידוד מול העברות נכנסות:** לפני כל שליחה יוצאת של `transfer.ready` או `transfer.approval_required` ה־hub מבטל בקשות צילום `pending_approval`/`ready` שטרם נמסרו (סטטוס `cancelled`, קוד `cancelled`, ניקוי בייטים ומטא), מנקה `localField` ומבטל פקודות `field.type` ממתינות/בטיסה עם `command.cancel` `reason:"field_blurred"` — **לפני** פריים ההעברה. העלאה/מסירה/`screenshot.result` מאוחרים של צילום שבוטל נדחים (`409`/`out_of_order`), ואישור פיזי שכבר נמסר (`delivered`) נשמר. `localApproval.kind` כולל `transfer_guest` התואם ל־Android `LocalApprovalKind.TRANSFER_GUEST`, ושמירת מצב המודאל האמיתי מתעדכנת ב־hub.
- ה־TV אינו יכול לקרוא את ה־status/ה־content (אין לו cookie); ה־hub אינו מאפשר לדפדפן אחר או לחדר אחר לקבל את הבקשה או התמונה.

### 4.4 דוגמאות מחייבות (Android fixtures)

- `v1/examples/valid/screenshot-request.json` — בקשת `POST /v1/devices/{id}/screenshots`.
- `v1/examples/valid/screenshot-receipt.json` — תשובת `202`.
- `v1/examples/valid/screenshot-status-{pending,ready,rejected}.json` — סטטוסים ללא בייטים.
- `v1/examples/valid/screenshot-content.json` — מסירה חד־פעמית (PNG סינתטי 1×1).
- `v1/examples/valid/screenshot-upload-request.json` — העלאת TV ב־mTLS עם שדות האישור הפיזי.
- `v1/examples/valid/screenshot-upload-response.json` — תשובת `200 ready`.
- `v1/examples/valid/ws-server-screenshot-request.json` — `screenshot.request`.
- `v1/examples/valid/ws-client-screenshot-result-rejected.json` — דחייה ב־WSS.
- שליליים תחת `examples/invalid/`: `screenshot-status-ready-without-image.json`, `screenshot-upload-request-hash-mismatch.json`, `screenshot-upload-request-external-app.json`, `screenshot-content-bad-hash.json`, `ws-server-screenshot-request-family-role.json`, `ws-server-screenshot-request-too-long-expiry.json`, `ws-client-screenshot-result-rejected-without-rejection.json`.

## 5. מיפוי כשל HTTP

| מצב | תשובה | קוד |
|---|---|---|
| TV 2.0/ללא capability או token לא נתמך | 409 | `not_supported` |
| אין מיקוד תואם/blur/טקסט לשדה לא פעיל | 409 | `field_not_active` |
| אין חיבור חי/ניתוק | 503 | `no_live_connection` |
| מודאל מקומי פתוח | 409 | `approval_modal_active` |
| Home לא בחזית / שליטה מושהית | 409 | `control_paused` |
| צילום כפול/בקשה כפולה/מסירה כפולה/העלאה כפולה | 409 | `conflict` |
| אישור צילום פג/מסירה פגה/נדחה | 200 סטטוס `rejected`/`expired`/`failed`/`cancelled`; content `409 conflict` | — |
| מבקש שאינו הסשן המדויק/חדר זר | 404 | `not_found` |
| תפקיד family/guest | 403 | `forbidden` |
| PNG לא תקין/חתימה/גודל/ממדים/SHA לא תואם | 400/413 | `invalid_request`/`payload_too_large` |
| העלאה אחרי timeout/ניתוק/כפילות | 404/409 | `not_found`/`conflict` |
