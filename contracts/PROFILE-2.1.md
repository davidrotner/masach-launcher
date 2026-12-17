# חוזה פרופיל 2.1 — עריכה, סידור, העתקה ואישור אטומי בטלוויזיה

מסמך זה משלים את `v1/openapi.json` ואת הסכמות `v1/schemas/{profile,ws-server,ws-client,error,common}.schema.json`.
הפרוטוקול נשאר `v1` / `"1.0"`; כל השדות וההודעות שנוספו הם אופציונליים או מסוג חדש, ולכן לקוחות 2.0 ממשיכים לעבוד בכל זרימות השליטה, הקישורים, העדכונים, הצימוד ו-`GET /profile`. שמירת פרופיל (`PUT /profile` או העתקה) **אינה מחזירה 200 ואינה משנה SQLite** לפני שהטלוויזיה החיה מחזירה `profile.result` עם `status:"applied"` לאותו `requestId`.

## 1. הרשאות ובידוד חדרים

| פעולה | דרישת הרשאה | family_remote | guest_share | חדר זר/לא קיים |
|---|---|---|---|---|
| `GET /v1/devices/{id}/profile` | owner עם `profile.read` (מלא) או family עם `apps.list_visible` (תצוגה גלויה בלבד) | מותר, `visibleApps` בלבד | 403 | 404 גנרי |
| `PUT /v1/devices/{id}/profile` | `room_owner` עם `profile.write` | 403 | 403 | 404 גנרי |
| `POST /v1/devices/{id}/profile/copy-preview` | `room_owner` על היעד עם `profile.read`+`profile.write`, ועל המקור `room_owner` עם `profile.read` | 403 | 403 | 404 גנרי |
| `POST /v1/devices/{id}/profile/copy` | כמו preview, בתוספת `Origin`, `X-Masach-CSRF`, `If-Match` חזק ליעד ו-`sourceEtag` בקשה | 403 | 403 | 404 גנרי |

- כל בקשות השינוי דורשות `Host` מדויק, `Origin` מדויק ו-`X-Masach-CSRF` תואם־סשן; חדר שאינו ברשימת ה־grants של הסשן מחזיר `404 not_found` זהה לחדר לא קיים.
- owner מקבל `ProfileDocument` מלא. family מקבל `ProfileFamilyView` עם `visibleApps` בלבד; מזהי חבילות ב-`hidden` מסוננים תמיד ואינם נחשפים ל-family/guest. אין ל-family/guest גישה לעורך, לתצוגה המקדימה או להעתקה.
- פרופיל ייחוס: `schemaVersion`, `selectionMode` (`all|selected`), `order`, `hidden`, `wallpaperId`, `motionEnabled`, `nickname`, `roomName`. `hidden` חייב להיות תת־קבוצה של `order`; אין כפילויות; אין תווי בקרה בכינוי/שם חדר.
- ETag חזק: `"masach-profile-v1:<revision>:owner"` (או `:family` לקריאת family). ה-revision וה-ETag ב-hub הם הסמכותיים מול הדפדפן.

## 2. חוזה האינטגרציה המדויק ל-Android TV (WSS mTLS יוצא)

### 2.1 יכולות

- `hello.ack.hubCapabilities` כולל כעת `"profileAtomicCommit": true` (אופציונלי בסכמה; לקוח 2.0 מתעלם ממנו).
- `DeviceCapabilities.profile.atomicCommit` הוא שדה בוליאני אופציונלי. ה-hub אינו מסתמך עליו כדי לדלג על אישור: כל `PUT /profile` וכל העתקה דורשים `profile.result` אמיתי מהחיבור החי. טלוויזיה שמצהירה `atomicCommit:true` חייבת גם לשמור קבלת יישום עמידה (§2.4 שלב 1) כדי לאפשר שחזור replay מדויק אחרי reconnect; לקוח 2.0 בלי היכולת נשאר תואם ואינו מקבל replay.

### 2.2 הודעה hub → TV: `profile.commit` (`ws-server.schema.json#/$defs/ProfileCommitMessage`)

```json
{
  "type": "profile.commit",
  "protocolVersion": "1.0",
  "connectionId": "conn_synthetic_0001",
  "targetInstanceId": "instance_synthetic_0001",
  "requestId": "prof_synthetic_0001",
  "issuedAt": "2026-12-16T10:00:00Z",
  "expiresAt": "2026-12-16T10:00:05Z",
  "expectedRevision": 17,
  "expectedEtag": "\"masach-profile-v1:17:owner\"",
  "profile": {
    "schemaVersion": 1,
    "selectionMode": "all",
    "order": ["com.example.synthetic.player"],
    "hidden": [],
    "wallpaperId": "default",
    "motionEnabled": false,
    "nickname": "",
    "roomName": "סלון"
  }
}
```

- `requestId` ייחודי לבקשה; `issuedAt`/`expiresAt` הם UTC wall-clock ותוקף `<= 5000ms` (`constants.profile.commitExpiryMs`).
- `profile` הוא `ProfileEditableFields` מלא (`profile.schema.json#/$defs/ProfileEditableFields`), ללא שדות סודיים או נתוני חדר אחרים.
- ה-hub שולח לכל היותר commit אחד ממתין לחיבור; הוא אינו משתמש ב-sequence של `command`/`update.command`.

### 2.3 הודעה TV → hub: `profile.result` (`ws-client.schema.json#/$defs/ProfileResultMessage`)

```json
{
  "type": "profile.result",
  "protocolVersion": "1.0",
  "deviceId": "dev_synthetic_living",
  "instanceId": "instance_synthetic_0001",
  "requestId": "prof_synthetic_0001",
  "status": "applied",
  "completedAt": "2026-12-16T10:00:00.250Z",
  "duplicate": false,
  "revision": 18,
  "etag": "\"masach-profile-v1:18:owner\"",
  "rejection": null
}
```

דחייה חייבת להיות schema-תקינה (השדות `deviceId`, `instanceId`, `requestId` ו-`protocolVersion` נכללים בהודעה בפועל; ראו `v1/examples/valid/ws-client-profile-result-rejected.json`):

```json
{
  "type": "profile.result",
  "protocolVersion": "1.0",
  "deviceId": "dev_synthetic_living",
  "instanceId": "instance_synthetic_0001",
  "requestId": "prof_synthetic_0001",
  "status": "rejected",
  "completedAt": "2026-12-16T10:00:00.100Z",
  "duplicate": false,
  "revision": 17,
  "etag": "\"masach-profile-v1:17:owner\"",
  "rejection": {"code": "profile_locked", "retryable": true}
}
```

קודי דחייה מותרים: `revision_mismatch`, `profile_locked`, `invalid_profile`, `approval_modal_active`, `expired`, `stale_instance`, `out_of_order`, `duplicate_conflict`.

### 2.4 אלגוריתם אטומי מחייב בטלוויזיה

בקבלת `profile.commit` תקף עבור `connectionId`/`targetInstanceId` הפעילים:

1. בדקו תוקף מונוטוני מול `expiresAt`; אם פג — החזירו `rejected` עם `expired` ו-`retryable:true`. טביעת פעולה יציבה (`operationFingerprint`) מכסה `expectedRevision`, `expectedEtag` וכל שדות הפרופיל הניתנים לעריכה, ואינה כוללת `connectionId`, `targetInstanceId`, `requestId`, `issuedAt` או `expiresAt`. אם קיים זיכרון 10 דקות ל-`requestId`: אותו מטען/טביעת פעולה מחזיר את התוצאה השמורה עם `duplicate:true` בלי להחיל שוב; מטען שונה מחזיר `duplicate_conflict`. בנוסף נשמרת אטומית יחד עם שמירת הפרופיל קבלת יישום עמידה אחת (`remoteAppliedReceipt`: `requestId`, `operationFingerprint`, `revision`, `etag`, `completedAt`), ללא תוכן פרופיל נוסף וללא סודות. אחרי reconnect או הפעלה מחדש, בתוך 10 דקות, אם מגיע `profile.commit` עם אותה טביעת פעולה והמצב המקומי עדיין נקי (אותו `revision`, baseline קיים ו-snapshot שווה ל-baseline, בלי עריכה מקומית חדשה), מוחזרת התוצאה השמורה עם `duplicate:true`, `requestId` של ההודעה הנכנסת, וה-`revision`/`etag` השמורים — בלי להחיל או לכתוב שוב. אם המצב המקומי סטה, אין להשתמש בקבלה כדי לאשר; נבדקים revision/ETag הרגילים ונכשלים סגור (`revision_mismatch`/`duplicate_conflict`).
2. תפסו מנעול פרופיל מקומי אטומי. אם סידור מקומי מהשלט פעיל (`profileLocked`) או חלון אישור מקומי פתוח/הבית אינו יכול לקבל שינוי — החזירו `rejected` עם `profile_locked` או `approval_modal_active` ו-`retryable:true`. אין להחיל חלקית.
3. בדקו שה-revision המקומי הנוכחי של הפרופיל שווה ל-`expectedRevision` ושהטביעת ה-owner ETag המקומית שווה ל-`expectedEtag`. אי־התאמה ⇒ `rejected` עם `revision_mismatch`, `retryable:true`. אין לדרוס שינוי מקומי או שמירה מתחרה.
4. בדקו את `profile` מול הסכמה והסמנטיקה (`hidden ⊆ order`, אין כפילויות, גבולות); כשל ⇒ `rejected` עם `invalid_profile`, `retryable:false`.
5. החילו את כל השדות ושמרו מקומית באופן אטומי עם `revision = expectedRevision + 1` ו-`etag = "masach-profile-v1:<new>:owner"`. אם השמירה המקומית נכשלת, אל תחזירו `applied` ואל תשנו את ה-revision.
6. החזירו `profile.result` עם `status:"applied"`, `revision` החדש, `etag` החדש (חייב להתאים), `rejection:null`, `duplicate:false`, `completedAt`, אותו `requestId`/`deviceId`/`instanceId`.
7. מיד לאחר מכן שלחו `state` עם `stateRevision` מונוטוני חדש ו-`profileRevision` השווה ל-revision החדש; ה-`state` נשאר אמת על חזית/הפעלה/מודאל. ה-hub ישמור את הפרופיל לאחר `profile.result`, וה-`PUT`/העתקה הבאים ידרשו ש-`state.profileRevision` ידווח כך (אחרת `409 profile_locked`).

אין להחזיר `applied` לפני שהשינוי נשמר מקומית, ואין להחזיר הצלחה על סמך `profileRevision` בלבד. כל חלון אישור מקומי ממשיך לעצור את תור השליטה כנדרש ב-C2; `profile.commit` נדחה בו.

### 2.5 מיפוי כשל ב-hub

| מצב | תשובת HTTP | קוד | שינוי בשרת |
|---|---|---|---|
| `profile.result applied` תקין | 200 + `ETag` חזק | — | נשמר אחרי ה-ack |
| timeout/disconnect/malformed/lack of ack | 503 | `device_unavailable` | אין |
| `rejected profile_locked`/`approval_modal_active`/`revision_mismatch` | 409 | `profile_locked` | אין |
| `rejected invalid_profile`/`duplicate_conflict`/`expired`/`stale_instance`/`out_of_order` | 409 | `conflict` | אין |
| טלוויזיה לא מחוברת | 503 | `device_unavailable` | אין |
| `If-Match` חסר | 428 | `precondition_required` | אין |
| `If-Match` לא חזק/לא תקין | 400 | `invalid_request` | אין |
| `If-Match` ישן | 412 | `profile_conflict` + `conflictSide`/`conflictPaths` | אין |

ה-hub אינו מסתמך על `profileRevision` בלבד: הוא בודק `profileLocked`, חלון אישור פתוח, התאמת `state.profileRevision`, שולח `profile.commit`, ממתין ל-`profile.result`, ורק אז מעדכן `profiles`, `profile_history`, שם חדר ו-audit (`profile.write`/`profile.copy` או `rejected`).

### 2.6 התאוששות מ-ack שאבד (dropped-ack) — pending קבוע ו-replay מדויק

החוזה אינו מוסיף סוג הודעה חדש; ההתאוששות משתמשת ב-`profile.commit`/`profile.result` הקיימים ובקבלת היישום העמידה של הטלוויזיה (§2.4 שלב 1).

- **לפני שליחה נשמר pending קבוע וחסום ב-SQLite.** לפני שליחת `profile.commit` ה-hub שומר שורה בטבלת `pending_profile_commits` עם: `requestId`, `deviceId`, `roomId`, `operation` (`write` או `copy`), `grantId` המקור (ול-copy גם `sourceDeviceId`/`sourceGrantId` ומטא-נתוני תוצאה בטוחים כמו `fields`, `copiedPackageIds`, `missingFromTargetPackageIds`, `preservedTargetOnlyPackageIds`), `expectedRevision`, `expectedEtag`, הפרופיל המלא המדויק (`ProfileEditableFields` קנוני) וגיבוב SHA-256 שלו. אין בו מפתחות, סשנים, טוקנים, סיסמאות, קודי צימוד, היסטוריה, grantים זרים או בייטי תמונות פרטיות. חסם: שורה אחת לכל מכשיר, עד 64 שורות בסך הכול, ותוקף `pendingCommitTtlMs=600000` (10 דקות) עם ניקוי ב-sweep/בכניסה. אם אין מקום או שקיים pending אחר למכשיר — נכשל סגור (`409 conflict`) ואין שליחה/דריסה.
- **אין הצלחה ואין שינוי לפני ack.** timeout/disconnect/ack שגוי/דחייה מחזירים `503`/`409` כמו בטבלה למעלה ואינם משנים `profiles`, `profile_history` או שם חדר. ב-timeout/disconnect ה-pending נשאר; ב-`profile.result rejected` תקין או ביטול הרשאה/מכשיר/פקיעה הוא נמחק ללא שינוי בפרופיל. ביטול grant (של grant היעד או grant המקור ב-copy) או ביטול מכשיר מוחק כל pending מתאים ומבטל commit בתעופה; אין להחיל pending אחרי ביטול הרשאה.
- **Reconnect מאמת מחדש ואז replay מדויק בלבד.** אחרי חיבור mTLS חדש ופעיל לאותו `deviceId`/`roomId`, ה-hub ממתין ל-`state` הראשון של החיבור החדש. אין להסיק הצלחה מ-`state.profileRevision` לבדו:
  - אם `state.profileRevision == expectedRevision` בחיבור חדש — הטלוויזיה מאשרת שהפעולה לא הוחלה; ה-hub מוחק את ה-pending, רושם audit `rejected`, ואינו שולח `profile.commit` חוזר.
  - אם `state.profileRevision > expectedRevision` — ה-hub שולח replay של **אותה פעולה בדיוק** עם אותו `requestId`, אותו `expectedRevision`/`expectedEtag` ואותו תוכן פרופיל, עם `connectionId`/`targetInstanceId` ו-`issuedAt`/`expiresAt` טריים. אין לשנות תוכן, אין ליצור `requestId` חדש ואין לשלוח פעולה חדשה או עריכה שנערכה אחר כך.
  - הטלוויזיה משיבה `profile.result` מפורש ומאומת. רק `status:"applied"`, `duplicate:true`, `requestId` זהה, `revision == expectedRevision + 1`, `etag == "masach-profile-v1:<new>:owner"` ו-`rejection:null`, בעוד ה-pending הקבוע עדיין תואםdevice/room/operation/revision/content digest, grant עדיין פעיל, וה-revision בפרופיל ה-hub עדיין `expectedRevision`, מאשרים את היישום. אז ה-hub מעדכן אטומית `profiles`, `rooms`, `profile_history`, מוחק את ה-pending ורושם audit `ok`.
  - `duplicate:false` ב-replay, mismatch ב-`requestId`/revision/ETag/תוכן, `rejected` (`revision_mismatch`, `profile_locked`, `duplicate_conflict`, ...), עריכה מקומית חדשה בטלוויזיה, grant מבוטל/פג או פגיעת TTL — כולם נכשלים סגור: אין שמירה ב-hub ואין דריסה. תשובת `rejected` תקינה או `state.profileRevision < expectedRevision` מנקים את ה-pending; mismatch/ack לא תקין משאיר אותו עד TTL/reconnect נוסף. אם הטלוויזיה כבר התקדמה לעריכה מקומית חדשה, ה-hub נשאר בגרסתו הישנה והשמירות הבאות ממשיכות להיכשל סגור ב-`409 profile_locked` — אין דריסה ואין "תיקון" אוטומטי של עריכה מקומית.

## 3. העתקה בין חדרים מורשים (P4)

### 3.1 Preview

`POST /v1/devices/{targetId}/profile/copy-preview` (`Origin`, `CSRF`, cookie) עם:

```json
{
  "protocolVersion": "1.0",
  "sourceDeviceId": "dev_synthetic_living",
  "fields": ["order", "hidden"]
}
```

`fields` הוא תת־קבוצה לא ריקה וייחודית של `selectionMode`, `order`, `hidden`, `wallpaperId`, `motionEnabled`, `roomName`, `nickname`.

התשובה (`ProfileCopyPreviewResponse`) כוללת: `sourceDeviceId`, `targetDeviceId`, `sourceRevision`, `targetRevision`, `sourceEtag`, `targetEtag`, `fields`, `current`, `proposed` (שניהם `ProfileEditableFields`), `changedFields`, `sharedPackageIds`, `missingFromTargetPackageIds`, `preservedTargetOnlyPackageIds`, `requiresExplicitConfirmation:true`.

כללי המיזוג המדויקים:

- `sharedPackageIds` = חבילות המקור שקיימות גם ב-`order` של היעד (לפי סדר המקור). רק הן מועברות.
- אם `order` נבחר: `proposed.order = sharedPackageIds` לפי סדר המקור, ואחריהן `preservedTargetOnlyPackageIds` (חבילות היעד שאינן במקור) באותו סדר יחסי שהיה ביעד ובסוף. אם `order` לא נבחר: סדר היעד נשאר כפי שהוא.
- `missingFromTargetPackageIds` = חבילות המקור שאינן קיימות ביעד. הן מוצגות בתצוגה המקדימה, אינן מועתקות, ואינן מותקנות.
- `hidden`: אם נבחר, סטטוס ההסתרה של חבילות משותפות נלקח מהמקור; חבילות ייחודיות ליעד שומרות על ההסתרה שלהן. אם לא נבחר, ה-`hidden` של היעד נשמר (מסונן לסדר החדש). ה-`hidden` תמיד תת־קבוצה של `order`.
- ברירת מחדל בטוחה לפי SPEC P4 („אינם עוברים כברירת מחדל”): `roomName`, `nickname` (הברכה) ו-`wallpaperId` אינם מועברים כברירת מחדל; ה-UI בוחר כברירת מחדל `order`+`hidden`, והמשתמש חייב לבחור במפורש שדות נוספים. `fields` נשלט במלואו ע"י הבקשה, ורק שדות שנבחרו במפורש מועברים; העתקה ללא בחירה מפורשת אינה מעבירה שדות אישיים. מפתחות, סיסמאות, סשנים, grantים, היסטוריה, קודי צימוד, טוקנים, `privateImages` ובייטי תמונות פרטיות אינם שדות פרופיל ואינם מועברים גם אם יתבקשו במפורש — הבקשה נדחית `400 invalid_request`. `wallpaperId` הוא מזהה בלבד, לא בייטי תמונה.
- Preview אינו משנה דבר ואינו כותב תוכן ליומן. הוא מחזיר רק שדות פרופיל של היעד/הצעה; אין בו מפתחות, סשנים, grantים, היסטוריה, צימודים, סיסמאות, קודי צימוד, טוקנים או נתוני שימוש.

### 3.2 Commit

`POST /v1/devices/{targetId}/profile/copy` עם `Origin`, `CSRF`, `If-Match` (ה-ETag החזק של היעד מ-Preview) וגוף:

```json
{
  "protocolVersion": "1.0",
  "sourceDeviceId": "dev_synthetic_living",
  "sourceEtag": "\"masach-profile-v1:17:owner\"",
  "fields": ["order", "hidden"],
  "confirmed": true,
  "acknowledgedMissingPackageIds": [
    "com.example.synthetic.settings",
    "com.example.synthetic.player"
  ]
}
```

- `confirmed` חייב להיות `true` (סכמה `const:true`). `acknowledgedMissingPackageIds` חייב להיות בדיוק קבוצת `missingFromTargetPackageIds` שחושבה עכשיו מהמקור/יעד; אחרת `400 invalid_request` ואין commit.
- `If-Match` חסר ⇒ `428`; לא תקין ⇒ `400`; לא תואם ⇒ `412 profile_conflict` עם `conflictSide:"target"`, `expectedEtag`, `currentEtag`, `currentRevision`, `conflictPaths`.
- `sourceEtag` שאינו תואם ל-owner ETag הנוכחי של המקור ⇒ `412 profile_conflict` עם `conflictSide:"source"` ואותם שדות. במקרה כזה יש לרענן את ה-Preview ולא לדרוס.
- אם ה-Preview/ה-commit השתנו בזמן שהמשתמש ערך — ה-UI מציג את ההבדל, מנקה את ה-Preview ומבקש תצוגה מקדימה חדשה; אין שמירה שקטה.
- לאחר אימות המקור/היעד/האישור, ה-hub שולח `profile.commit` **ל-TV של היעד בלבד** עם ה-`proposed` הסופי ו-`expectedRevision`/`expectedEtag` של היעד. ה-TV של המקור אינו מקבל דבר ואינו משתנה. ה-TV ביעד אינו מקבל את שם חדר המקור או מידע על המקור — רק את הפרופיל הסופי.
- התשובה `ProfileCopyResult` (200 + `ETag`): `protocolVersion`, `sourceDeviceId`, `targetDeviceId`, `applied:true`, `revision`, `etag`, `fields`, `copiedPackageIds` (`sharedPackageIds` אם `order` נבחר, אחרת `[]`), `missingFromTargetPackageIds`, `preservedTargetOnlyPackageIds`. היא מוחזרת רק אחרי `profile.result applied` מהטלוויזיה ביעד; כשל TV ⇒ 409/503 ואין שינוי ביעד או במקור.
- העתקה אינה מתקינה אפליקציות, אינה מוסרת אפליקציות, אינה מעבירה מפתחות/היסטוריה/צימוד/הרשאות, ואינה משנה את חדר המקור.

## 4. תאימות לאחור 2.0

- פרוטוקול נשאר `"1.0"`. כל הסכמות/הדוגמאות הקיימות ממשיכות לעבור; `hubCapabilities.profileAtomicCommit`, `DeviceCapabilities.profile.atomicCommit`, `conflictSide` ושדות ה-copy הם תוספות אופציונליות או סכמות חדשות.
- טלוויזיה 2.0 שאינה מיישמת `profile.commit` ממשיכה להתחבר, לבצע heartbeat, פקודות, קישורים, עדכונים, ניהול grantים ו-`GET /profile`. `PUT /profile`/copy מולה ייכשלו סגור (`503 device_unavailable` לאחר timeout/שגיאה) בלי לשקר הצלחה ובלי לשנות SQLite.
- לקוח 2.0 שקורא `ProfileDocument`/`ProfileWriteResult` ממשיך לקבל את אותם שדות חובה; שדות חדשים אינם נדרשים בקלט הישן.
- מסמך 2.0 עדיין אינו מכסה צילום/הקלדה מקומית/מדיה/שיקוף; 2.1 כאן מכסה עריכת בעלים, סידור והעתקה בלבד.

## 5. דוגמאות ובדיקות

- דוגמאות תקינות: `v1/examples/valid/ws-server-profile-commit.json`, `ws-client-profile-result-applied.json`, `ws-client-profile-result-applied-duplicate.json`, `ws-client-profile-result-rejected.json`, `profile-copy-preview-request.json`, `profile-copy-preview-response.json`, `profile-copy-commit-request.json`, `profile-copy-result.json`.
- דוגמאות שליליות: `profile-copy-preview-request-empty-fields.json`, `profile-copy-commit-request-unconfirmed.json`, `profile-copy-preview-response-etag-mismatch.json`, `profile-copy-preview-response-hidden-not-in-order.json`, `ws-server-profile-commit-etag-mismatch.json`, `ws-server-profile-commit-too-long-expiry.json`, `ws-client-profile-result-applied-with-rejection.json`, `ws-client-profile-result-etag-mismatch.json`.
- אימות אופליין: `python3 contracts/validate.py` ו-`python3 -m unittest discover -s contracts/tests -v`.
- בדיקות hub מקומיות על loopback: `hub/tests/test_profile_21.py` מכסות timeout/rejection/אין הצלחה לפני ack, ETag/If-Match, `conflictSide`, preview/commit, חבילות משותפות וחשבון ייחודי ליעד, אי־חשיפת hidden ל-family וחדר זר, אי־שינוי ב-TV/במקור, pending קבוע/חסום, replay מדויק אחרי reconnect, דחיית `duplicate:false`/mismatch/עריכה מקומית חדשה, ביטול grant/מכשיר ופקיעת TTL.
- בדיקות JS: `npm --prefix remote run test:unit` מכסות אימות תשובות, diff/אסטרטגיית סדר, הרשאות owner-only, escaping ו-API headers.
