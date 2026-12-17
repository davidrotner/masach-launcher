# חלופות AirPlay לשיקוף ממסך האייפון

**עודכן:** 16.12.2026 · **סטטוס:** מחקר בלבד. לא בוצעה התקנה, בדיקת מכשיר או רשת, פנייה לספק, הרצת כלי AirPlay, שינוי ייצור, commit או האצלה. כל המקורות הציבוריים נבדקו בתאריך זה; מקור פרויקטי מסומן במפורש.

## 1. התשובה בקצרה

- **מסלול 3.0 המנוהל של מסך:** AirPlay אינו מחליף את S1/S2/QA10. הוא לא מספק אישור בטלוויזיה, בדיקת תוקף כל שנייה מה־hub, ניתוק תוך 5 שניות בנעילה/ביטול הרשאה/אובדן קשר או רישום פעולה. לכן מותר להציג אותו רק כ**גיבוי מערכתי חיצוני אופציונלי**, לא כיכולת של מסך 3.0.
- **אם הטלוויזיה עצמה תומכת ב־AirPlay:** זו החלופה הזולה והפשוטה. שיקוף ממרכז הבקרה ישירות לטלוויזיה, בלי Mac, בלי התקנת אפליקציה באייפון ובלי סטרימר נוסף. בראיות הפרויקט אין דגם טלוויזיה או אישור AirPlay, ולכן זה חסום עד שהבעלים ימסור את הדגם ויאמת תמיכה רשמית.
- **אם הטלוויזיה לא תומכת ב־AirPlay:** Apple TV 4K ב־HDMI הוא המסלול המקורי היחיד עם תמיכת Apple מלאה, בלי Mac ובלי התקנה באייפון. הוא עולה 299 דולר בארה״ב לפי Apple, בתוספת כבל HDMI, ודורש כניסת HDMI פנויה. גם הוא נשאר מקור נפרד מחוץ למסך 3.0.
- **על הסטרימרים LEAP-S1 ו־MIBOX4:** לא נמצא SDK או רישיון ציבורי למקלט AirPlay video לאפליקציית Android TV. האפשרויות הקיימות הן אפליקציות צד־שלישי סגורות, או מקלט קוד פתוח מבוסס UxPlay שמיישם את פרוטוקול AirPlay Legacy. אין ראיה שהן עובדות על שני הדגמים האלה או על iOS 27, ואף אחת מהן לא מספקת את דרישות הניהול של 3.0.
- **Tailscale אינו מחליף רשת מקומית לגילוי AirPlay.** Tailscale מדווח רשמית על השלכת חבילות multicast, ו־AirPlay נשען על Bonjour/mDNS באותה תת־רשת. בראיות הפרויקט האייפון מחובר ל־Tailscale והטלוויזיות לא דווחו בו. מסלול AirPlay ייבדק ברשת הביתית בלבד.

## 2. מה כבר ידוע מהפרויקט

| רכיב | ראיה קיימת | מה חסר |
|---|---|---|
| LEAP-S1 | Android 14, API 34, 2GB RAM, ABI 32 סיביות `armeabi-v7a` חובה, ממשק 1080p ופלט 4K, PSS probe כ־37.6 MiB | אימות AirPlay, דקודר, זיכרון בזמן שיקוף, יציבות 20 דקות |
| MIBOX4 | Android 9, API 28, קושחה PI.3933, Amlogic S905X, 2GB RAM, 1080p, PSS probe כ־22.1 MiB | **ABI של MIBOX4 אינו מתועד בראיות הפרויקט** ואסור להניח אותו |
| מסך | מינימום API 28, יעד API 34, ליבת MIT, בלי root, בלי ADB קבוע, בלי שירות ענן ציבורי, בלי עקיפת DRM | אין רכיב מקלט AirPlay, הרשאת שיקוף או שירות מדיה |
| S1/S2/QA10 | [SPEC §8–§9](SPEC.md#mirror), [MIRRORING-TRIAL](MIRRORING-TRIAL.md) | אין מדידה בשני הדגמים; המסלול המרכזי דורש Mac עם Xcode 27, ודף Safari ל־iOS 27 הוא ניסוי וידאו בלי שמע או רקע מובטחים |

עיקרון הפרדה: מקלט AirPlay נפרד הוא אפליקציה או מכשיר חיצוני. אסור שיידחף ל־Home, לתקציב הזיכרון או למניפסט של מסך, ואסור להעתיק קוד GPL לתוך ליבת MIT.

## 3. מה AirPlay ממרכז הבקרה נותן ומה הוא לא נותן

לפי Apple, שיקוף ממרכז הבקרה פועל לאייפון עם Apple TV, טלוויזיה תואמת AirPlay או Mac באותה רשת Wi-Fi. אפשר לדרוש קוד AirPlay שמופיע על המסך. שיקוף AirPlay הוא תכונת מערכת של iOS ומשקף את מסך המכשיר, ולכן מעבר בין אפליקציות באייפון אמור להיכלל בו, שלא כמו לכידת דף Safari או יישום בודד.

מה שכן מגביל:

- **תוכן מוגן ואפליקציות:** Apple מציינת שכמה אפליקציות וידאו אינן תומכות ב־AirPlay. תוכן DRM מוגן עשוי להישאר שחור או לא לנגן; אין לעקוף זאת. אי אפשר להבטיח שכל אפליקציה תעביר וידאו ושמע.
- **שמע יישום:** AirPlay משקף בדרך כלל גם שמע, אבל אין מקור רשמי שמבטיח שכל אפליקציה, סגנון שמע או מצב שקט יעמדו בפער 120 מ״ש של S2. צריך מדידה באייפון ובגרסת iOS המדויקת.
- **נעילה וניתוק:** התיעוד הרשמי אינו מגדיר ניקוי פריים בתוך 5 שניות בנעילת אייפון או באובדן קשר. עצירה רגילה נעשית ממרכז הבקרה או מהשלט של Apple TV; אין hook ל־Masach hub.
- **אימות:** Apple מציינת הצפנת AES, קוד חד־פעמי או אימות מכשיר ב־Apple TV, והגנה מפני השתלטות על שידור. אלה בקרות של אקוסיסטם AirPlay, לא צימוד חדר והרשאה של מסך.
- **גילוי:** לפי Apple, Bonjour משתמש ב־multicast ומפרסם `_airplay._tcp` ו־`_raop._tcp`; לרוב הוא לא מנותב בין תת־רשתות, והמכשירים צריכים להיות באותה תת־רשת. BLE ו�-peer-to-peer מוגדרים ל־Apple TV פיזי, לא לאפליקציית Android TV כללית.

## 4. הערכה לפי אפשרות

| אפשרות | התאמה לדגמים | רישוי | מחיר | פרטיות | סטטוס מעשי |
|---|---|---|---|---|---|
| **AirPlay מובנה בטלוויזיה** | רק אם דגם הטלוויזיה ברשימת „Works with Apple AirPlay”. לפי Sony, כל דגמי Google TV שלה וחלק מדגמי Android TV תומכים ב־AirPlay 2 מובנה; אין ראיה לדגם הטלוויזיה של הבעלים | תמיכה מקורית של יצרן הטלוויזיה | 0 אם כבר קיימת | הצפנת AirPlay של Apple, מקומי ברשת; תלוי מדיניות הטלוויזיה | **הכי סביר כגיבוי חיצוני**, אם הדגם מאשר; חסום עד מידע בעלים |
| **Apple TV 4K ב־HDMI** | עובד עם כל מסך HDMI, לא תלוי ב־Android של הסטרימרים | חומרה ותוכנה מקוריות של Apple | 299 דולר אמריקאי לפי Apple, כבל HDMI בנפרד; מחיר ישראל לא נבדק | אקוסיסטם Apple, קוד AirPlay, הצפנה; טלוויזיה מקבלת HDMI | **גיבוי חיצוני אמין**, אבל מכשיר נוסף, מקור נפרד ולא מנוהל ב־3.0 |
| **jqssun/android-airplay-server** (UxPlay + JNI) | Android 7+ (`minSdk 23`), ABIs `arm64-v8a`, `armeabi-v7a`, `x86_64`; מתאים מבחינת ABI ל־LEAP-S1, אבל **לא נבדק** על LEAP-S1 או MIBOX4 | GPL-3.0; אינו מסונכרן עם Apple ואינו מוצהר כמאושר; מבוסס פרוטוקול Legacy | קוד חינם; עלות זמן ובנייה | קוד פתוח ניתן לביקורת; מקומי באותה תת־רשת; PIN אופציונלי (ברירת המחדל של UxPlay ללא PIN אם לא הופעל) | **מועמד לניסוי נפרד בלבד**; DRM לא נתמך, iOS 27 לא אומת, בלי ניהול 3.0 |
| **billsweg/android-tv-airplay-receiver** | פורק של jqssun שבונה `armeabi-v7a` ל־Android 6+; נבדק לפי המחבר רק על Xiaomi Mi TV Stick 4K עם Android 11 | GPL-3.0; debug-signed | חינם | כמו jqssun, אבל APK צד־שלישי בלי חתימת הפצה | לא להוסיף כשכבת ייצור; הוכחה שהתאמת ARM32 אפשרית, לא ראיה לשני הדגמים |
| **AirScreen** (Ionitech) | Google Play: Android 4.2+, אך האפליקציה מצהירה שכמה דגמי Android TV אינם נתמכים במלואם; אין ראיה ל־LEAP-S1/MIBOX4 | סגור; אין ראיה לרישיון AirPlay של Apple | חינם עם פרסומות ורכישות; אין רכישה חד־פעמית, רק מנוי | לפי תמיכת AirScreen השירות „cloud-based” וחלק ממשאבי המדיה מעובדים בשרתי החברה; Google Play מצהיר איסוף App activity, App info/performance ו־Device IDs; יש גם פיצ׳ר הקלטת מסך | **לא מתאים לשיקוף פרטי או ל־QA10** בלי הוכחה שהעיבוד בענן אינו פעיל; גם גרסת iOS 27 לא עקבית בין האתר לחנות |
| **AirPlay Receiver - Android TV** (LLTech) | נטען ל־Android TV/Google TV/טלוויזיה/טלפון; אין פירוט ABI, API או דגמים | סגור; מצהיר שאינו קשור ל־Apple ואינו מאושר על ידה | חינם עם פרסומות ורכישות | מצהיר „local network only” ו„No data collected”, הצהרה לא מבוקרת; יש ads | חוסר ודאות גבוה; לא מומלץ לנתוני מסך פרטיים או ל־3.0 |
| **UxPlay על NUC** | מקלט לינוקס/Mac/Windows שמציג על מסך המארח; אין בפרויקט נתיב מהמחשב לטלוויזיות | GPL-3.0 | חינם | מקומי; PIN/סיסמה/allowlist אופציונליים | לא ישים ישירות ל־LEAP-S1/MIBOX4; דורש חומרה או נתיב וידאו נוסף ומשנה את ה־NUC |
| **SDK מסחרי ברישיון AirPlay video** | לא נמצא מוצר ציבורי כזה ל־Android TV | Apple MFi מפרט „AirPlay audio”; AirPlay video מופיע ב־CarPlay לרכב ובטלוויזיות OEM; אין תנאים ציבוריים | לא פומבי | לא ידוע | **לא פעיל בהיעדר הסכם עם Apple/ספק**; המשימה אוסרת פנייה לספקים |

## 5. LAN מול Tailscale

- **Apple:** Bonjour משתמש ב־multicast, בדרך כלל לא מנותב בין תת־רשתות; AirPlay דורש גילוי חי. לכן אייפון וטלוויזיה צריכים להיות באותה רשת מקומית, או להשתמש באמצעי גילוי נתמך שלא קיים באפליקציית Android TV גנרית.
- **UxPlay ו־jqssun:** דורשים מפורשות מכשירים באותה תת־רשת; UxPlay מזכיר פורט mDNS ‏UDP 5353 ודורש שירות גילוי פעיל. billsweg ממליץ על Wi-Fi משותף לטלוויזיה ולאייפון.
- **LLTech:** מציין במפורש ש־same subnet נדרש ו־VPN לעיתים חוסם גילוי.
- **Tailscale:** התיעוד הרשמי של מדדי הלקוח כולל סיבה `multicast` לחבילות שנשמטו, ו־subnet router מעביר unicast בין רשתות, לא גילוי multicast. בראיות הפרויקט האייפון מחובר ל־Tailscale ואין דיווח על Android TV; שירות Serve/Funnel הזמני שנבדק קשור לבדיקת Safari ואינו מסלול AirPlay.
- **מסקנה:** אין להסתמך על Tailscale לגילוי ב־„שיקוף מסך” של מרכז הבקרה. בדיקה מקומית דורשת שאייפון והמקלט יהיו על אותה רשת, ללא בידוד לקוחות או AP isolation. אם הרשת מבודדת, AirPlay לא יימצא; אין לפתוח ממסר ציבורי או Funnel.

## 6. התנגשויות מול S1/S2/QA10 ומול אבטחת מסך

| דרישה | AirPlay ממרכז הבקרה | מקלט Android TV צד־שלישי | מה נדרש ב־3.0 |
|---|---|---|---|
| אישור בטלוויזיה ובאייפון | אישור AirPlay/קוד במסך, לא מודאל מסך עם זיהוי חדר ובקשה | תלוי באפליקציה; אין מודל Zimmer של מסך | אישור פיזי בשלט + הסכמה מפורשת באייפון |
| צימוד והרשאה | קוד/Device Verification של AirPlay; לא צימוד מסך | PIN/PASSWORD אופציונלי; ברירת מחדל ב־UxPlay ללא PIN אם לא הוגדר | צימוד חדר, מפתח Keystore, mTLS, revoke |
| בדיקת תוקף כל שנייה | אין; AirPlay לא שואל את ה־hub | אין | בדיקה כל שנייה מול השרת |
| ניקוי וניתוק תוך 5 שניות בנעילה/revoke/אובדן קשר | לא מובטח; אין API לשליטה מהטלוויזיה או מה־hub; עצירה ידנית במרכז הבקרה | אין; סגירת אפליקציה או יציאת HDMI ידנית | עצירה עצמאית של שני הקצוות בתוך 5 שניות |
| חיווי בשני הקצוות | חיווי מערכת של iOS בלבד; מסך לא מציג סשן מנוהל | תלוי אפליקציה; לא מסונכרן עם מסך | חיווי וסשן בשני הקצוות |
| מעבר בין אפליקציות ושמע | שיקוף מערכתי כולל מעבר יישומים; שמע/DRM בפועל דורשים בדיקה | תלוי דקודר; UxPlay תומך H.264/H.265 ו־AAC/ALAC בשיקוף, DRM לא | וידאו+שמע יישום, סיבוב, 720p30 20 דקות, p95 ≤350ms, פער שמע ≤120ms |
| אי־הקלטה/מיקרופון/מצלמה | AirPlay משקף מסך; אין הקלטה של מסך מצד מסך | AirScreen כולל פיצ׳ר הקלטת מסך; אחרות לא ידועות | אסור הקלטה, מיקרופון או מצלמה כברירת מחדל |
| ביטול הרשאה/נעילה מרחוק | אין נתיב מ־Masach; ביטול ידני ב־iOS או כיבוי AirPlay | אין API ל־hub; `killBackgroundProcesses` לא הורג אפליקציות אחרות ב־API 34 | revoke מיידי מכל צד וניקוי פריים |
| QA10 בלי העברת תוכן החוצה | מקומי ברשת הביתית אם המקלט מקורי; לא מתועד לוגית על ידי מסך | תלוי אפליקציה; AirScreen מצהירה על שרתים בענן, קוד פתוח מקומי יותר | אין העברת תוכן לשרת חיצוני |

אין להסיק מ„שיקוף מערכתי” שהמסלול עומד ב־S1 או ב־S2. הוא יכול להיות נוח למשתמש, אבל אינו מנוהל ואינו ניתן לביקורת על ידי מסך.

## 7. עלות ופרטיות בקצרה

- **טלוויזיה תואמת AirPlay:** עלות נוספת 0 אם כבר קיימת. הפרטיות תלויה ביצרן הטלוויזיה ובהגדרות AirPlay; יש לבדוק מי מורשה להצטרף (Everyone/Same Network/Password).
- **Apple TV 4K:** 299 דולר בארה״ב לפי חנות Apple, כבל HDMI בנפרד. עדיין לא נבדק מחיר בישראל או זמינות. AirPlay מקומי מוצפן לפי Apple, והמכשיר מנוהל על ידי Apple; אין ביקורת של מסך.
- **AirScreen:** חינם עם פרסומות, מנוי בלבד ללא רכישה חד־פעמית. לפי תמיכת החברה הליבה „cloud-based” וחלק מהמדיה מעובד בשרתי החברה; Google Play מצהיר איסוף נתוני פעילות, ביצועים ומזהה מכשיר. לכן לא לשימוש בשיקוף פרטי או ב־QA10.
- **LLTech:** חינם עם פרסומות ורכישות; מצהיר „No data collected” ו„local only”, אבל ההצהרה אינה ביקורת עצמאית ואין קוד לבדיקה. לא להשתמש בלי החלטת בעלים מפורשת.
- **jqssun/billsweg:** קוד חינם ברישיון GPL-3.0. אם משנים ומפיצים APK נגזר, חלות חובות GPL; אסור להעתיק קוד ל־MIT של מסך. אין תלות ענן מוצהרת, אבל גם אין ביקורת אבטחה או חתימת release מאומתת; בניסוי יש לבנות מהמקור או לבדוק hash, לא להסתמך על APK debug מזדמן.
- **SDK מסחרי:** מחיר ותנאים אינם פומביים; לא נמצא מסלול רכישה ציבורי.

## 8. מסלול פעולה אפשרי

1. **לאמת קודם את הטלוויזיה עצמה.** הבעלים ימסור דגם מדויק ויבדוק אם הוא מופיע ברשימת „Works with Apple AirPlay” של Apple או בתיעוד היצרן (למשל Sony BRAVIA). אם כן, זו החלופה המומלצת כגיבוי חיצוני: הפעלה ממרכז הבקרה ישירות לטלוויזיה, בלי התקנות בטלוויזיה, בסטרימר או באייפון. יש לתעד אותה כפיצ׳ר חיצוני שאינו חלק ממסך 3.0.
2. **אם אין AirPlay בטלוויזיה, להחליט בין חומרה חיצונית לניסוי אפליקציה.** Apple TV 4K ב־HDMI הוא המסלול היציב והנתמך, בעלות של 299 דולר אמריקאי לפני מסים וכבל. לחלופין, אם הבעלים מאשר התקנה נפרדת על הסטרימרים, אפשר לפתוח חלון ניסוי נפרד ל־jqssun (או פורק ARM32 דומה) בלבד.
3. **אם נפתח ניסוי על הסטרימרים:** קודם אימות ABI של MIBOX4 והתקנה בחתימה נפרדת; הפעלה ידנית של האפליקציה, PIN מופעל, בלי העברת תוכן לענן; בדיקת זיהוי AirPlay ב־iOS 27, מעבר בין שתי אפליקציות, שמע, סיבוב, 20 דקות, זיכרון/פריימים ב־2GB, נעילה, כיבוי אפליקציה, תוכן DRM שנשאר שחור, וחזרה חלקה ל־Home של מסך. תוצאה כזו היא עדיין „ניסוי גיבוי”, לא עמידה ב־S1/S2/QA10 ולא יכולת מנוהלת.
4. **ל־3.0 המנוהל:** AirPlay נשאר בחוץ. ממשיכים במסלול ScreenCaptureKit עם Mac/Xcode 27 או בניסוי Safari 27 עם מגבלותיו, לפי SPEC; בלי Mac נשארת תלות פתוחה שאין להסתיר. כל עוד אין מדידה בשני הדגמים, אין להצהיר על תמיכת שיקוף במסך.

## 9. מקורות ראשוניים ופרויקטיים

**Apple**

- [Use AirPlay to stream video or mirror the screen of your iPhone or iPad](https://support.apple.com/en-us/102661)
- [AirPlay system requirements](https://support.apple.com/en-la/101611)
- [Use AirPlay with Apple devices (Bonjour, תת־רשת, הצפנה, passcode)](https://support.apple.com/guide/deployment/use-airplay-dep9151c4ace/web)
- [If screen mirroring or streaming isn't working on your AirPlay-compatible device](https://support.apple.com/en-us/102587)
- [Apple MFi Program](https://developer.apple.com/mfi) (מציג „AirPlay audio” ברשימת הטכנולוגיות)
- [Apple CarPlay for automakers](https://developer.apple.com/carplay) (AirPlay video ברכב דרך MFi)
- [Apple AirPlay overview](https://www.apple.com/airplay/)
- [Apple TV 4K buy page](https://www.apple.com/shop/buy-tv/apple-tv-4k)

**יצרנים ואפליקציות**

- [Sony: Does my TV support Apple AirPlay 2 and HomeKit?](https://www.sony.com/electronics/support/televisions-projectors-oled-tvs-android-/xr-55a80j/articles/00227057)
- [UxPlay README](https://github.com/FDH2/UxPlay)
- [jqssun/android-airplay-server README](https://github.com/jqssun/android-airplay-server)
- [jqssun app/build.gradle.kts](https://github.com/jqssun/android-airplay-server/blob/main/app/build.gradle.kts)
- [billsweg/android-tv-airplay-receiver README](https://github.com/billsweg/android-tv-airplay-receiver)
- [AirScreen ב־Google Play](https://play.google.com/store/apps/details?id=com.ionitech.airscreen)
- [AirScreen Support: system versions](https://airscreen.app/support/general/What-system-version-does-AirScreen-support)
- [AirScreen Support: one-time purchase and cloud processing](https://airscreen.app/support/payment/Do-you-have-one-time-purchase)
- [AirPlay Receiver - Android TV (LLTech) ב־Google Play](https://play.google.com/store/apps/details?id=com.aicareles.airplayreceiver)

**Tailscale**

- [Tailscale client metrics (multicast נשמט)](https://tailscale.com/kb/1482/peer-relays)
- [Tailscale subnet routers](https://tailscale.com/docs/features/subnet-routers)

**פרויקט**

- [SPEC §8–§10](SPEC.md#mirror) · [MIRRORING-TRIAL](MIRRORING-TRIAL.md) · [MIRRORING-RECEIVER](MIRRORING-RECEIVER.md) · [apple-media](research/apple-media.md) · [android](research/android.md) · [PROJECT_BRIEF](../agent/PROJECT_BRIEF.md) · [CURRENT_STATE](../agent/CURRENT_STATE.md)

## 10. עובדות שלא נסגרו

1. דגם הטלוויזיה, האם יש לה „Works with Apple AirPlay” ואיזו תת־רשת היא חולקת עם האייפון.
2. האם קיימת כניסת HDMI פנויה ואם הבעלים מוכן להוציא 299 דולר אמריקאי על Apple TV 4K.
3. האם מותרת התקנת אפליקציית מקלט נפרדת על LEAP-S1 ו־MIBOX4, ומה ה־ABI של MIBOX4.
4. האם iOS 27 המדויק של הבעלים מציג ומשקף למקלט UxPlay/Android TV; אין לכך ראיה ציבורית או פרויקטית.
5. התנהגות שמע, מעבר יישומים, סיבוב, נעילה וניתוק 5 שניות בפועל בשני הדגמים.
6. ה־ABI, ה־API, הביצועים והזיכרון של כל אפליקציה מסחרית או חלופית על שני הדגמים.
7. האם ל־AirPlay receiver צד־שלישי יש רישיון Apple תקף; לא נמצא מקור ציבורי שמאשר זאת.
8. האם ה־NUC מחובר לטלוויזיה בנתיב שיכול לשמש מקלט UxPlay; אין ראיה כזו.
9. האם ה־hub של מסך יכול אי פעם לקבל מידע אמיתי מ־AirPlay על סשן, נעילה או ביטול; לא נמצא API כזה.
