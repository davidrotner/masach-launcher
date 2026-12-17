# מסך | ניסוי שיקוף חי — תוכנית הרצה, ארכיטקטורה וכלי ניתוח

**עודכן:** 16.12.2026 · **מקור דרישות:** [SPEC §8–§10](SPEC.md) (S1, S2, QA10) · **עותק עבודה:** שינויים מקומיים מעל `a83a131`

**סטטוס:** מסמך תכנון והרצה קל משקל וכלי ניתוח אופליין עם מקור תזמון סינתטי ובדיקות בלבד, בתוספת דף ניסוי יכולת Safari סטטי וללא תלות (סעיף 7). **לא בוצע ניסוי אמיתי, לא הופעלה לכידה, לא הופנו מכשירים, לא הופעלו ADB או שירותים, לא נשמרו סודות ולא בוצעו commits.** כל פלט של הכלים שנלווה למסמך הוא **סינטטי בלבד** ואינו ראיה למכשיר, ל־iOS, ל־ABI או לרשת. דף ה־Safari לא הועלה, לא הופעל בדפדפן או במכשיר, ואינו אישור תמיכה רשמית של Apple.

## 1. מה חייב להישמר מ־SPEC

| דרישה | נוסח מעשי לניסוי | מקור |
|---|---|---|
| **S1 — סביבה ואישור** | לתעד גרסת משנה של iOS 27, סביבת Xcode וחתימה, הרשאת רשת מקומית ותמיכת ספריית המקלט ב־ARM 32 ביט. בחירת יעד אחד; אישור בטלוויזיה ובבורר של iOS; חיווי בשני הקצוות; עצירה מכל צד. תיאום דרך השרת, מדיה מוצפנת ישירה ברשת הביתית. בלי הקלטה, מיקרופון או מצלמה כברירת מחדל. נעילה, ביטול הרשאה או אובדן קשר מעל חמש שניות מנקים את הפריים ומסיימים שידור. שני הקצוות בודקים תקפות מול השרת כל שנייה ועוצרים עצמאית אחרי חמש שניות בלי אישור, גם אם המדיה הישירה עדיין זורמת. בדיקה נפרדת מ־C1; אין חידוש אוטומטי. | [SPEC §8](SPEC.md#mirror) |
| **S2 — מדידה לכל מסך** | וידאו סינתטי, מעבר בין שתי אפליקציות, סיבוב אופקי ואנכי ושמע יישום. יעד 720p30 במשך 20 דקות; זמן לפריים ראשון עד 5 שניות לאחר אישור; שיהוי p95 עד 350 מ״ש; פער שמע עד 120 מ״ש. כשל: ניסיון 540p או סיווג כתמיכה חלקית. אין לפרסם יכולת שלא נבדקה. מסך מוגן עשוי להישאר שחור; אין לעקוף הגנות. שידור מצלמה בלבד הוא הרחבה נפרדת עם הסכמה מפורשת. | [SPEC §8](SPEC.md#mirror) |
| **QA10 — קבלה** | שיקוף, מעבר יישום, ניתוק השרת בלבד, ניתוק מדיה ויציאה מכל צד; עמידה ב־S2 בנפרד לכל דגם ללא העברת תוכן לשרת חיצוני. | [SPEC §9](SPEC.md#qa) |

**פירוש הפער במדד השמע:** הכלי מפרש „פער שמע” כהפרש סנכרון אודיו־וידאו (ערך מוחלט) ומחייב `max |offset| ≤ 120ms`. אם הגדרת הניסוי שונה, אין להזין לשדה זה נתונים שאינם הפרש כזה.

## 2. אימות תיעוד Apple הרשמי (נכון ל־16.12.2026)

כל הבדיקה בוצעה מול תיעוד ציבורי של Apple בלבד; שום חומר מקומי או אישי לא הועלה.

### 2.1 ScreenCaptureKit — מסלול שידור מיישום

- **Framework:** ScreenCaptureKit זמין ב־iOS 27.0+ (גם iPadOS 27.0+, Mac Catalyst 18.2+, macOS 12.3+, tvOS 27.0+, visionOS 27.0+). התיעוד קובע במפורש: **„ScreenCaptureKit replaces ReplayKit for screen streaming and mirroring. A broadcast extension is no longer necessary.”** כמו כן: להשתמש ב־`SCContentSharingPicker`, בקרת השיתוף של המערכת, ולא לבנות ממשק בחירה עצמאי; להפעיל Background Modes עבור לכידה ברקע; לבקש הרשאת הקלטת מסך ולהוסיף `NSScreenCaptureUsageDescription` ל־Info.plist.  
  <https://developer.apple.com/documentation/screencapturekit>
- **דוגמת Apple:** „Capturing screen content on iOS” דורשת iOS/iPadOS 27.0+ ו־Xcode 27.0+, ומכשיר iOS 27+. הדוגמה מציגה `SCContentSharingPicker` עם `present()` ללכידת מסך מלא ו־`presentForCurrentApplication()` ללכידה בתוך היישום; ה־Observer מקבל `SCContentFilter`, ממנו נבנה `SCStream` עם פלט `SCStreamOutputType.screen`. בדוגמה מצורף פלט מיקרופון רק אם `filter.isMicrophoneEnabled`, ותצוגת מצלמה קיימת רק בלכידה בתוך היישום (`captureMode == .inApp && filter.isCameraEnabled`); הדוגמה מבקשת גם הרשאות מצלמה וספריית תמונות — **הניסוי שלנו אינו משתמש בהקלטה, במצלמה, במיקרופון או בספריית התמונות כברירת מחדל**. הדוגמה מציינת `screen-capture` ב־`UIBackgroundModes` כדי שהזרם ישרוד ברקע בלכידת מסך מלא.  
  <https://developer.apple.com/documentation/screencapturekit/capturing-screen-content-on-ios>
- **בורר המערכת:** `SCContentSharingPicker` הוא הבורר שמספקת מערכת ההפעלה; התיעוד מורה להימנע מיצירת בורר שיתוף עצמאי ולהשתמש ב־`shared`. לכן דרישת S1 „בבורר של iOS” חייבת להתבצע דרך בורר המערכת, לא תחליף מותאם.  
  <https://developer.apple.com/documentation/screencapturekit/sccontentsharingpicker>
- **מצבי רקע:** `screen-capture` מופיע כערך `UIBackgroundModes` ל־iOS/iPadOS/visionOS ומוגדר כ־„The app captures and streams screen content while in the background”.  
  <https://developer.apple.com/documentation/xcode/configuring-background-execution-modes> · <https://developer.apple.com/documentation/bundleresources/information-property-list/uibackgroundmodes>
- **הגדרות זרם:** `SCStreamConfiguration` חושף בין היתר `width`, `height`, `minimumFrameInterval`, `queueDepth`, וכן `capturesAudio`, `excludesCurrentProcessAudio`, `captureMicrophone`, `sampleRate`, `channelCount`. קיימות תכונות נפרדות לשמע יישום ולמיקרופון; אין להסיק מהן שהשמע או ההשהיה עומדים ב־S2 — הם נמדדים בניסוי.  
  <https://developer.apple.com/documentation/screencapturekit/scstreamconfiguration> · <https://developer.apple.com/documentation/screencapturekit/scstreamconfiguration/excludescurrentprocessaudio>
- **הרשאת הקלטת מסך:** המפתח `NSScreenCaptureUsageDescription` מתועד בתיעוד ScreenCaptureKit; אין לדפדף/להסיק עמוד עצמאי נפרד שלא נמצא. הערך חייב להופיע ב־Info pane/Xcode.  
  <https://developer.apple.com/documentation/screencapturekit>
- **ReplayKit (מסלול ישן):** `RPBroadcastSampleHandler` מסומן iOS 10.0–27.0 כ־Deprecated, „No longer supported”; `RPSystemBroadcastPickerView` מסומן iOS 12.0–27.0 כ־Deprecated עם ההמלצה „Use ScreenCaptureKit SCContentSharingPicker instead”; סקירת ReplayKit מציינת גם אי־תאימות עם תוכן `AVPlayer`. לכן ReplayKit אינו המסלול הראשי, ואין לבנות עליו הבטחת תאימות לעתיד.  
  <https://developer.apple.com/documentation/replaykit/rpbroadcastsamplehandler> · <https://developer.apple.com/documentation/replaykit/rpsystembroadcastpickerview> · <https://developer.apple.com/documentation/replaykit>

### 2.2 MediaDevice / AVSystemRouting — הרחבת מערכת חדשה ב־iOS 27 (מסלול נפרד)

תיעוד iOS 27 מתאר גם מסלול של הרחבת מכשיר מדיה שמוסיפה מקלט צד־שלישי לבורר מכשירי המדיה של המערכת. זה **אינו** אותו מסלול של אפליקציית השידור הראשית ב־S1/S2, אך חשוב להכירו לפני בחירת ארכיטקטורה:

- **Media Device Extension:** קונטיינר ההרחבה והאפליקציה המארחת חייבים את הזכות `com.apple.developer.media-device-extension`; דף הזכות מגדיר ערך של מזהי פרוטוקול בתחילית `media-device-protocol.` וקובע שאין להחזיק בה בעת זכויות מנוהלות אחרות, ושהאפליקציה המארחת נועדה אך ורק לאספקה והתקנה של ההרחבה. ההרחבה מממשת `MediaDeviceExtension`, מגלה מכשירים (למשל `NWBrowser`, Core Bluetooth או WiFiAware), ומדווחת עליהם למערכת.  
  <https://developer.apple.com/documentation/bundleresources/entitlements/com.apple.developer.media-device-extension> · <https://developer.apple.com/documentation/mediadevice/creating-a-media-device-extension>
- **שיקוף בזמן אמת:** מסלול `realtimeVideoStreaming` דורש גם `realtimeAudioStreaming`; ההרחבה צריכה לפרסם Audio Server Driver Plug-in עם סוג הובלה `kAudioDeviceTransportTypeRemoteScreen` לשיקוף מסך. לפי התיעוד, הווידאו מגיע דרך ScreenCaptureKit ומוצפן/מקודד ב־VideoToolbox, והאודיו דרך ה־plug-in וכלי AudioToolbox. נדרשים גם `NSScreenCaptureUsageDescription` ובקשת הרשאה לפני לכידה.  
  <https://developer.apple.com/documentation/mediadevice/creating-a-media-device-extension>
- **AVSystemRouting:** אפליקציות מדיה משתמשות ב־`AVSystemRouteController` ובאירועי מסלול כדי להעביר מדיה למכשיר מרוחק; מסמך הזרימה מתאר גילוי באמצעות הרחבה ודיווח למערכת, ובורר מכשירי מדיה שמפעיל `AVRoutePickerView`. המערכת שומרת מטמון מכשירים בדומה ל־AirPlay, ומעבירה פריימים להרחבה בעת שיקוף. התיעוד אינו מוכיח לבדו שהמכשיר יופיע במרכז הבקרה/בבורר השיקוף של iOS 27 — יש לבדוק זאת במכשיר אמיתי לפני כל טענה כזו.  
  <https://developer.apple.com/documentation/avsystemrouting> · <https://developer.apple.com/documentation/avsystemrouting/routing-and-streaming-media-to-remote-devices>

### 2.3 רשת מקומית, פרטיות והרשאות

- **TN3179:** פרטיות הרשת המקומית חלה מ־iOS 14; חיבור TCP יוצא לכתובת ברשת מקומית דורש הרשאת Local Network, והמערכת מציגה בקשה בפעם הראשונה. אם המשתמש דוחה, הפעולה נחסמת. יש להוסיף `NSLocalNetworkUsageDescription` ל־Info.plist; שירותי Bonjour דורשים גם `NSBonjourServices`; פעולות multicast/broadcast דורשות את הזכות `com.apple.developer.networking.multicast` (בחתימה אוטומטית דרך Capabilities; בפרופיל מנוהל נדרש אישור/הקצאה בהתאם לכללי Apple). חריגים גבוהים כמו AirPlay אינם דורשים הרשאת רשת מקומית מהאפליקציה, אך מסלול unicast ישיר מהאפליקציה דורש אותה.  
  <https://developer.apple.com/documentation/technotes/tn3179-understanding-local-network-privacy> · <https://developer.apple.com/documentation/bundleresources/information-property-list/nslocalnetworkusagedescription> · <https://developer.apple.com/documentation/bundleresources/information-property-list/nsbonjourservices>
- **Persistent Content Capture:** הזכות `com.apple.developer.persistent-content-capture` מתוארת עבור אפליקציות VNC שגישורן מקבל אישור Apple; אינה נדרשת ואינה נבקשת בניסוי הרגיל עם הבורר.  
  <https://developer.apple.com/documentation/bundleresources/entitlements/com.apple.developer.persistent-content-capture>
- **מסך מוגן ו־DRM:** לפי QA1970 ותיעוד `UIScreen.isCaptured`, תוכן וידאו מוצפן FairPlay אינו נכלל בלכידה/שיקוף ומוצג שחור, בעוד שאודיו עשוי להיכלל; אין לעקוף הגנה כזו. תיעוד „Protecting sensitive content when screen sharing and remote control are active” מתאר גם מצב צילום סצנה שמאפשר לאפליקציות להסתיר תוכן. הניסוי מתעד תצפית בלבד ואינו מנסה לעקוף.  
  <https://developer.apple.com/library/archive/qa/qa1970/_index.html> · <https://developer.apple.com/documentation/uikit/uiscreen/iscaptured> · <https://developer.apple.com/documentation/swiftui/protecting-sensitive-content-when-screen-sharing>

### 2.4 Xcode, מק ו־חתימה

- **דרישות Xcode 27:** לפי Xcode 27 Release Notes, Xcode 27 כולל Swift 6.4 ו־SDK ל־iOS 27 ומעלה, תומך בניפוי על מכשיר מ־iOS 17 ומעלה, **דורש Mac עם macOS Tahoe 26.6 ומעלה, ורק מותקן ורץ על Mac עם Apple silicon**. טבלת הדרישות הרשמית בעת הבדיקה מציגה את Xcode 27.3 (iOS 27.3, macOS Tahoe 26.6+, תמיכת מכשיר iOS 17+); יש לתעד את הגרסה המדויקת בפועל ולא להסתפק ב„Xcode 27”.  
  <https://developer.apple.com/documentation/xcode-release-notes/xcode-27-release-notes> · <https://developer.apple.com/xcode/system-requirements/>
- **חתימה למכשיר פיזי:** ב־Xcode > Settings > Apple Accounts מזינים חשבון Apple; ב־Signing & Capabilities בוחרים Team, Bundle Identifier ייחודי ו־Automatically manage signing. Xcode רושם את המכשיר ויוצר development provisioning profile; אפשר גם לנהל פרופיל פיתוח ידנית בחשבון המפתח.  
  <https://developer.apple.com/documentation/xcode/running-your-app-on-simulated-or-physical-devices> · <https://developer.apple.com/help/account/provisioning-profiles/create-a-development-provisioning-profile/>
- **Personal Team מול תוכנית מפתחים:** חשבון חינמי ללא חברות בתוכנית מפתחים מופיע כ־Personal Team; אפשר לרשום עד 10 App IDs ועד 3 מכשירים, אך אלה והפרופילים המאפשרים התקנה **פגים לאחר 7 ימים**, ונדרשים בנייה מחדש והתקנה מחדש לאחר מכן; מותר עד 3 אפליקציות במכשיר. יכולות זמינות תלויות בסוג החברות; יכולות מנוהלות (כמו multicast networking) דורשות הקצאה ואישור Apple לפני שהן נכנסות לפרופיל.  
  <https://developer.apple.com/help/account/basics/about-your-developer-account/> · <https://developer.apple.com/help/account/reference/supported-capabilities-ios/> · <https://developer.apple.com/help/account/reference/provisioning-with-managed-capabilities/>
- **בדיקת רשת בהפעלה ראשונה:** תיעוד Apple מציין שחברות חדשות (לאחר 6.6.2021) מחייבות בדיקת PPQ בעת הפעלה ראשונה של אפליקציות development/ad-hoc, ולכן נדרש חיבור אינטרנט לאימות התעודה (קיימים פרופילים אופליין ל־7 ימים). אין להניח שהרצה ראשונה תעבוד בלי אינטרנט; יש לתעד את מה שנצפה.  
  <https://developer.apple.com/help/account/provisioning-profiles/provisioning-profile-updates/>

### 2.5 Safari ב־iOS 27 ו־`getDisplayMedia()`: תאימות נצפית, לא הודעה רשמית

**מסקנה:** לפי נתוני תאימות ובדיקות משתמשים, `navigator.mediaDevices.getDisplayMedia()` קיים ב־Safari על iOS 27.0 ומעלה. עם זאת, **לא נמצא בתיעוד השחרור הרשמי של Apple או WebKit תיאור שמצהיר על התכונה כיכולת חדשה ב־iOS 27 או שמגדיר את היקפה**. אין להציג את התמיכה כהתחייבות רשמית של Apple, ואין להסיק ממנה על שיתוף מלא, רקע או שמע.

- **תיעוד רשמי של Safari 27:** `Safari 27 Release Notes` (יצא 14.9.2026, גרסה 27.0/build 20625.1.29) מאשר ש־Safari 27 זמין ב־iOS 27, iPadOS 27, visionOS 27 ו־macOS. תחת WebRTC מופיע תיקון ל־„screen sharing via getDisplayMedia() starting at extremely low quality and taking up to 30 seconds to become legible” (175425085), אך אין ברשימת הפיצ'רים החדשים סעיף על `getDisplayMedia` ב־iOS. גם `WebKit Features for Safari 27.0` (17.9.2026) ו־`WebKit Features for Safari 27.3` (14.12.2026) אינם מכריזים על התכונה ל־iOS ואינם מפרטים בורר, לשוניות, רקע או שמע.  
  <https://developer.apple.com/documentation/safari-release-notes/safari-27-release-notes> · <https://webkit.org/blog/18325/webkit-features-for-safari-27-0/> · <https://webkit.org/blog/18661/webkit-features-for-safari-27-3/>
- **היסטוריה שמזהירה מפני הסקת יתר:** ב־WebKit Bug 231455, „[iOS] Support getDisplayMedia”, הפניה סומנה כ־RESOLVED FIXED כבר ב־2021, אבל תגובות מ־2022–2023 דיווחו שהפונקציה עדיין לא זמינה ב־iOS 15.4 וב־Safari 16.5. לכן סגירת באג או קוד ב־WebKit אינם ראיה שהתכונה נשלחה במכשיר.  
  <https://bugs.webkit.org/show_bug.cgi?id=231455>
- **ראיית תאימות עדכנית:** ב־MDN browser-compat-data הערך `api.MediaDevices.getDisplayMedia.support.safari_ios` הוא `version_added: "27"`. ב־Issue #30654 (ספטמבר–אוקטובר 2026) משתמש דיווח שבדק באייפון אמיתי עם iOS 27.0: `getDisplayMedia({ video: true })` פתח את בורר שיתוף המסך של המערכת והחזיר `MediaStream` עם רצועת וידאו. תורם MDN אישר שבדיקת ה־collector עוברת ב־Safari iOS 27.0 דרך BrowserStack Live, והנתון תוקן ב־PR #30732. זו ראיית תאימות טובה, אך לא תיעוד רשמי של Apple.  
  <https://raw.githubusercontent.com/mdn/browser-compat-data/main/api/MediaDevices.json> · <https://github.com/mdn/browser-compat-data/issues/30654> · <https://github.com/mdn/browser-compat-data/pull/30732>
- **טבלאות תאימות:** Can I use מציג „Safari on iOS 27.0–27.2: Supported” ו־„27.3: Supported”, לעומת „לא נתמך” עד 26.7; Web Features Explorer מציג Safari on iOS 27 (שוחרר 14.9.2026). MDN עדיין מסמן את התכונה „Limited availability” ו־Baseline false מפני שדפדפנים ניידים אחרים אינם תומכים בה.  
  <https://caniuse.com/mdn-api_mediadevices_getdisplaymedia> · <https://web-platform-dx.github.io/web-features-explorer/features/screen-capture/>
- **היקף — לשונית מול מסך מלא:** התיעוד הרשמי אינו מפרט אילו מקורות הבורר של iOS מציע. דיווח הבדיקה ב־Issue #30654 מזכיר „system screen-sharing picker” וזרם עם רצועת וידאו, בלי לפרט אם יש לשוניות, חלונות או בחירת מסך מלא. ב־BCD האפשרויות `preferCurrentTab`, `selfBrowserSurface`, `surfaceSwitching`, `monitorTypeSurfaces`, `systemAudio`, `windowAudio` ו־`controller` מסומנות כלא נתמכות ב־Safari (וכך גם ב־iOS דרך mirror). לכן אין להניח תמיכה בלכידת לשונית או להסתמך על אפשרויות אלו, וצריך לדווח רק את `displaySurface` ש־Safari מחזיר בפועל.
- **היקף — רקע ומעבר יישומים:** לא נמצא תיעוד רשמי של Apple או WebKit שמבטיח ששיתוף המסך נמשך כשהדף או Safari ברקע או במעבר ליישום אחר. הדף בסעיף 7 מציג התראה שהדף הוסתר ואינו מסיק ממנה שהלכידה נמשכה. בדיקת רקע אמיתית נדרשת במכשיר ובניסוי S1/S2.
- **היקף — שמע:** ב־BCD `audio_capture_support` מסומן `false` ל־Safari (ומרוגם ל־iOS), ואין הודעת שחרור רשמית על שמע מערכת או שמע יישום בלכידת מסך ב־iOS 27. דף הניסוי מבקש `audio: false` בלבד, לא מבקש מיקרופון או מצלמה, ומדווח אם בכל זאת הופיעה רצועת שמע. אין להסיק תמיכת שמע מהצלחת הווידאו.

### 2.6 מסלול בלי Mac ו־AirPlay

- **מה אפשר בלי Mac:** דף ה־Safari בסעיף 7 הוא HTML/CSS/JS סטטי. אין בו build, אין תלות ב־Xcode או בחתימה, ואפשר להגיש אותו מכל אחסון סטטי קיים שמגיש HTTPS ולפתוח ב־Safari באייפון. זו אינה פריסה: המשימה הנוכחית אינה מעלה את הדף לאינטרנט או לשרת. לעומת זאת, **אפליקציית S1/S2 עדיין דורשת Mac עם Apple silicon, macOS Tahoe 26.6+ ו־Xcode 27** לפי סעיף 2.4; אי אפשר לבנות או לחתום אותה רק מאייפון.
- **HTTPS הכרחי:** ב־iPhone יש לפתוח את דף הניסוי בכתובת HTTPS. כתובת LAN רגילה ב־HTTP אינה הקשר מאובטח, ולכן `getDisplayMedia` לא ייחשב זמין. `localhost` נחשב הקשר מאובטח רק בדפדפן שרץ על אותו מכשיר.
- **AirPlay כאפשרות נפרדת:** ב־iOS אפשר לשקף את כל מסך האייפון בלי Mac דרך מרכז הבקרה: „שיקוף מסך” → Apple TV או טלוויזיה חכמה עם תמיכה ב־AirPlay, באותה רשת Wi‑Fi. לפי Apple Support, נדרשים מכשיר AirPlay תואם (Apple TV 4K/HD/דור 2–3, או טלוויזיה עם „Works with Apple AirPlay”) וחיבור לאותה רשת; אפשר לעצור דרך מרכז הבקרה או דרך ה־Apple TV Remote.  
  <https://support.apple.com/en-us/102661> · <https://support.apple.com/en-us/101611>
- **מה AirPlay לא מספק:** זו תכונת מערכת של iOS, לא מקלט AirPlay שבנינו. בפרויקט אין ראיה על דגמי הטלוויזיות או על תמיכת AirPlay (סעיף 3), ולכן אסור להניח שטלוויזיה קיימת תתמוך. AirPlay אינו מספק אישור אפליקציה, שליטה בשני הקצוות, בדיקת תקפות כל שנייה, עצירה מסודרת, הצפנה ישירה מאומתת או נתוני S2/QA10; תוכן מוגן עשוי להישאר שחור. אם הבעלים מאשר טלוויזיה תואמת, זהו מסלול בדיקה נפרד בלבד, לא הארכיטקטורה של S1/S2.

## 3. הערכת ארכיטקטורות לפי ראיות הפרויקט הקיימות בלבד

**מסקנה מראש:** **אין כיום ראיה בפרויקט המאשרת ארכיטקטורת שיקוף כלשהי כשמישה לשני הדגמים.** אין קוד מקלט, ספריית מדיה/WebRTC, בדיקת מפענח, בדיקת ABI של MIBOX4 או תמיכת AirPlay של הטלוויזיות. לכן המסלול הראשי הוא **מועמד לניסוי בלבד** עד שיושלמו S1–S2 ו־QA10 בשני הדגמים בנפרד.

| ארכיטקטורה | מה ידוע מראיות הפרויקט | תלות/חסם | הערכה |
|---|---|---|---|
| **AirPlay קיים בטלוויזיה / „שיקוף ממרכז הבקרה”** | SPEC מחייב לבדוק קודם תמיכת AirPlay בטלוויזיה ובידוד רשת; ראיות הפרויקט מכסות את הסטרימרים (`MIBOX4` ו־`LEAP-S1`) ואין בהן דגם טלוויזיה, תמיכת AirPlay או נתוני רשת. אפליקציית ScreenCaptureKit/WebRTC אינה מקלט AirPlay. | בעל המוצר מאשר דגמי טלוויזיה, תמיכת AirPlay ורשת; אחרת נדרש ניסוי נפרד במקלט בעל רישיון (כולל בדיקת שיהוי, רישוי, תוכן מוגן ואי־העברת תוכן החוצה). | **לא ישים מהראיות הקיימות;** חסום עד מידע בעלים. |
| **מסלול ראשי מוצע לניסוי: אפליקציית iOS עם ScreenCaptureKit + תיאום שרת + מקלט ב־Android TV** | ראיות קיימות: MIBOX4 — Android 9 API 28, קושחה PI.3933, 2GB RAM, ממשק 1080p, Amlogic S905X (PROJECT_BRIEF); LEAP-S1 — Android 14 API 34, 2GB RAM, **ABI 32 ביט**, פלט 4K וממשק 1080p. הבנייה minSdk 28 target 34; במניפסט הנוכחי יש הרשאות INTERNET, ACCESS_NETWORK_STATE, RECEIVE_BOOT_COMPLETED, REQUEST_INSTALL_PACKAGES ו־POST_NOTIFICATIONS (בנוסף ל־PACKAGE_USAGE_STATS ו־KILL_BACKGROUND_PROCESSES), service לעדכונים `UpdateJobService` (JobService מוגן ב־`BIND_JOB_SERVICE`) ו־receiver לתוצאת התקנה `UpdateInstallResultReceiver` (לא exported); אין הרשאת מיקרופון/מצלמה/הקלטת מסך ואין רכיב מקלט או שיקוף מדיה. נתוני probe קיימים: PSS כ־37.6 MiB ב־LEAP-S1 וכ־22.1 MiB ב־MIBOX4, ושער <5% פריימים איטיים עדיין לא הושג (הם probes, לא 1.1 production). **ABI של MIBOX4 אינו מתועד בראיות הקיימות.** | נדרשים: iOS 27.x, Xcode 27 על Mac Apple silicon עם macOS Tahoe 26.6+, חתימה ותוקף פרופיל; מקלט Android TV שלא יטען את רכיב המדיה בעליית Home ויעמוד ב־2GB/בפלט; תמיכה ב־armeabi-v7a בדגם LEAP-S1 (ואימות ABI/טעינה ב־MIBOX4); תיאום שרת ותקפות כל שנייה; מדיה מוצפנת ישירה ברשת הביתית ללא ממסר ציבורי וללא העברת תוכן לחוץ; בדיקות S2/QA10 בשני הדגמים. | **מועמד ראשי לניסוי, לא מאושר כישים.** אין להסיק ש־WebRTC או MediaCodec או כל ספרייה נתמכים ב־ARM32 בלי בדיקה; שני מסלולי מימוש אפשריים — WebRTC עם תמיכת armeabi-v7a, או MediaCodec/pipeline מותאם עם הצפנה — שניהם חסרי ראיה בפרויקט. אפשרות של מקלט נפרד שמופעל לפי דרישה עשויה למנוע פגיעה ב־Home וב־PSS, אך דורשת החלטת בעלים לגבי התקנה/עדכון/חוויית משתמש. |
| **MediaDevice extension (iOS 27) + מקלט TV** | תיעוד Apple מאשר API קיים ב־iOS 27 להרחבת מכשיר מדיה ולשיקוף בזמן אמת, אך אין בפרויקט שום קוד/בדיקה; דורש אפליקציית קונטיינר נפרדת ש„תכליתה היחידה” אספקת ההרחבה, זכות `com.apple.developer.media-device-extension`, הרחבת MediaDevice ו־Audio Server Driver Plug-in. | תלוי באותה בעיית מקלט TV/ABI/רשת; בנוסף הרשאות מיוחדות, מורכבות אודיו ו־iOS, והצורך לאמת הופעה בפועל בבורר/במרכז הבקרה. | **מסלול עתידי נפרד לבדיקה;** אינו מחליף את ניסוי S1/S2 ואינו מתוכנן כאן. |
| **דף QR בדפדפן** | לפי SPEC משמש לצימוד ולקבצים; אין הבטחת שיקוף מערכתי. | אינו מספק לכידת מסך מערכתית/מעבר יישומים/שמע יישום לפי S2. | **לא ארכיטקטורת שיקוף ל־S1/S2.** |
| **דף ניסוי יכולת Safari סטטי (iOS 27, `getDisplayMedia`)** | ראיות תאימות (BCD/Can I use/Web Features Explorer) מראות תמיכה ב־Safari on iOS 27.0+, אך אין הודעה רשמית של Apple/WebKit ואין ראיה על היקף הבורר, רקע או שמע; ראו סעיפים 2.5–2.6 וסעיף 7. הדף בודק הקשר מאובטח, זמינות API, תצוגה מקומית וניקוי, בלי הקלטה/שמירה/רשת/מיקרופון/מצלמה. | אינו מספק תיאום, אישור בשני קצוות, מדיה מוצפנת, שמע יישום, מדדי S2 או התנהגות רקע מובטחת; אינו מקבל AirPlay. | **כלי איסוף ראיה ראשונית בלבד, לא ארכיטקטורת שיקוף;** דורש אימות במכשיר אמיתי לפני הסתמכות. |
| **ReplayKit** | מתועד כ־Deprecated/„No longer supported” ב־iOS 27; SPEC מייעד בדיקת תאימות עתידית למכשירים ישנים בלבד. | אינו מסלול ראשי ב־iOS 27; אין להסתמך עליו. | **לא ראשי;** בדיקה עתידית בלבד אם יוחלט במפורש. |

**מגבלות תכנון שנשארות בתוקף:** אין root, ADB קבוע, שירות ענן ציבורי, ממסר חיצוני או עקיפת DRM; אין להעביר תוכן לשרת חיצוני (QA10); יש לבדוק את שני הדגמים בנפרד; אין לפרסם יכולת לפני מדידה. אם הרשת מבודדת לקוחות ואין נתיב ישיר בין הטלפון למקלט, הניסוי נעצר בהסבר; אין ליצור מסלול עקיף ללא אישור ועדכון מפרט.

## 4. תלויות בעלים והחלטות נדרשות

1. **סביבת iOS ומק:** לאשר את דגם ה־iPhone, גרסת המשנה המדויקת של iOS 27, Mac עם Apple silicon ו־macOS Tahoe 26.6+, גרסת Xcode 27.x מדויקת, וחשבון/צוות חתימה. להחליט אם Personal Team (תפוגה כל 7 ימים, עד 3 מכשירים/10 App IDs) מספיק לניסוי או נדרשת חברות בתוכנית מפתחים; לבדוק שהפרופיל כולל את היכולות הנדרשות (Background Modes, רשת מקומית, multicast אם נבחר; MediaDevice entitlement אם נבחר מסלול ההרחבה). לא לשמור Apple ID, Team ID, UDID, תעודות או מפתחות במאגר.
2. **טלוויזיות ורשת ביתית:** לאשר דגמי טלוויזיה ותמיכת AirPlay (למסלול מרכז הבקרה), שהטלפון והמקלט נמצאים באותה רשת ביתית מורשית ושאין בידוד לקוחות/חסימת נתיב ישיר; לאשר את מיקום מתאם השרת לבדיקת תקפות ועצירה. אם קיים בידוד—לעצור, לא להקים ממסר ציבורי.
3. **מקלט Android TV:** אין היום רכיב מקלט בפרויקט. הבעלים צריך לאשר מימוש/אב־טיפוס נפרד לניסוי או לבחור ספק/ספרייה; לפני בחירה יש לאמת תמיכת armeabi-v7a (חובה ל־LEAP-S1) ואת ה־ABI של MIBOX4, זיכרון/ביצועים ב־2GB, אי־טעינה ב־Home, וכן החלטה אם המקלט נפרד (אפליקציה/מודול שמופעל לפי דרישה) או בתוך מסך. כל אפשרות כזו משנה התקנה/עדכון/חוויית משתמש ודורשת אישור.
4. **מסלול מערכת מול מסלול אפליקציה:** להחליט אם הניסוי נשאר במסלול S1/S2 (ScreenCaptureKit + בורר התוכן של המערכת) או שנפתח בנפרד מסלול MediaDevice extension. מסלול ההרחבה דורש קונטיינר נפרד, זכות מיוחדת ו־Audio Server Driver Plug-in; אינו נכלל בניסוי המוצע כאן.
5. **תוכן מוגן ותמיכה חלקית:** לאשר שמסך מוגן שחור/מוסתר הוא מגבלה מתועדת ולא יעד לעקיפה; לאשר אם 540p מצטבר כ־PARTIAL או נעצר, ושאין פרסום יכולת שלא נבדקה. מצלמה בלבד אינה בניסוי.
6. **ראיות ופרטיות:** לאשר חלון בדיקה, מחיקת תוכן בדיקה לאחר מכן, ושמירת רשומות מדידה ללא תוכן אישי, מזהי מכשיר, כתובות רשת או סודות. בפועל יש להריץ רק תוכן סינתטי מתויג.

## 5. תוכנית ניסוי מעשית (Runbook)

### 5.1 לפני שמתחילים

- אשרו את SPEC, את חלון הניסוי ואת התלויות בסעיף 4. **אין במסמך זה אישור להפעיל מכשיר, להתקין, לשנות שירות או לפתוח רשת.**
- ודאו שקיימים רכיבי ניסוי מאושרים: אפליקציית iOS שנבנתה וחתומה, מקלט TV שתואם את שני הדגמים, ומתאם שרת מאושר. אם חסר אחד מהם—זהו חסם; אין „לסיים” ניסוי עם כלי סינתטי.
- בדקו ב־Info.plist/entitlements של אפליקציית iOS: `NSScreenCaptureUsageDescription`, `NSLocalNetworkUsageDescription`, Background Modes בהתאם לאופן הלכידה; אם משתמשים ב־Bonjour/multicast, גם `NSBonjourServices` והזכות המתאימה. ודאו שאין שימוש בהקלטה, מיקרופון, מצלמה או ספריית תמונות כברירת מחדל.
- הפעילו את בדיקת התוכן הסינתטי בלבד: דפוס בדיקה עם שעון/מונה פריימים וצליל בדיקה מתוזמן; אין תוכן אישי, התראות, תמונות משפחה או סיסמאות. השתמשו במכשיר/חשבון בדיקה נקי ככל האפשר.
- ודאו שהנתיב הוא ישיר ברשת הביתית ומוצפן, בלי STUN/TURN ציבורי, בלי ממסר חיצוני ובלי העברת תוכן לשרת חוץ. תעדו כיצד נבדק שאין העברה כזו, בלי לשמור לוגים עם תוכן אישי.

### 5.2 בדיקת כלים סינתטית (בטוחה כיום, ללא מכשיר)

```sh
python3 scripts/mirroring-trial/generate_synthetic.py \
  --model MIBOX4 --profile 720p30 --seed 1 \
  --out /tmp/opencode/synthetic-mibox4.json
python3 scripts/mirroring-trial/analyze.py /tmp/opencode/synthetic-mibox4.json
python3 -m unittest discover -s scripts/mirroring-trial/tests -v
node --test scripts/mirroring-trial/safari/tests/core.test.mjs
```

בדיקה זו מאמתת רק את הכלי והבדיקות. פלט `PASS` של קובץ סינטטי **אינו** ראיה ל־QA10, ל־iOS, ל־ABI או למכשיר, ואסור לצרפו כדוח מכשיר. הכלי אינו לוכד מסך, אינו מודד פיזית ואינו מחובר לרשת. בדיקות ה־Node של דף ה־Safari משתמשות ברצועות מדומות בלבד, אינן פותחות דפדפן ואינן ראיה למכשיר או ל־iOS.

### 5.3 הרצה לכל דגם בנפרד (MIBOX4 ואז LEAP-S1, או לפי החלטת הבעלים)

יש לבצע ריצה נפרדת ועצמאית לכל דגם. בכל שלב לתעד דגם, קושחה, גרסת אפליקציה/חתימה, סביבת iOS/Xcode/חתימה, הרשאות, תוצאה בפועל ומשך.

1. **בסיס ו־S1 — זיהוי, אישור ועצירה:**
   - ודאו תחילה שמסך הבית והשלט המקומי עובדים כרגיל גם בלי המקלט/בלי השרת; אין לטעון רכיב מדיה ב־Home כברירת מחדל.
   - בחרו יעד אחד; אשרו בטלוויזיה ובבורר התוכן של iOS; ודאו חיווי בשני הקצוות. עצרו פעם מהטלוויזיה ופעם מ־iOS; ודאו שהשידור הסתיים בשני הצדדים ושאין חידוש אוטומטי.
   - בדקו נעילה, ביטול הרשאת הקלטת מסך או רשת מקומית, ניתוק מדיה וניתוק השרת בלבד. בכל מקרה: הפריים מנוקה והשידור מסתיים בתוך ≤5 שניות. בדקו שתקפות מול השרת נבדקת בפער ≤1 שנייה, ושני הקצוות עוצרים עצמאית תוך ≤5 שניות ללא אישור גם כשמדיה ישירה ממשיכה לזרום. תעדו זמנים מדודים בפועל.
   - תעדו שהמדיה עוברת ישירות ומוצפנת ברשת הביתית ושלא הועבר תוכן לשרת חיצוני (QA10). אם אין ראיה—השדה נשאר חסר והכלי יחזיר `INSUFFICIENT`.
2. **S2 — מדידה בת 20 דקות:**
   - הפעילו תוכן סינתטי 720p30 למשך 20 דקות מלאות; במהלך הריצה בצעו מעבר בין שתי אפליקציות בדיקה, סיבוב אופקי ואנכי ובדיקת שמע יישום. תעדו כל תרחיש כ־boolean מפורש.
   - **פריים ראשון:** מדדו מזמן אישור האישור (לפי פרוטוקול אחד עקבי—אישור הבורר/הטלוויזיה) עד הפריים הראשון המוצג בטלוויזיה; היעד ≤5000 מ״ש.
   - **שיהוי מקצה לקצה:** השתמשו בצילום מסונכרן של שני המסכים עם שעון אלפיות או סמן זמן סינתטי המופיע בשניהם; דגמו לפחות 60 מדידות פרוסות על 20 הדקות (למשל כל 20 שניות). הכלי מחשב p95 לפי nearest-rank: הערך ה־`ceil(0.95·n)` בסדר עולה; היעד ≤350 מ״ש.
   - **פער שמע:** השתמשו בצליל/קליק מתוזמן עם זמן ידוע ומדדו את ההפרש בין האודיו המיוצר להצגה בטלוויזיה; דגמו לפחות 60 מדידות; היעד `max |offset| ≤ 120ms`. אין להמציא ערכים; אם לא נמדד—השדה חסר.
   - אם 720p30 נכשל או חורג: תעדו `FAIL`; אפשר לנסות 540p30 (960×540, 30fps). גם אם כל המדדים עומדים ב־540p, הכלי מחזיר `PARTIAL` בלבד, לא עמידה מלאה ב־S2. אין לטעון תמיכה שלא נבדקה.
   - **תוכן מוגן:** תצפית אופציונלית בלבד (`protected_content_observation`, ברירת מחדל `not_tested`). מסך שחור/מוסתר הוא מגבלה צפויה; אין לנסות לעקוף. אין שידור מצלמה בלבד בניסוי.
3. **QA10 — ניתוקים ויציאות בשני הצדדים:**
   - עבור כל דגם בנפרד: בדקו שיקוף תקין, מעבר יישום, ניתוק השרת בלבד, ניתוק המדיה ויציאה גם מ־iOS וגם מהטלוויזיה. ודאו ניקוי/סיום בתוך 5 שניות לפי S1, חיווי נכון, ואין העברת תוכן לשרת חיצוני. תעדו את ארבעת השדות ב־`qa10` ואת תרחישי S2.
4. **ניתוח וסגירה:**
   - מלאו רשומת JSON אחת לכל דגם לפי הסכמה ב־[README](../../scripts/mirroring-trial/README.md), בלי סודות/מזהים/כתובות/תוכן אישי. הריצו:
     ```sh
     python3 scripts/mirroring-trial/analyze.py path/to/real-record-MIBOX4.json
     python3 scripts/mirroring-trial/analyze.py path/to/real-record-LEAP-S1.json
     ```
   - דרוש `PASS` בשני הדגמים, ובנפרד. `PARTIAL`, `FAIL` או `INSUFFICIENT` אינם עמידה ב־S2/QA10. קוד יציאה 0 בלבד הוא PASS; 1 FAIL; 2 INSUFFICIENT/קלט פגום; 3 PARTIAL.
   - שמרו רק ראיות מאושרות, מחקו תוכן בדיקה מהמכשירים בסיום, וסגרו את סביבת הניסוי בהתאם לאישור. שום תמיכה לא תפורסם לפני מדידה מלאה.

### 5.4 תנאי עצירה

עצרו מיד ותעדו `FAIL`/`INSUFFICIENT` אם: נדרשת עקיפת DRM או שינוי הגנת מערכת; הועבר תוכן מחוץ לרשת הביתית או הופעל ממסר ציבורי; נדרשים הקלטה/מיקרופון/מצלמה בלי אישור; נחשפו סודות או תוכן אישי; לא קיים מקלט תומך ABI/זיכרון בדגם; חסרים Xcode/חתימה/הרשאה; פגע השידור ב־Home/בשלט; או שלא נמדדו כל שדות S1/S2/QA10. אין „להשלים” נתון חסר בניחוש.

## 6. כלי synthetic וניתוח אופליין

הכלים נמצאים תחת [`scripts/mirroring-trial/`](../../scripts/mirroring-trial/README.md):

- [`generate_synthetic.py`](../../scripts/mirroring-trial/generate_synthetic.py): **מקור תזמון סינתטי דטרמיניסטי**—מייצר רשומת JSON עם דגימות שיהוי/פער שמע ותרחישים (`pass`, `fail-latency`, `fail-audio`, `fail-first-frame`, `fail-cleanup`, `fail-duration`, `insufficient-samples`) ותמיד מסמן `"synthetic": true` ואזהרה. אינו יוצר וידאו/אודיו ואינו מדמה מכשיר.
- [`analyze.py`](../../scripts/mirroring-trial/analyze.py): מנתח רשומה אחת, אופליין, fail-closed. מחזיר JSON עם `verdict`, `evidence_kind`, מטריקות, רשימת בדיקות, כשלים וחוסרים. רשומה סינתטית מסומנת במפורש `SYNTHETIC — NOT DEVICE EVIDENCE`; רשומה מוצהרת אמיתית מסומנת `REAL-CAPTURE DECLARED — NOT AUTHENTICATED BY TOOL` (הכלי אינו מאמת לכידה/רשת/חוסר העברה).
- [`tests/test_trial.py`](../../scripts/mirroring-trial/tests/test_trial.py): בדיקות יחידה ו־CLI על נתונים סינתטיים בלבד.

**ספי SPEC שהכלי אוכף:** משך ≥1,200,000 מ״ש; פריים ראשון ≤5000 מ״ש; p95 שיהוי ≤350 מ״ש; `max |audio offset| ≤ 120` מ״ש; פער בדיקת תקפות ≤1000 מ״ש; ניקוי אחרי אובדן שרת/מדיה/נעילה/ביטול הרשאה ≤5000 מ״ש; 720p30 = 1280×720 ב־30fps; 540p30 = 960×540 ויכול רק `PARTIAL`; כל תרחישי S1/S2/QA10 נדרשים `true`; אין הקלטה/מיקרופון/מצלמה/העברה חיצונית, מדיה ישירה מוצפנת ברשת הביתית, אין חידוש אוטומטי.

**מגיני ראיה מקומיים (מעבר ל־SPEC, מוצהרים במסמך):** לפחות 60 דגימות שיהוי ו־60 דגימות פער שמע; `measured_fps ≥ 29.5`. שדה חסר, טיפוס שגוי, דגימה קצרה, ערך לא סופי או סעיף חסר מחזירים `INSUFFICIENT`/`FAIL`, לא PASS. קדימות: `FAIL` > `INSUFFICIENT` > `PARTIAL` > `PASS`.

**אימות שבוצע בסבב זה:** הרצת `python3 -m unittest discover -s scripts/mirroring-trial/tests -v` עברה במלואה (בדיקות סינתטיות בלבד, ללא JVM/בנייה/מכשיר/ADB/שירותים/סודות/commits). יש להריץ מחדש בעת שינוי הקוד או הספים.

## 7. דף ניסוי יכולת Safari ב־iOS 27 (סטטי, ללא Mac וללא פריסה)

**מה זה:** דף עברי RTL סטטי ועצמאי [`scripts/mirroring-trial/safari/`](../../scripts/mirroring-trial/safari/README.md), שנועד לבדוק רק אם `getDisplayMedia()` זמין בהקשר מאובטח באייפון עם iOS 27, ולהציג תצוגה מקדימה מקומית עם דיווח שמרני. הוא **לא** ארכיטקטורת שיקוף, לא מחליף את S1/S2/QA10, δεν מקבל AirPlay ואינו מחובר לשרת או לפרודקשן.

- **קבצים:** [`index.html`](../../scripts/mirroring-trial/safari/index.html) (ממשק, CSP, הצהרת הסכמה, `<video playsinline muted>`), [`styles.css`](../../scripts/mirroring-trial/safari/styles.css) (RTL, מסך צר, יעדי מגע), [`core.mjs`](../../scripts/mirroring-trial/safari/core.mjs) (זיהוי יכולות, קריאת דיווח, עצירה וניקוי), [`main.mjs`](../../scripts/mirroring-trial/safari/main.mjs) (חיבור לחיצה בלבד), ו־[`tests/core.test.mjs`](../../scripts/mirroring-trial/safari/tests/core.test.mjs).
- **הסכמה ומחווה מפורשת:** אין הפעלה אוטומטית. `getDisplayMedia({ video: true, audio: false })` נקרא רק בתוך handler של לחיצה על «התחל בדיקה», אחרי סימון תיבת הסכמה. ביטול הבורר אינו מייצר לכידה. אין `getUserMedia`, מיקרופון או מצלמה.
- **פרטיות ושמירה:** אין `localStorage`, `sessionStorage`, `IndexedDB`, cookies, Cache API או העתקה. אין רשת מהדף: ה־CSP חוסם `default-src 'none'` ו־`connect-src 'none'`, ואין נכסים או קישורים חיצוניים. קבצי הדף עצמם נטענים מהמארח הסטטי. רענון הדף מוחק את התוצאות.
- **תצוגה וניקוי:** הזרם מוצג רק ב־`<video>` מקומי עם `srcObject`. «עצור שיתוף» עוצר את כל הרצועות ומנתק את הזרם. אירוע `ended` של כל רצועה מפעיל את אותו ניקוי, כך שגם עצירה מבקרת המערכת מנקה את הפריים ואת כפתור העצירה.
- **דיווח שמרני:** `displaySurface` מוצג רק אם `track.getSettings()` דיווח אותו; ערך חסר מוצג כ„לא דווח” ואינו מומר ל־`monitor`. ממדים מוצגים מ־`getSettings()` אם דווחו, אחרת מ־metadata של הווידאו, אחרת „לא דווח”. קצב פריימים מוצג רק אם דווח. שמע מדווח כלא התבקש; רצועת שמע חריגה תיספר ותיעצר עם סיום השיתוף. תצפית הרקע סופרת רק הסתרות דף ואינה טוענת שהשיתוף נמשך ברקע.
- **בדיקות מקומיות שבוצעו:** `rtk node --test scripts/mirroring-trial/safari/tests/core.test.mjs` עבר עם 12 בדיקות (Node 24.22.3). הבדיקות משתמשות ברצועות ווידאו ושמע מדומות, בודקות זיהוי יכולות, אי־הסקת `displaySurface`, ממדים, שמע, עצירה ידנית, ניקוי אחרי `ended`, דחיית זרם בלי וידאו, וסורקות שה־HTML/JS/CSS אינם כוללים קריאות רשת/אחסון/הקלטה/מצלמה/מיקרופון. **לא בוצעה בדיקת דפדפן, אוטומציית דפדפן או בדיקת מכשיר, ולא בוצעה פריסה.**
- **מסלול בלי Mac:** מעלים את התיקייה הסטטית לאחסון קיים שמגיש HTTPS (או מגישים אותה אחרת בהקשר מאובטח), ופותחים ב־Safari באייפון. אין צורך ב־Mac, Xcode או חתימה עבור הדף הזה, אבל **אין בכך כדי להסיר את דרישת ה־Mac/Xcode 27 מאפליקציית S1/S2** (סעיף 2.4). אין לפתוח את הדף דרך `http://<LAN-IP>`; ב־iPhone נדרש HTTPS. `localhost` הוא הקשר מאובטח רק על אותו מכשיר.
- **AirPlay:** אפשרות נפרדת היא שיקוף מערכת מ„מרכז הבקרה” → „שיקוף מסך” ל־Apple TV או טלוויזיה עם AirPlay באותה רשת Wi‑Fi, בלי Mac (סעיף 2.6). היא תלויה בתמיכת הטלוויזיה שלא אומתה בפרויקט, אינה מקלט AirPlay שבנינו, ואינה מספקת אישור/שליטה/תקפות/הצפנה/מדדי S2; תוכן מוגן עשוי להיות שחור.
- **מגבלות מדויקות:** הדף אינו מודד שיהוי, fps, איכות, סנכרון שמע או 20 דקות יציבות; אינו קובע אם הבורר מציע לשונית, חלון או מסך מלא; אינו מבטיח המשך ברקע; אינו בודק שמע; אינו עוקף DRM או מסך מוגן; ואינו מהווה אישור לפרודקשן. כל תוצאה חייבת להירשם ידנית ממכשיר אמיתי, בלי תוכן אישי, לפני הסתמכות.
