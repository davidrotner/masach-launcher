# Masach remote links — receiver-side policy (Kotlin, pure JVM + Android launch adapters)

מימוש Kotlin למדיניות קישורי צד־מקלט לפי `docs/spec/SPEC.md` T1/T3/T4/M4–M6 ו־`contracts/v1` (`policy-cases.json`, `link.schema.json`, `common.schema.json`). ליבת המדיניות טהורה (ללא Android API, ללא רשת, ללא IO/אחסון/לוגים); מתאמי ההפעלה לאנדרואיד נמצאים בתת־החבילה `launch`.

- חבילה: `io.github.davidrotner.masach.remote.links`
- מקור (הועבר לחבילת האפליקציה הרגילה): `app/src/main/java/io/github/davidrotner/masach/remote/links/`
- מתאמי Android: `app/src/main/java/io/github/davidrotner/masach/remote/links/launch/`
- בדיקות (הועברו לחבילת הבדיקות הרגילה): `app/src/test/java/io/github/davidrotner/masach/remote/links/`
- תאימות: Kotlin 2.0.21 / JVM target 17; ליבת המדיניות pure Kotlin stdlib + `java.security.MessageDigest` (זמין API 28–34). אין production network, אין `Intent` בתוך ליבת המדיניות ואין שמירה או לוג של קישור גולמי. `toString()` של קישורים/יעדים/דחיות/מפרטי הפעלה מוצג redacted; קישור גולמי נשמר רק בזיכרון הקריאה. מתאמי `launch` משתמשים רק ב־Android `Activity`/`PackageManager`/`Intent`/`Uri` מפורשים, בלי `Log` ובלי `println`.

## APIs עיקריים

### 1. אימות URL ופרטי קישור
- `LinkPolicyConfig(maxLinkLengthChars=4096, maxRedirects=3, classifyTimeoutTotalMs=2000, preflightMaxGetBytes=65536, openLinkStartExpiryMs=10000, guestApprovalMaxAgeMs=10000, maxResolverAnswers=64)`
- `PublicLinkValidator.validate(rawUrl: String): UrlValidationResult` — `Valid(ValidatedLink)` או `Invalid(UrlValidationFailure)`.
- `ValidatedLink`: `canonicalHost: CanonicalHost`, `pathAndQuery`, `fragment`, `isIpLiteral`, `canonicalUrl()`, `origin`, `fingerprint(): LinkFingerprint`, `queryParameterNames()`, `isSameOrigin(other)`.
- `CanonicalHost`: `canonicalName`, `hostHeader`, `tlsServerName`, `kind: HostKind(DNS_NAME|IPV4|IPV6)`.
- כללי אימות: `https://` קטן בלבד; אורך ≤4096; ללא userinfo, תווי בקרה/רווח/backslash/תווים אסורים/non-ASCII; פורט 443 בלבד (כולל דחיית `:0443` ו־`:443:443`, הסרת `:443` קנונית); host קנוני lowercase, ללא נקודה סופית/תוויות שגויות; ללא localhost/`.local`/`.localdomain`/`.internal`/`.lan`/`.home.arpa`/`.example`/`.test`/`.invalid`/`.onion` וכדומה; IPv4 strict ארבע אוקטטות ללא אפסים מובילים; IPv6 קנוני דחוס; דחיית IPv4/IPv6 פרטיות, loopback, link-local, CGNAT, multicast, reserved, documentation, mapped, NAT64, 6to4, Teredo, IPv4 מעורפל (`2130706433`, `0x...`); דחיית אחוז־מקודד של תווי בקרה/backslash ו־percent פגום; fragment אינו נכנס ל־`canonicalUrl()` או ל־fingerprint.
- `SignedLinkDetector.looksSigned(link)` — זיהוי שמרני של שאילתות/מקטעים חתומים (ללא לוג).

### 2. DNS, pinning ותחבורה
- `fun interface HostResolver { fun resolve(host: String): ResolverOutcome }` — `ResolverOutcome.Answers(List<IpAddress>)` / `Failure(ResolverFailure)`.
- `IpAddress.parseStrict(text: String): IpAddress?`, `IpAddress.Ipv4/Ipv6`, `PublicAddressPolicy.isPublic(address)`.
- `DnsLinkResolver.resolve(link, resolver): DnsResolutionResult` — בודק **כל** תשובות IPv4/IPv6; כל תשובה לא ציבורית/ריקה/יותר מדי/חריגה ⇒ כשל סגור; IP literal לא קורא ל־DNS; מחזיר `ApprovedHttpsTarget(canonicalHost, pinnedAddresses)`.
- `ApprovedHttpsTarget`: `originalTlsName` (תמיד שם ה־URL הקנוני, לא IP שנפתר ולא host של redirect), `hostHeader`, `pinnedAddresses: List<ApprovedIpAddress>`.
- `ApprovedHttpsRequest.create(link, target, method, desiredHeaders, maxResponseBytes, timeoutMs, previousLink): RequestCreationResult` — בונה בקשה מוצמדת מאומתת; `originalTlsName`, `pinnedAddresses`, `requestTarget`; כותרות מותרות בלבד (`Range`, `If-Range`, `Accept`), ללא Host/Connection, ללא כותרות סודיות cross-origin (`Authorization`, `Cookie`, `X-Api-Key`, CSRF וכו'), ערכי כותרת ללא CRLF/בקרה. הכותרות הסודיות נדחות גם אותו origin במדיניות הציבורית.
- `CrossOriginHeaderPolicy.sanitize(desired, from, to): HeaderPolicyResult`.
- `SafeRequestHeaders` immutable; `toString` redacted.

### 3. Redirect ו־HLS
- `RedirectGuard(resolver, config).start(link[, preResolvedTarget]): RedirectStartResult`; `.follow(chain, locationHeader): RedirectFollowResult` — עד 3 redirectים; כל hop עובר אימות URL מלא + DNS מחדש לכל התשובות + pinning + TLS name של יעד ה־redirect; `Location` יחסי/מוחלט/`//`/query/fragment נתמך; דחיית `http`, scheme לא HTTPS, userinfo, תווית אסורה, IP פרטי, timeout/overshoot; `ApprovedRedirectHop.createRequest(..., previousLink=...)` לשימוש בתחבורה.
- `RedirectLocationResolver` — פתרון reference יחסי/מוחלט לפי אותה מדיניות.
- `HlsResourcePolicy(resolver, config).validate(kind: PLAYLIST|SEGMENT|KEY|SUBTITLE, reference, sourceHop): HlsResourceResult` — אותה מדיניות URL/DNS/redirect/כותרות לכל משאב HLS; `ApprovedHlsResource.createRequest(...)`.

### 4. ראיות מדיה
- `HttpProbeObservation(method, statusCode, contentType, contentRange, contentLength, elapsedMs, bodyPrefix)`, `PreflightTrace(observations)` — זמן מצטבר ובתים מחושבים; `toString` ללא תוכן.
- `MediaEvidenceClassifier.classify(trace): MediaEvidenceResult` — `Evidence(ValidatedMediaEvidence(format=MP4|HLS, mimeType, magic, observedBytes))` או `NoEvidence(reason)`:
  - MP4 דורש `Content-Type` `video/mp4`/`application/mp4` + חתימת `ftyp` (≥12 בתים);
  - HLS דורש `application/vnd.apple.mpegurl`/`application/x-mpegurl`/`audio/mpegurl`/`audio/x-mpegurl` + `#EXTM3U` (שורה תקינה);
  - סה״כ elapsed ≤2000ms, GET ≤65536 בתים, HEAD ללא body, status 200/206, Content-Range ל־206 מתחיל ב־`bytes 0-`; סיומת URL/HEAD בלבד/HTML שמתחזה לווידאו אינם ראיה.

### 5. שירותים, הסכמה וניתוב
- `ServiceAppRegistry.match(link, specs): ServiceAppMatchResult` — allowlist קבוע: YouTube; החבילה הקנונית `com.google.android.youtube` וחלופה רשמית קבועה `com.google.android.youtube.tv` (מיפוי Android TV המופיע ב־`SystemMetrics.kt` ב־`app`), לא נגזרת מהקלט; hosts `youtube.com`, `www.youtube.com`, `m.youtube.com`, `youtu.be`, `youtube-nocookie.com`, `www.youtube-nocookie.com`; ID `[A-Za-z0-9_-]{11}`; `/watch?v=`, `/shorts/`, `/embed/`, `/live/`, `/v/`, `youtu.be/ID`; שמירת זמן התחלה נתמך (`t`,`start`, שניות או `1h2m3s`) ב־`ServiceContent.YouTubeVideo(videoId, startSeconds)`; ID/נתיב/מארח לא תקין ⇒ `NotMatched`. `ApprovedServiceDestination.packageName` הוא החבילה המותקנת שנבחרה מתוך הרשימה הקבועה (`com.google.android.youtube` או `.tv`).
- `LinkConsentPolicy.evaluate(command, state, approval, fingerprint, nowMs, handlingStartedAtMs): LinkConsentResult` — `Granted(role, consumeGuestApproval)`, `RequiresGuestApproval(GuestLinkApprovalChallenge)`, `Rejected(LinkRejection)`:
  - `room_owner` + `approvalMode:none` ⇒ Granted ללא אישור נוסף; `family_remote` ⇒ `ROLE_NOT_ALLOWED`/`action_not_supported`; mismatch approvalMode ⇒ `INVALID_PARAMS`;
  - `guest_share` חייב `tv_physical_per_item` + `PhysicalApprovalState.Approved(kind=GUEST_LINK, source=PHYSICAL_REMOTE, requestId, fingerprint, approvedAtMs, consumed=false)` עדכני (≤`guestApprovalMaxAgeMs`, לא עתידי, לא לפני תחילת טיפול, לא consumed); `NETWORK_COMMAND` לעולם לא מאשר; mismatch/consumed/expired ⇒ דחיות `APPROVAL_REJECTED`/`APPROVAL_EXPIRED`;
  - freshness: חלון `expiresAt-issuedAt` ≤ `openLinkStartExpiryMs`; `handlingStartedAtMs` בתוך `[issuedAt, expiresAt)`; פקודה שפגה לפני תחילת טיפול ⇒ `EXPIRED`; אישור אורח שהתקבל לאחר פקיעת הפקודה מותר אם הטיפול התחיל בזמן;
  - foreground/queue: חייב `foreground=home`, `remoteStatus=active`, `acceptingCommands=true`, ללא `localApprovalActive`/`approval_modal`; אחרת `NOT_FOREGROUND` או `APPROVAL_MODAL_ACTIVE`.
- `LinkOpenInput(rawUrl, command, state, approval, nowMs, handlingStartedAtMs=nowMs, preflight=null, externalSignedHandoffApproved=false)`. `externalSignedHandoffApproved=true` מותר להעביר רק לאחר אישור מקומי מפורש וצמוד ל־`requestId` ול־fingerprint של הקישור; הוא נדרש כעת לכל handoff חיצוני של קישור שנראה חתום, כולל שירות allowlisted, לא רק דפדפן.
- `LinkRoutingPolicy(resolver, installedApps, browserConfig, capabilities, config, serviceSpecs).route(input): LinkRouteOutcome` — `Routed(ApprovedLinkDestination)` / `RequiresGuestApproval(challenge)` / `Rejected(LinkRejection)`. סדר: URL validation → consent → DNS pinning → routing:
  - `openMode:BROWSER` ⇒ דפדפן מאושר שנבחר מראש ומותקן (`externalBrowser` capability + package בקונפיגורציה) בלבד;
  - `openMode:PLAYER` ⇒ נדרש ראיה מאומתת MP4/HLS + `builtInPlayer`; אין ראיה ⇒ `NO_MEDIA_EVIDENCE`; timeout ⇒ `PREFLIGHT_TIMEOUT`; capability/listener לא תומך ⇒ `PLAYER_UNSUPPORTED`/`player_unsupported_format` (fail closed);
  - `openMode:AUTO`: שירות allowlisted מותקן (קנוני או `.tv` מתוך הרשימה הקבועה) + capability ⇒ `ApprovedServiceDestination`; אחרת אם יש ראיה מאומתת ⇒ `ApprovedPlayerDestination` (`playWhenReady=true`, `rangeStreaming=true`, `PinnedTransportPlan`); אחרת דפדפן מאושר; ללא דפדפן ⇒ `NO_BROWSER_AVAILABLE`; ראיה עם capability נגן כבוי ⇒ `PLAYER_UNSUPPORTED` (לא מעביר טוקן לדפדפן אוטומטית);
  - קישור שנראה חתום (query token/`sig`/path token) ל־handoff חיצוני (דפדפן או שירות allowlisted) ללא `externalSignedHandoffApproved=true` ⇒ `SIGNED_TOKEN_EXTERNAL_HANDOFF_REQUIRES_APPROVAL`; נגן מובנה מותר (ה־URL נשאר ב־pinned transport); שירות מורשה מקבל ID/זמן מוקלדים ולא את האסימון, גם לאחר אישור;
  - `ApprovedLinkDestination` סגור ומוקלד: `ApprovedServiceDestination(spec, content, targetPackageName=spec.packageName)`, `ApprovedBrowserDestination(browserPackageName, link)` (רק `canonicalUrlForLaunch()` לחילוץ בגבול ה־launcher), `ApprovedPlayerDestination(plan, evidence, playWhenReady, rangeStreaming)`; `disposition`/`handler`/`handedOff` תואמים `LinkDisposition`.
- `LinkRejection(reason, failureCode?, commandRejectionCode?)` — reasons ו־wire codes תואמי חוזים (`LinkFailureCode`, `CommandRejectionCode`), ללא URL/הודעה גולמית.

### 6. ממשקים לשלב האינטגרציה
- `InstalledApps.isInstalled(packageName)`, `ApprovedBrowserConfig(packageName?)`, `LinkCapabilities(serviceAppRouting, builtInPlayer, externalBrowser, headPreflight, rangePreflight)` — ברירות מחדל fail-closed (הכל `false`; דפדפן `null`).
- `PinnedTransportPlan(initialHop, config)`: `originalTlsName`, `validatedAddresses`, `createInitialRequest(...)`.
- `GuardedLinkTransport.execute(ApprovedHttpsRequest): GuardedTransportResult` — `GuardedTransportResponse(statusCode, contentType, locationHeader, contentRange, contentLength, bodyPrefix, totalBytesRead, elapsedMs)` / `Failure(TransportFailure)`.
- `GuardedMediaPlayer.open(ApprovedPlayerDestination): GuardedPlayerOpenResult` + `stopBuiltInPlayer(): GuardedPlayerStopResult`.
- `GuardedBrowserLauncher.launch(ApprovedBrowserDestination): HandoffLaunchResult`, `GuardedServiceAppLauncher.launch(ApprovedServiceDestination): HandoffLaunchResult`.

### 7. מתאמי Android תחת `remote/links/launch` (`io.github.davidrotner.masach.remote.links.launch`)
- `AndroidInstalledApps(context: Context) : InstalledApps` — בודק `PackageManager.getPackageInfo` + `applicationInfo.enabled`; שם חבילה שגוי/חסר/disabled/חריגה ⇒ `false`, ללא לוג.
- `AndroidGuardedBrowserLauncher(activity: Activity, installedApps: InstalledApps, approvedBrowser: ApprovedBrowserConfig) : GuardedBrowserLauncher` — מאמת שהחבילה היא בדיוק הדפדפן המאושר מקומית, מותקנת, ושה־`Activity` הנוכחית היא שלנו, resumed/foreground וב־main thread. מאמת מחדש את ה־URL הקנוני כ־HTTPS ציבורי, פותר `ACTION_VIEW` + `CATEGORY_BROWSABLE` + `https` בחבילה המדויקת, ודורש התאמה ל־activity `exported=true`, enabled, באותה חבילה; בונה `Intent` מפורש עם `ComponentName` ו־package, בלי extras/דגלים שרירותיים. כשל: `NOT_FOREGROUND`, `NO_BROWSER_AVAILABLE`, `FORBIDDEN_TARGET`, `INVALID_URL`.
- `AndroidGuardedServiceAppLauncher(activity: Activity, installedApps: InstalledApps) : GuardedServiceAppLauncher` — מקבל רק `ApprovedServiceDestination` של YouTube מהרשימה הקבועה (`com.google.android.youtube` או `com.google.android.youtube.tv`), בונה URL רק מ־`YouTubeVideo.videoId` ו־`startSeconds` (`https://www.youtube.com/watch?v=<id>[&t=<seconds>]`, בלי הטוקן/שאילתה המקורית), ומפעיל activity `exported=true` מותקנת של אותה חבילה בדיוק עם Intent מפורש. חבילה לא מורשית/לא מותקנת/לא נפתרת/כשל הפעלה/מחוץ ל־foreground ⇒ `FORBIDDEN_TARGET`/`INVALID_URL`/`NOT_FOREGROUND`; אין `Log` ואין הדפסת URL/חבילה/טוקן.
- `HandoffLaunchResult.Launched(handedOff=true)` מוחזר רק לאחר `Activity.startActivity` שהצליח; כל כשל אחר הוא `Unavailable(code)`. שתי המחלקות חולקות שער `AndroidActivityForegroundGate` (`Looper.getMainLooper()`, `!isFinishing`, `!isDestroyed`, lifecycle ≥ RESUMED כשה־Activity היא `LifecycleOwner`, package תואם, ו־`window.decorView.hasWindowFocus()`), ופותר/מפעיל seams פנימיים לבדיקות JVM בלי Android runtime.

#### שאילתות `<queries>` הנדרשות ב־`AndroidManifest.xml` (לא נערך כאן; בעלות manifest)
ב־Android 11+ (`targetSdk 34`) בלי השאילתות האלה `queryIntentActivities`/`getPackageInfo` עלולים להחזיר ריק/`NameNotFound`, והמתאמים ייכשלו סגור:
```xml
<queries>
    <!-- Allowlist המותקן של שירות YouTube (גם החבילה הקנונית וגם חלופת Android TV) -->
    <package android:name="com.google.android.youtube" />
    <package android:name="com.google.android.youtube.tv" />
    <!-- זיהוי דפדפן מאושר שמיישם https ACTION_VIEW BROWSABLE -->
    <intent>
        <action android:name="android.intent.action.VIEW" />
        <category android:name="android.intent.category.BROWSABLE" />
        <data android:scheme="https" />
    </intent>
</queries>
```
בנוסף קיימות שאילתות MAIN/LAUNCHER/LEANBACK/SETTINGS ב־manifest הקיים; אין להסתמך עליהן לבדן להשגת דפדפן/שירות. אין כאן אימות מכשיר/אמולטור: `com.google.android.youtube.tv` הוא המיפוי שהופיע ב־`app/src/main/java/io/github/davidrotner/masach/data/SystemMetrics.kt`; `AppsRepository.kt` משתמש ב־`com.google.android.youtube` עבור הגליפ. אם בפועל מותקנת חבילה אחרת, ה־allowlist חייב להישאר קבוע ולהיבדק מול המכשיר.

## בדיקות ואימות
71 בדיקות JUnit4 דטרמיניסטיות אופליין עברו (ללא רשת/מכשירים/סודות; ליבת 59 הבדיקות המקוריות הועברה ללא שינוי + 12 בדיקות חדשות):
`PublicLinkValidatorContractTest` (6 תקינים + 46 שלילים מ־`policy-cases.json` + גבולות/קנוניזציה/IP/percent/redaction), `DnsResolutionAndTransportTest`, `RedirectAndHlsTest`, `MediaEvidenceTest`, `ServiceAppsTest`, `ConsentPolicyTest`, `LinkRoutingPolicyTest`, `SignedServiceHandoffTest` (3: אישור חובה לקישור שירות חתום בלי דליפת טוקן, fallback לדפדפן, מיפוי `.tv`), `launch.AndroidLaunchAdaptersTest` (9: InstalledApps fail-closed, foreground/main-thread guard, חבילה מאושרת/מותקנת/exported/מפורשת, דחיית absent/unapproved/mismatch, URL נקי משירות, מיפוי `.tv`, אי־דליפת מידע ב־`toString`).
הרצה מבודדת ואופליין עם JDK 21 (`/tmp/opencode/jdk21/usr/lib/jvm/java-21-openjdk-amd64`), Android SDK `/home/david/Android/Sdk` (`android.jar` API 34), Kotlin compiler embeddable 2.0.21 ו־JUnit 4.13.2 מהמטמון המקומי אל `/tmp/opencode/masach-remote-links-integration-classes`; לא הורצו מכשיר/ADB/רשת ולא נגעתי ב־Gradle/`AndroidManifest.xml`/קבצי קונפיגורציה. הבדיקות רצות גם בחבילת `testDebugUnitTest` הרגילה לאחר ההעברה (אין צורך ב־sourceSet נפרד).

## צרכי אינטגרציה שנותרו (מחוץ לבעלות החבילה)
1. **Android TV / רשת:** מימוש `HostResolver` אמיתי (API 28–34) שמחזיר את כל תשובות A/AAAA; מימוש `GuardedLinkTransport` שמתחבר אך ורק ל־`request.pinnedAddresses`, מאמת TLS מול `request.originalTlsName` (ללא עקיפת תעודה), לא עוקב אחרי redirectים בעצמו, מחזיר Location ל־`RedirectGuard`, אוכף `maxResponseBytes`/timeout/ביטול ומעביר `previousLink` בכל hop; אין להשתמש ב־`HostResolver` לפני אישור/הרשאה.
2. **Preflight:** סוכן שמבצע HEAD ואז GET Range מוגבל (עד 64KiB, סה״כ 2s), בונה `HttpProbeObservation`/`PreflightTrace`, לא עושה preflight כפול לשירות/סוג ידוע; אין לקרוא ל־`MediaEvidenceClassifier` על נתונים לא מוגבלים.
3. **נגן מוגן:** מימוש `GuardedMediaPlayer` על נגן פנימי במסך מלא עם `playWhenReady` וקריאה בטווחים (ללא הורדה מלאה ל־RAM); כל משאב HLS (playlist/segment/key/subtitle) עובר `HlsResourcePolicy.validate`; שימוש ב־`RedirectGuard` לכל hop; עצירה אם ספריית הנגן אינה מאפשרת אכיפה (אחרת `PLAYER_UNSUPPORTED`); דיווח `playing` רק אחרי אירוע פריים ראשון; `stopBuiltInPlayer` מקומי וזמין גם בזמן מודל/ביטול הרשאה.
4. **Launchers:** הושרכו תחת `launch/` (`AndroidInstalledApps`, `AndroidGuardedBrowserLauncher`, `AndroidGuardedServiceAppLauncher`). נדרשים עדיין: הוספת `<queries>` ב־manifest על ידי בעל ה־manifest, חיווט Activity/ApprovedBrowserConfig/InstalledApps ב־UI/coordinator, ואימות מכשיר API 28/34 (אין כאן מכשיר/אמולטור). `ApprovedBrowserConfig` נבחר מראש ונשמר מקומית; שירות לא מותקן ⇒ דפדפן מאושר בלבד.
5. **Hub/remote/state:** מיפוי `DeviceCapabilities` ל־`LinkCapabilities`; שליחת `LinkOpenCommand` עם role/approvalMode/issuedAt/expiresAt נכונים, `nowMs` ו־`handlingStartedAtMs`; אישור אורח פיזי חייב להיווצר רק מאירוע שלט פיזי עם `kind=GUEST_LINK` וה־fingerprint/requestId התואמים, ולצרוך את האישור אטומית פעם אחת (`Approved.markedConsumed()`) לפני/בעת הביצוע; `guestApprovalMaxAgeMs` חייב להיות מיושר ל־timeout של חלון האישור הפיזי (החלטת מוצר פתוחה בחוזה); `externalSignedHandoffApproved=true` ייקבע רק לאחר אישור מקומי מפורש וצמוד לאותו request/fingerprint; יש למפות `LinkRejection` ל־HTTP/WS codes, ולהציג סיבת כשל בעברית בלי Link; אין לשמור/לוג URL/טוקנים/שמות אפליקציות.
6. **חיווט Gradle/בדיקות:** המקורות הועברו אל `app/src/main/java/.../remote/links/**` והבדיקות אל `app/src/test/java/.../remote/links/**`, כך שהם נכללים אוטומטית ב־source sets הרגילים ללא עריכת Gradle. נותרו הרצת `testDebugUnitTest` במערכת הבינוי המשותפת, אימות lint/build, ובדיקות מכשיר API 28/34 אמיתיות (אין כאן בדיקת מכשיר/אמולטור/רשת אמיתית).
