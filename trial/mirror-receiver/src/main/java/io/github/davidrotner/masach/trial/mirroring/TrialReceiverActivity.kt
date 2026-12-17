package io.github.davidrotner.masach.trial.mirroring

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.davidrotner.masach.remote.pairing.PairingApprovalHost
import io.github.davidrotner.masach.remote.pairing.PairingConfig
import io.github.davidrotner.masach.remote.pairing.PairingException
import io.github.davidrotner.masach.remote.pairing.PairingFailureReason
import io.github.davidrotner.masach.remote.pairing.PairingRole
import io.github.davidrotner.masach.remote.pairing.PendingBrowserClaim
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import io.github.davidrotner.masach.remote.pairing.TvPairingSession
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo
import java.text.SimpleDateFormat
import java.time.Clock
import java.time.Instant
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Standalone optional Android TV trial receiver UI.
 *
 * Enrollment uses the included app remote/pairing Kotlin sources with this
 * trial app's own AndroidKeyStore key (non-exportable EC P-256) and private
 * storage. No main-app identity or session cookie is read. No WebRTC library
 * is initialized in Application/onCreate; media is created only when the user
 * explicitly starts an approved active session and released synchronously.
 */
class TrialReceiverActivity : Activity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mirror-trial-work").apply { isDaemon = true }
    }
    private val pairingConfig = PairingConfig()
    private val lanRoute: TrialLanRoute? = TrialLanRoute.fromBuildConfig()
    private val clock: Clock = Clock.systemUTC()
    private lateinit var pairingStore: AndroidTrialPairingStore
    private lateinit var bootstrapController: TrialBootstrapController
    private lateinit var ownerPairing: TrialOwnerPairingController

    private lateinit var videoContainer: FrameLayout
    private lateinit var statusText: TextView
    private lateinit var originInput: EditText
    private lateinit var invitationCodeInput: EditText
    private lateinit var startPairingButton: Button
    private lateinit var cancelPairingButton: Button
    private lateinit var unpairButton: Button
    private lateinit var pairingStatus: TextView
    private lateinit var createOwnerPairingButton: Button
    private lateinit var cancelOwnerPairingButton: Button
    private lateinit var ownerPairingStatus: TextView
    private lateinit var sessionContainer: LinearLayout
    private lateinit var stopButton: Button
    private lateinit var connectButton: Button
    private lateinit var refreshButton: Button

    private lateinit var controls: ScrollView
    private var activeRuntime: TrialSessionRuntime? = null
        set(value) {
            field = value
            if (::controls.isInitialized) controls.visibility = if (value == null) View.VISIBLE else View.GONE
        }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val runtime = activeRuntime
        val right = event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT
        if (runtime != null && (right || event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT)) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                runtime.turnDisplay(right)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("TV remote Back")
    override fun onBackPressed() {
        if (activeRuntime != null || waiting != null) stopButton.performClick()
        else super.onBackPressed()
    }
    private var currentClient: TrialHubClient? = null
    private var currentIdentity: TvClientIdentity? = null
    private var currentSessions: List<TrialSessionStatus> = emptyList()
    private val retiredSessionIds = HashSet<String>()
    private var activeSessionId: String? = null
    private var pairedState: TrialBootstrapState.Paired? = null
    private var bootstrapPending = false
    private var pendingPollToken = 0
    private var ownerPollToken = 0
    private var currentOwnerSession: TvPairingSession? = null
    private var currentOwnerClaimDialog: AlertDialog? = null
    private var revocationCleanupInProgress = false
    private var screenReceiverRegistered = false
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                stopForDeviceLock()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pairingStore = AndroidTrialPairingStore(applicationContext)
        val repository = pairingStore.createRepository(clock, pairingConfig)
        bootstrapController = TrialBootstrapController(
            repository = repository,
            clock = clock,
            config = pairingConfig,
            lanRoute = lanRoute,
            tvInfoProvider = { trialVersionInfo() },
        )
        ownerPairing = TrialOwnerPairingController(
            clock = clock,
            config = pairingConfig,
            approvalHost = object : PairingApprovalHost {
                // The trial receiver has no remote-control command queue; the
                // local modal still defaults to reject/back and never auto-approves.
                override fun onApprovalModalOpened(kind: String) = Unit
                override fun onApprovalModalClosed(kind: String, outcome: String) = Unit
            },
            lanRoute = lanRoute,
        )
        buildUi()
        refreshPairingState()
    }

    override fun onStart() {
        super.onStart()
        if (!screenReceiverRegistered) {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOffReceiver, filter)
            }
            screenReceiverRegistered = true
        }
        if (activeRuntime == null && !bootstrapPending) {
            refreshPairingState()
        }
    }

    override fun onStop() {
        cancelWait()
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            screenReceiverRegistered = false
        }
        val runtime = activeRuntime
        if (runtime != null) {
            activeRuntime = null
            activeSessionId?.let { retiredSessionIds.add(it) }
            activeSessionId = null
            stopButton.isEnabled = false
            statusText.text = "המקלט הופסק עקב יציאה מהמסך ונוקה. אין חידוש אוטומטי."
            runtime.stopLifecycle()
        }
        pendingPollToken++
        ownerPollToken++
        dismissOwnerClaimDialogSilently()
        currentOwnerSession = null
        bootstrapPending = false
        workExecutor.execute {
            runCatching { ownerPairing.cancelLocal() }
            runCatching { bootstrapController.cancelPending() }
        }
        super.onStop()
    }

    override fun onDestroy() {
        val runtime = activeRuntime
        activeRuntime = null
        runtime?.stopLifecycle()
        pendingPollToken++
        ownerPollToken++
        dismissOwnerClaimDialogSilently()
        workExecutor.execute {
            runCatching { ownerPairing.cancelLocal() }
            runCatching { bootstrapController.cancelPending() }
        }
        workExecutor.shutdown()
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun buildUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        videoContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        root.addView(
            videoContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.argb(225, 13, 20, 28))
            isFillViewport = true
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(18))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        controls = scroll
        scroll.addView(panel)
        val panelParams = FrameLayout.LayoutParams(dp(620), FrameLayout.LayoutParams.MATCH_PARENT).apply {
            gravity = Gravity.TOP or Gravity.END
        }
        root.addView(scroll, panelParams)

        panel.addView(TextView(this).apply {
            text = "מקלט שיקוף — אפליקציית ניסוי נפרדת"
            textSize = 22f
            setTextColor(Color.rgb(142, 212, 164))
            setTypeface(typeface, Typeface.BOLD)
        })
        statusText = TextView(this).apply {
            text = "לא מוכן."
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(8))
        }
        panel.addView(statusText)

        panel.addView(sectionTitle("צימוד נפרד (TV bootstrap — לא מחשבון האפליקציה הראשית)"))
        originInput = EditText(this).apply {
            hint = "https://host.example[:port] (שם מאומת, לא IP/localhost)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setSaveEnabled(false)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            lanRoute?.let { route ->
                setText(route.originBaseUrl)
                hint = "${route.originBaseUrl} (מסלול LAN מאופשר רק למארח ולפורט המדויקים)"
            }
        }
        panel.addView(originInput)
        invitationCodeInput = EditText(this).apply {
            hint = "קוד הזמנה בן 8 ספרות מהקונסולה"
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(8))
            setSingleLine(true)
            setSaveEnabled(false)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        panel.addView(invitationCodeInput)
        startPairingButton = Button(this).apply {
            text = "צמד טלוויזיה באמצעות קוד הזמנה"
            setOnClickListener { startPairing() }
        }
        panel.addView(startPairingButton)
        cancelPairingButton = Button(this).apply {
            text = "בטל צימוד ממתין"
            setOnClickListener { cancelPendingPairing() }
        }
        panel.addView(cancelPairingButton)
        pairingStatus = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.rgb(200, 205, 210))
            setPadding(0, 0, 0, dp(8))
        }
        panel.addView(pairingStatus)
        unpairButton = Button(this).apply {
            text = "נתק ומחק זהות נפרדת"
            setOnClickListener { unpairLocal() }
        }
        panel.addView(unpairButton)

        panel.addView(sectionTitle("צימוד טלפון בעלים (mTLS מאושר)"))
        createOwnerPairingButton = Button(this).apply {
            text = "צור קוד צימוד לטלפון בעלים"
            setOnClickListener { createOwnerPairingSession() }
        }
        panel.addView(createOwnerPairingButton)
        cancelOwnerPairingButton = Button(this).apply {
            text = "בטל קוד צימוד טלפון"
            setOnClickListener { cancelOwnerPairingLocally() }
        }
        panel.addView(cancelOwnerPairingButton)
        ownerPairingStatus = TextView(this).apply {
            text = "אין סשן צימוד טלפון פעיל."
            textSize = 14f
            setTextColor(Color.rgb(200, 205, 210))
            setPadding(0, 0, 0, dp(8))
        }
        panel.addView(ownerPairingStatus)

        panel.addView(sectionTitle("סשנים ומדיה"))
        connectButton = Button(this).apply {
            text = "טען סשנים מהשרת (mTLS עם זהות מצומדת)"
            setOnClickListener { connectAndLoadSessions() }
        }
        panel.addView(connectButton)
        refreshButton = Button(this).apply {
            text = "רענן רשימת סשנים"
            setOnClickListener { refreshSessions() }
        }
        panel.addView(refreshButton)
        stopButton = Button(this).apply {
            text = "עצור ונקה עכשיו"
            isEnabled = false
            setOnClickListener {
                waiting?.let {
                    cancelWait()
                    explicitReject(it)
                    return@setOnClickListener
                }
                val runtime = activeRuntime
                activeRuntime = null
                stopButton.isEnabled = false
                if (runtime != null) {
                    activeSessionId?.let { retiredSessionIds.add(it) }
                    activeSessionId = null
                    runtime.stopLocal()
                    statusText.text = "עצירה מקומית בוצעה — הפריים נוקה ואין חידוש אוטומטי."
                }
            }
        }
        panel.addView(stopButton)
        sessionContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        panel.addView(sessionContainer)

        setContentView(root)
        updateConnectionButtons()
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 16f
        setTextColor(Color.rgb(200, 220, 230))
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(12), 0, dp(4))
    }

    private fun trialVersionInfo(): TvVersionInfo {
        val packageInfo = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0)
        } catch (_: Throwable) {
            null
        }
        val versionName = packageInfo?.versionName?.takeIf {
            Regex("^[0-9]+\\.[0-9]+\\.[0-9]+(-[0-9A-Za-z.-]{1,32})?$").matches(it)
        } ?: "0.1.0-trial"
        val versionCode = packageInfo?.longVersionCode?.toInt()?.takeIf { it in 1..2_100_000_000 } ?: 1
        return TvVersionInfo(
            versionName = versionName,
            versionCode = versionCode,
            channel = "debug",
            gitRevision = null,
        )
    }

    private fun refreshPairingState() {
        val state = try {
            bootstrapController.loadState()
        } catch (error: PairingException) {
            TrialBootstrapState.Unpaired(error.reason)
        } catch (_: Throwable) {
            TrialBootstrapState.Unpaired(null)
        }
        val keepAlias = (state as? TrialBootstrapState.Paired)?.keyAlias
        pairingStore.cleanupLegacyAndOrphanedKeys(keepAlias)
        renderPairingState(state)
    }

    private fun renderPairingState(state: TrialBootstrapState) {
        when (state) {
            is TrialBootstrapState.Pending -> {
                pairedState = null
                bootstrapPending = true
                pairingStatus.text =
                    "ממתין לאישור בקונסולה. מספר אימות: ${state.verificationNumber}\n" +
                        "קוד ההזמנה בתוקף עד ${formatTime(state.expiresAt)}. " +
                        "אישור מתקבל רק מהקונסולה המקומית; אין שימוש בסיסמה או בקובץ PKCS#12."
                originInput.isEnabled = false
                invitationCodeInput.isEnabled = false
                statusText.text = "צימוד נפרד ממתין לאישור הקונסולה."
            }
            is TrialBootstrapState.Paired -> {
                pairedState = state
                bootstrapPending = false
                pairingStatus.text =
                    "צימוד נפרד פעיל — חדר: ${state.roomName} (${state.roomId})\n" +
                        "מכשיר: ${state.deviceId} · תוקף תעודה עד ${formatTime(state.notAfter)}\n" +
                        "שרת: ${state.serverBaseUrl} (מאומת לפי שם המארח)"
                originInput.isEnabled = false
                invitationCodeInput.isEnabled = false
                statusText.text = "הזהות הנפרדת צומדת ומוכנה לחיבור mTLS."
            }
            is TrialBootstrapState.Unpaired -> {
                pairedState = null
                bootstrapPending = false
                pairingStatus.text = state.reason?.hebrewMessage
                    ?: "אין צימוד נפרד — המקלט נכשל סגור ואינו משתמש בזהות של אפליקציה אחרת."
                originInput.isEnabled = true
                invitationCodeInput.isEnabled = true
                statusText.text = if (state.reason == null) "לא מוכן." else state.reason.hebrewMessage
                currentOwnerSession = null
            }
        }
        updateConnectionButtons()
    }

    private fun updateConnectionButtons() {
        val runtimeActive = activeRuntime != null
        startPairingButton.isEnabled = !runtimeActive && !bootstrapPending && pairedState == null
        cancelPairingButton.isEnabled = bootstrapPending
        unpairButton.isEnabled = pairedState != null || bootstrapPending
        connectButton.isEnabled = !runtimeActive && pairedState != null
        refreshButton.isEnabled = currentClient != null && !runtimeActive
        createOwnerPairingButton.isEnabled =
            !runtimeActive && pairedState != null && currentOwnerSession == null && currentOwnerClaimDialog == null
        cancelOwnerPairingButton.isEnabled = currentOwnerSession != null
    }

    private fun formatTime(instant: Instant): String =
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date.from(instant))

    private fun pairingErrorMessage(error: Throwable): String = when (error) {
        is PairingException -> error.reason.hebrewMessage
        is TrialBootstrapException -> when (error.code) {
            "already_paired" -> "המכשיר כבר מצומד; יש לנתק את הזהות לפני צימוד חדש."
            "not_pending" -> "אין בקשת צימוד ממתינה."
            else -> "בקשת הצימוד אינה תקינה."
        }
        else -> "הצימוד נכשל ונכשל סגור; לא נשמרה זהות."
    }

    private fun isAuthRejection(error: Throwable): Boolean =
        (error as? TrialTransportException)?.let { TrialBootstrapPolicy.isAuthRejection(it) } == true

    private fun startPairing() {
        if (pairedState != null || bootstrapPending || activeRuntime != null) return
        val rawOrigin = originInput.text.toString().trim()
        val code = invitationCodeInput.text.toString().trim()
        val token = ++pendingPollToken
        pairingStatus.text = "מבקש אתגר ומגיש בקשת צימוד מאומתת..."
        updateConnectionButtons()
        startPairingButton.isEnabled = false
        workExecutor.execute {
            val result = runCatching { bootstrapController.start(rawOrigin, code) }
            mainHandler.post {
                if (token != pendingPollToken) {
                    return@post
                }
                result.onSuccess { state ->
                    invitationCodeInput.setText("")
                    renderPairingState(state)
                    statusText.text = "בקשת הצימוד נשלחה — המתין לאישור בקונסולה המקומית."
                    schedulePendingPoll(token)
                }.onFailure { error ->
                    invitationCodeInput.setText("")
                    val state = runCatching { bootstrapController.loadState() }.getOrNull()
                        ?: TrialBootstrapState.Unpaired((error as? PairingException)?.reason)
                    renderPairingState(state)
                    pairingStatus.text = pairingErrorMessage(error)
                    statusText.text = pairingErrorMessage(error)
                    updateConnectionButtons()
                }
            }
        }
    }

    private fun schedulePendingPoll(token: Int) {
        if (token != pendingPollToken || !bootstrapController.hasPending()) return
        mainHandler.postDelayed({
            if (token == pendingPollToken && !isFinishing && !isDestroyed) {
                pollPending(token)
            }
        }, 1000L)
    }

    private fun pollPending(token: Int) {
        if (!bootstrapController.hasPending()) {
            val state = runCatching { bootstrapController.loadState() }.getOrNull()
                ?: TrialBootstrapState.Unpaired(null)
            renderPairingState(state)
            return
        }
        workExecutor.execute {
            val result = runCatching { bootstrapController.poll() }
            mainHandler.post {
                if (token != pendingPollToken) return@post
                result.onSuccess { state ->
                    when (state) {
                        is TrialBootstrapState.Pending -> {
                            renderPairingState(state)
                            statusText.text = "ממתין לאישור הקונסולה — מספר אימות ${state.verificationNumber}."
                            schedulePendingPoll(token)
                        }
                        is TrialBootstrapState.Paired -> {
                            pairingStore.cleanupLegacyAndOrphanedKeys(state.keyAlias)
                            renderPairingState(state)
                            statusText.text = "הצימוד אושר ונשמר ב־AndroidKeyStore ובאחסון הפרטי הנפרד."
                        }
                        is TrialBootstrapState.Unpaired -> {
                            pairingStore.cleanupLegacyAndOrphanedKeys(null)
                            renderPairingState(state)
                            statusText.text = "הצימוד הסתיים: ${state.reason?.hebrewMessage ?: "לא צומד."}"
                        }
                    }
                    updateConnectionButtons()
                }.onFailure { error ->
                    val reason = (error as? PairingException)?.reason
                    val transient = reason in TRANSIENT_REASONS
                    if (transient && bootstrapController.hasPending()) {
                        pairingStatus.text = "שגיאת רשת זמנית בצימוד: ${pairingErrorMessage(error)} — ממתין עד לפקיעה."
                        updateConnectionButtons()
                        schedulePendingPoll(token)
                    } else {
                        val state = runCatching { bootstrapController.loadState() }.getOrNull()
                            ?: TrialBootstrapState.Unpaired(reason)
                        renderPairingState(state)
                        pairingStatus.text = pairingErrorMessage(error)
                        statusText.text = pairingErrorMessage(error)
                        updateConnectionButtons()
                    }
                }
            }
        }
    }

    private fun cancelPendingPairing() {
        pendingPollToken++
        invitationCodeInput.setText("")
        pairingStatus.text = "מבטל את הצימוד הממתין ומוחק את המפתח הזמני..."
        workExecutor.execute {
            runCatching { bootstrapController.cancelPending() }
            mainHandler.post {
                val state = runCatching { bootstrapController.loadState() }.getOrNull()
                    ?: TrialBootstrapState.Unpaired(null)
                renderPairingState(state)
                statusText.text = "הצימוד הממתין בוטל והמפתח הזמני נמחק מ־AndroidKeyStore."
                updateConnectionButtons()
            }
        }
    }

    private fun unpairLocal() {
        cancelWait()
        pendingPollToken++
        ownerPollToken++
        dismissOwnerClaimDialogSilently()
        currentOwnerSession = null
        val runtime = activeRuntime
        activeRuntime = null
        activeSessionId?.let { retiredSessionIds.add(it) }
        activeSessionId = null
        stopButton.isEnabled = false
        runtime?.stopLifecycle()
        currentClient = null
        currentIdentity = null
        currentSessions = emptyList()
        sessionContainer.removeAllViews()
        pairingStatus.text = "מוחק זהות נפרדת ומפתח AndroidKeyStore..."
        workExecutor.execute {
            runCatching { ownerPairing.cancelLocal() }
            val result = runCatching { bootstrapController.unpair() }
            pairingStore.cleanupLegacyAndOrphanedKeys(null)
            mainHandler.post {
                val state = runCatching { bootstrapController.loadState() }.getOrNull()
                    ?: TrialBootstrapState.Unpaired(null)
                renderPairingState(state)
                statusText.text = if (result.isSuccess) {
                    "הצימוד, הזהות הפרטית והמפתח מ־AndroidKeyStore נמחקו. אין כניסה מחדש ללא צימוד חדש."
                } else {
                    "מחיקת הזהות המקומית נכשלה — נכשל סגור."
                }
                updateConnectionButtons()
            }
        }
    }

    private fun handleServerRevocation() {
        cancelWait()
        if (revocationCleanupInProgress) return
        revocationCleanupInProgress = true
        pendingPollToken++
        ownerPollToken++
        dismissOwnerClaimDialogSilently()
        currentOwnerSession = null
        val runtime = activeRuntime
        activeRuntime = null
        activeSessionId?.let { retiredSessionIds.add(it) }
        activeSessionId = null
        stopButton.isEnabled = false
        runtime?.stopAuthorizationRevoked()
        currentClient = null
        currentIdentity = null
        currentSessions = emptyList()
        sessionContainer.removeAllViews()
        pairingStatus.text = "השרת ביטל או דחה את זהות הטלוויזיה — מנקה זהות מקומית..."
        workExecutor.execute {
            runCatching { ownerPairing.cancelLocal() }
            runCatching { bootstrapController.onServerRevocation() }
            pairingStore.cleanupLegacyAndOrphanedKeys(null)
            mainHandler.post {
                val state = runCatching { bootstrapController.loadState() }.getOrNull()
                    ?: TrialBootstrapState.Unpaired(null)
                renderPairingState(state)
                statusText.text =
                    "השרת ביטל או דחה את הזהות (401/403) — הצימוד והמפתח המקומיים נמחקו. יש לצמד מחדש מהקונסולה."
                revocationCleanupInProgress = false
                updateConnectionButtons()
            }
        }
    }

    private fun createOwnerPairingSession() {
        if (pairedState == null || activeRuntime != null || currentOwnerSession != null) return
        val token = ++ownerPollToken
        ownerPairingStatus.text = "יוצר סשן צימוד טלפון מאומת ב־mTLS..."
        updateConnectionButtons()
        workExecutor.execute {
            val result = runCatching {
                val identity = bootstrapController.createMtlsIdentity()
                ownerPairing.createSession(identity, PairingRole.ROOM_OWNER)
            }
            mainHandler.post {
                if (token != ownerPollToken) return@post
                result.onSuccess { session ->
                    currentOwnerSession = session
                    ownerPairingStatus.text = ownerSessionText(session) + "\nממתין לבקשת צימוד מהטלפון..."
                    updateConnectionButtons()
                    scheduleOwnerPoll(token)
                }.onFailure { error ->
                    handleOwnerPairingFailure(error, "יצירת סשן צימוד הטלפון נכשלה — נכשל סגור.")
                }
            }
        }
    }

    private fun ownerSessionText(session: TvPairingSession): String =
        "קוד צימוד לטלפון (8 ספרות): ${session.code}\n" +
            "מספר אימות: ${session.verificationNumber} · חדר: ${session.room.name}\n" +
            "כתובת קבועה: ${session.fixedUrl}\n" +
            "תוקף הקוד עד ${formatTime(session.expiresAt)}"

    private fun scheduleOwnerPoll(token: Int) {
        if (token != ownerPollToken || currentOwnerSession == null || currentOwnerClaimDialog != null) return
        mainHandler.postDelayed({
            if (token == ownerPollToken && currentOwnerSession != null && currentOwnerClaimDialog == null &&
                !isFinishing && !isDestroyed
            ) {
                pollOwnerSession(token)
            }
        }, 1000L)
    }

    private fun pollOwnerSession(token: Int) {
        if (currentOwnerClaimDialog != null) return
        workExecutor.execute {
            val result = runCatching { ownerPairing.poll() }
            mainHandler.post {
                if (token != ownerPollToken) return@post
                result.onSuccess { poll ->
                    when (poll) {
                        is TrialOwnerPairingPoll.Waiting -> {
                            val session = currentOwnerSession
                            if (session != null) {
                                ownerPairingStatus.text = ownerSessionText(session) + "\nממתין לבקשת צימוד מהטלפון..."
                            }
                            updateConnectionButtons()
                            scheduleOwnerPoll(token)
                        }
                        is TrialOwnerPairingPoll.ClaimPending -> {
                            val session = currentOwnerSession
                            if (session == null) {
                                ownerPairing.cancelLocal()
                                return@post
                            }
                            ownerPairingStatus.text =
                                ownerSessionText(session) + "\nהתקבלה בקשת צימוד מהטלפון — נדרש אישור פיזי מקומי."
                            showOwnerClaimDialog(token, poll.claim)
                        }
                        is TrialOwnerPairingPoll.Closed -> {
                            currentOwnerSession = null
                            ownerPairingStatus.text = when {
                                poll.status == "consumed" || poll.status == "approved" ->
                                    "הטלפון צומד לחדר הזה כבעלים. אפשר ליצור סשן שיקוף מהטלפון."
                                poll.status == "expired" || poll.reason == PairingFailureReason.CLAIM_EXPIRED ->
                                    "קוד צימוד הטלפון פג והסשן נוקה מקומית. יש ליצור קוד חדש."
                                else -> "סשן צימוד הטלפון נסגר (${poll.status})."
                            }
                            updateConnectionButtons()
                        }
                    }
                }.onFailure { error ->
                    if (isAuthRejection(error)) {
                        handleServerRevocation()
                        return@post
                    }
                    if (error is PairingException && error.reason in OWNER_TERMINAL_REASONS) {
                        ownerPairing.cancelLocal()
                        currentOwnerSession = null
                        ownerPairingStatus.text = error.reason.hebrewMessage
                        updateConnectionButtons()
                    } else {
                        ownerPairingStatus.text = ownerSessionText(currentOwnerSession ?: return@post) +
                            "\nשגיאת רשת זמנית: ${pairingErrorMessage(error)}"
                        if (currentOwnerSession != null) scheduleOwnerPoll(token)
                    }
                }
            }
        }
    }

    private fun showOwnerClaimDialog(token: Int, claim: PendingBrowserClaim) {
        if (currentOwnerClaimDialog != null) return
        try {
            ownerPairing.presentClaim(claim)
        } catch (error: PairingException) {
            ownerPairing.cancelLocal()
            currentOwnerSession = null
            ownerPairingStatus.text = error.reason.hebrewMessage
            updateConnectionButtons()
            return
        }
        var handled = false
        val dialog = AlertDialog.Builder(this)
            .setTitle("אישור פיזי לצימוד טלפון")
            .setMessage(
                "בקשת צימוד טלפון לחדר «${claim.room.name}» בתפקיד ${claim.requestedRole.hebrewLabel}.\n" +
                    "מספר אימות: ${claim.verificationNumber}\n" +
                    "אישור יישלח רק בלחיצה פיזית על «אשר». סגירה או «דחה» אינן מאשרות.",
            )
            .setPositiveButton("אשר") { _, _ ->
                handled = true
                currentOwnerClaimDialog = null
                submitOwnerDecision(approve = true)
            }
            .setNegativeButton("דחה") { _, _ ->
                handled = true
                currentOwnerClaimDialog = null
                submitOwnerDecision(approve = false)
            }
            .setOnCancelListener {
                if (!handled) {
                    handled = true
                    currentOwnerClaimDialog = null
                    ownerPairing.dismissActive()
                    cancelOwnerPairingLocally(
                        "לא נשלח אישור — הצימוד בוטל מקומית. סשן השרת יפוג מעצמו תוך 120 שניות.",
                    )
                }
            }
            .create()
        dialog.setCanceledOnTouchOutside(false)
        currentOwnerClaimDialog = dialog
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
        updateConnectionButtons()
    }

    private fun submitOwnerDecision(approve: Boolean) {
        val token = ++ownerPollToken
        ownerPairingStatus.text = if (approve) "שולח אישור פיזי..." else "שולח דחייה..."
        updateConnectionButtons()
        workExecutor.execute {
            val result = runCatching {
                if (approve) ownerPairing.approveActive() else ownerPairing.rejectActive()
            }
            runCatching { ownerPairing.cancelLocal() }
            mainHandler.post {
                if (token != ownerPollToken) return@post
                currentOwnerSession = null
                result.onSuccess {
                    ownerPairingStatus.text = if (approve) {
                        "הטלפון צומד לחדר הזה כבעלים (grant room_owner). אפשר לפתוח סשן שיקוף מהטלפון."
                    } else {
                        "בקשת הצימוד נדחתה פיזית והסשן נסגר."
                    }
                }.onFailure { error ->
                    if (isAuthRejection(error)) {
                        handleServerRevocation()
                        return@post
                    }
                    ownerPairingStatus.text = pairingErrorMessage(error)
                }
                updateConnectionButtons()
            }
        }
    }

    private fun cancelOwnerPairingLocally(
        message: String = "קוד צימוד הטלפון בוטל מקומית. סשן השרת יפוג מעצמו.",
    ) {
        ownerPollToken++
        dismissOwnerClaimDialogSilently()
        currentOwnerSession = null
        ownerPairingStatus.text = message
        workExecutor.execute { runCatching { ownerPairing.cancelLocal() } }
        updateConnectionButtons()
    }

    private fun handleOwnerPairingFailure(error: Throwable, fallback: String) {
        if (isAuthRejection(error)) {
            handleServerRevocation()
            return
        }
        if (error is PairingException &&
            (error.reason == PairingFailureReason.CERTIFICATE_EXPIRED ||
                error.reason == PairingFailureReason.KEY_LOST)
        ) {
            ownerPairing.cancelLocal()
            currentOwnerSession = null
            pairingStore.cleanupLegacyAndOrphanedKeys(null)
            renderPairingState(TrialBootstrapState.Unpaired(error.reason))
            ownerPairingStatus.text = error.reason.hebrewMessage
            return
        }
        ownerPairing.cancelLocal()
        currentOwnerSession = null
        ownerPairingStatus.text = if (error is PairingException) error.reason.hebrewMessage else fallback
        updateConnectionButtons()
    }

    private fun dismissOwnerClaimDialogSilently() {
        val dialog = currentOwnerClaimDialog
        currentOwnerClaimDialog = null
        runCatching { dialog?.dismiss() }
    }

    private fun connectAndLoadSessions() {
        if (activeRuntime != null || pairedState == null) return
        statusText.text = "טוען זהות מצומדת ובונה חומת mTLS מאומתת..."
        updateConnectionButtons()
        workExecutor.execute {
            val result = runCatching {
                val identity = bootstrapController.createMtlsIdentity()
                val client = TrialMtlsClientFactory.create(identity, pairingConfig, lanRoute)
                identity to client
            }
            mainHandler.post {
                result.onSuccess { (identity, client) ->
                    currentIdentity = identity
                    currentClient = client
                    statusText.text = "טוען סשנים מאומתים מהשרת..."
                    loadSessionsWith(client)
                }.onFailure { error ->
                    currentClient = null
                    currentIdentity = null
                    if (isAuthRejection(error)) {
                        handleServerRevocation()
                        return@post
                    }
                    if (error is PairingException &&
                        (error.reason == PairingFailureReason.CERTIFICATE_EXPIRED ||
                            error.reason == PairingFailureReason.KEY_LOST)
                    ) {
                        pairingStore.cleanupLegacyAndOrphanedKeys(null)
                        renderPairingState(TrialBootstrapState.Unpaired(error.reason))
                        statusText.text = error.reason.hebrewMessage + " הזהות המקומית נוקתה."
                    } else if (error is PairingException &&
                        error.reason == PairingFailureReason.PAIRING_MISSING
                    ) {
                        refreshPairingState()
                        statusText.text = error.reason.hebrewMessage
                    } else {
                        statusText.text = if (error is PairingException) {
                            error.reason.hebrewMessage
                        } else {
                            "טעינת זהות ה־mTLS נכשלה — נכשל סגור."
                        }
                    }
                    updateConnectionButtons()
                }
            }
        }
    }

    private var screenGeneration = 0L
    private val shownRequests = mutableSetOf<String>()

    override fun onResume() {
        super.onResume()
        val generation = ++screenGeneration
        fun discover() {
            if (generation != screenGeneration) return
            val client = currentClient
            if (client != null && activeRuntime == null && waiting == null && hasWindowFocus()) {
                workExecutor.execute {
                    val result = runCatching { client.listSessions() }
                    mainHandler.post {
                        if (generation != screenGeneration) return@post
                        if (client === currentClient && activeRuntime == null && waiting == null && hasWindowFocus()) {
                            val sessions = result.getOrNull()
                            if (sessions != null) {
                                if (sessions != currentSessions) {
                                    currentSessions = sessions
                                    renderSessions()
                                }
                                sessions.singleOrNull { it.state == "pending_approval" && !it.tvPhysicalApproved &&
                                    it.sessionId !in retiredSessionIds && it.sessionId !in shownRequests }
                                    ?.let { showPhysicalApprovalDialog(it) }
                            } else if (result.exceptionOrNull()?.let { isAuthRejection(it) } == true) {
                                handleServerRevocation()
                            }
                        }
                        mainHandler.postDelayed({ discover() }, 1500L)
                    }
                }
            } else mainHandler.postDelayed({ discover() }, 1500L)
        }
        if (pairedState != null && currentClient == null) connectAndLoadSessions()
        mainHandler.postDelayed({ discover() }, 1000L)
    }

    override fun onPause() {
        screenGeneration++
        cancelWait()
        super.onPause()
    }

    private fun refreshSessions() {
        if (activeRuntime != null) return
        val client = currentClient
        if (client == null) {
            statusText.text = "אין חיבור מאומת; לחץ «טען סשנים מהשרת» לאחר צימוד מאושר."
            return
        }
        loadSessionsWith(client)
    }

    private fun loadSessionsWith(client: TrialHubClient) {
        updateConnectionButtons()
        workExecutor.execute {
            val result = runCatching { client.listSessions() }
            mainHandler.post {
                result.onSuccess { sessions ->
                    currentSessions = sessions
                    renderSessions()
                    statusText.text = if (currentSessions.isEmpty()) {
                        "אין סשנים משויכים לטלוויזיה הזו."
                    } else {
                        "נטענו ${currentSessions.size} סשנים. אישור הטלוויזיה הוא פיזי ומקומי בלבד."
                    }
                }.onFailure { error ->
                    if (isAuthRejection(error)) {
                        handleServerRevocation()
                        return@post
                    }
                    statusText.text = "טעינת הסשנים נכשלה או שהאימות/TLS נדחו — נכשל סגור."
                }
                updateConnectionButtons()
            }
        }
    }

    private fun renderSessions() {
        sessionContainer.removeAllViews()
        if (currentSessions.isEmpty()) return
        for (session in currentSessions.filter { it.state != "stopped" }) {
            val block = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(8), dp(8), dp(8))
                setBackgroundColor(Color.argb(120, 32, 42, 52))
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
            val summary = buildString {
                append("מצב: ").append(session.state)
                if (session.tvPhysicalApproved) append(" · אושר פיזית")
                if (session.iosConsentGranted) append(" · הסכמת טלפון")
                if (session.stopReason != null) append(" · סיבה: ").append(session.stopReason)
            }
            block.addView(TextView(this).apply {
                text = summary
                textSize = 14f
                setTextColor(Color.WHITE)
            })
            val runtimeActive = activeRuntime != null
            val retired = session.sessionId in retiredSessionIds
            if (session.state == "pending_approval" && !session.tvPhysicalApproved && !runtimeActive) {
                block.addView(Button(this).apply {
                    text = "אישור פיזי לבקשת שיקוף"
                    setOnClickListener { showPhysicalApprovalDialog(session) }
                })
                block.addView(Button(this).apply {
                    text = "דחה בקשה (עצור בצד הטלוויזיה)"
                    setOnClickListener { explicitReject(session) }
                })
            }
            if (session.state == "ready") {
                block.addView(TextView(this).apply {
                    text = "ממתין להסכמה ולהתחלה מהטלפון."
                    textSize = 13f
                    setTextColor(Color.rgb(200, 205, 210))
                })
            }
            if (session.tvPhysicalApproved && session.state in setOf("ready", "pending_approval") && !retired) {
                block.addView(Button(this).apply {
                    text = if (waiting?.sessionId == session.sessionId) "ממתין לשידור מהטלפון" else "הכן קליטה למשך דקה"
                    isEnabled = !runtimeActive && waiting == null
                    setOnClickListener { requestStart(session) }
                })
            }
            if (session.state == "active" && session.mediaAllowed && !session.stopRequired) {
                block.addView(Button(this).apply {
                    text = if (retired) "הסשן הופסק ולא ניתן להפעלה מחדש" else "התחל קליטה (פעולה מפורשת)"
                    isEnabled = !runtimeActive && !retired
                    setOnClickListener { requestStart(session) }
                })
            }
            if (session.state == "stopped") {
                block.addView(TextView(this).apply {
                    text = "הסשן הסתיים. נדרש סשן חדש ואישורים חדשים."
                    textSize = 13f
                    setTextColor(Color.rgb(200, 205, 210))
                })
            }
            sessionContainer.addView(block)
        }
    }

    private fun showPhysicalApprovalDialog(session: TrialSessionStatus) {
        shownRequests.add(session.sessionId)
        var handled = false
        val dialog = AlertDialog.Builder(this)
            .setTitle("לאפשר שיקוף מהטלפון?")
            .setMessage("אישור יכין את הטלוויזיה לדקה. השידור יתחיל רק כשתשתפו את המסך בטלפון.")
            .setPositiveButton("אשר") { _, _ ->
                handled = true
                performApproval(session, ApprovalUserAction.EXPLICIT_APPROVE)
            }
            .setNegativeButton("דחה") { _, _ ->
                handled = true
                performApproval(session, ApprovalUserAction.EXPLICIT_REJECT)
            }
            .setOnCancelListener {
                if (!handled) performApproval(session, ApprovalUserAction.DISMISS)
            }
            .create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
    }

    private fun performApproval(session: TrialSessionStatus, action: ApprovalUserAction) {
        when (PhysicalApprovalPolicy.outcome(action)) {
            ApprovalOutcome.SEND_PHYSICAL_APPROVAL -> {
                val client = currentClient
                if (client == null) {
                    statusText.text = "אין חיבור מאומת לשרת."
                    return
                }
                val generation = screenGeneration
                statusText.text = "שולח אישור פיזי..."
                workExecutor.execute {
                    val result = runCatching { client.approvePhysical(session.sessionId) }
                    mainHandler.post {
                        result.onSuccess { updated ->
                            currentSessions = currentSessions.map {
                                if (it.sessionId == updated.sessionId) updated else it
                            }
                            renderSessions()
                            if (generation == screenGeneration && currentClient === client &&
                                updated.sessionId == session.sessionId) requestStart(updated)
                        }.onFailure { error ->
                            if (isAuthRejection(error)) {
                                handleServerRevocation()
                                return@post
                            }
                            statusText.text = "שליחת האישור נדחתה — נכשל סגור."
                        }
                    }
                }
            }
            ApprovalOutcome.SEND_EXPLICIT_REJECT -> explicitReject(session)
            ApprovalOutcome.NO_ACTION -> {
                statusText.text = "לא נשלח אישור (ברירת מחדל: דחייה)."
            }
        }
    }

    private fun explicitReject(session: TrialSessionStatus) {
        val client = currentClient ?: return
        retiredSessionIds.add(session.sessionId)
        statusText.text = "שולח עצירה/דחייה לשרת..."
        workExecutor.execute {
            val result = runCatching { client.stopAction(session.sessionId, TrialStopAction.STOP) }
            mainHandler.post {
                result.onSuccess { updated ->
                    currentSessions = currentSessions.map {
                        if (it.sessionId == updated.sessionId) updated else it
                    }
                    renderSessions()
                    statusText.text = "הבקשה נדחתה והסשן הופסק."
                }.onFailure { error ->
                    if (isAuthRejection(error)) {
                        handleServerRevocation()
                        return@post
                    }
                    statusText.text = "הדחייה המקומית נרשמה; שליחת העצירה לשרת נכשלה."
                }
            }
        }
    }

    private var waiting: TrialSessionStatus? = null
    private var waitGeneration = 0L

    private fun cancelWait() {
        waitGeneration++
        if (waiting == null) return
        waiting = null
        stopButton.isEnabled = false
        renderSessions()
    }

    private fun requestStart(session: TrialSessionStatus) {
        if (activeRuntime != null || waiting != null || !session.tvPhysicalApproved ||
            session.sessionId in retiredSessionIds) return
        val client = currentClient ?: return
        val generation = ++waitGeneration
        val deadline = android.os.SystemClock.elapsedRealtime() + 60_000L
        waiting = session
        stopButton.isEnabled = true
        statusText.text = "ממתין עד דקה. התחילו שידור בטלפון."
        renderSessions()
        fun poll() {
            if (generation != waitGeneration) return
            if (currentClient !== client || android.os.SystemClock.elapsedRealtime() >= deadline) {
                cancelWait()
                statusText.text = "ההמתנה הסתיימה. נדרשת הפעלה מפורשת."
                return
            }
            workExecutor.execute {
                val result = runCatching {
                    val fresh = client.getStatus(session.sessionId)
                    check(fresh.sessionId == session.sessionId && fresh.tvPhysicalApproved && !fresh.autoRestart)
                    when (fresh.state) {
                        "pending_approval", "ready" -> null
                        "active" -> {
                            check(fresh.mediaAllowed && !fresh.stopRequired && fresh.iosConsentGranted)
                            val signal = client.getSignaling(session.sessionId)
                            if (signal.offer == null) null else fresh to signal
                        }
                        else -> error("session_closed")
                    }
                }
                mainHandler.post {
                    if (generation != waitGeneration) return@post
                    if (currentClient !== client || activeRuntime != null || session.sessionId in retiredSessionIds ||
                        android.os.SystemClock.elapsedRealtime() >= deadline || result.isFailure) {
                        cancelWait()
                        if (result.exceptionOrNull()?.let { isAuthRejection(it) } == true) handleServerRevocation()
                        else statusText.text = "הקליטה לא התחילה. בדקו את מצב הבקשה."
                        return@post
                    }
                    val pair = result.getOrNull()
                    if (pair == null) mainHandler.postDelayed({ poll() }, 400L)
                    else {
                        cancelWait()
                        startRuntime(client, pair.first, pair.second)
                    }
                }
            }
        }
        poll()
    }

    private fun startRuntime(
        client: TrialHubClient,
        status: TrialSessionStatus,
        signaling: TrialSignalingPayload,
    ) {
        val runtime = TrialSessionRuntime(
            context = this,
            container = videoContainer,
            client = client,
            status = status,
            initialSignaling = signaling,
            reportStop = { action -> reportStopBestEffort(client, status.sessionId, action) },
            onState = { message -> statusText.text = message },
            onStopped = { reason -> mainHandler.post { handleRuntimeStopped(reason) } },
            onAuthorizationRejected = { mainHandler.post { handleServerRevocation() } },
        )
        activeSessionId = status.sessionId
        val started = runtime.start()
        if (!started) {
            retiredSessionIds.add(status.sessionId)
            activeSessionId = null
            statusText.text = "הפעלת מקלט WebRTC נכשלה — נכשל סגור."
            stopButton.isEnabled = false
            return
        }
        activeRuntime = runtime
        stopButton.isEnabled = true
        updateConnectionButtons()
        renderSessions()
    }

    private fun handleRuntimeStopped(reason: io.github.davidrotner.masach.remote.mirroring.MirroringStopReason?) {
        val wasActive = activeRuntime != null || activeSessionId != null
        activeSessionId?.let { retiredSessionIds.add(it) }
        activeSessionId = null
        if (activeRuntime != null) {
            activeRuntime = null
        }
        stopButton.isEnabled = false
        if (wasActive) {
            statusText.text = "השידור הופסק ונוקה (${reason?.wireValue ?: "stopped"}). אין חידוש אוטומטי; נדרש סשן חדש."
        }
        updateConnectionButtons()
        renderSessions()
    }

    private fun reportStopBestEffort(client: TrialHubClient, sessionId: String, action: TrialStopAction) {
        workExecutor.execute {
            runCatching { client.stopAction(sessionId, action) }
        }
    }

    private fun stopForDeviceLock() {
        cancelWait()
        val runtime = activeRuntime
        if (runtime == null) return
        activeRuntime = null
        activeSessionId?.let { retiredSessionIds.add(it) }
        activeSessionId = null
        stopButton.isEnabled = false
        statusText.text = "המכשיר ננעל — השידור נוקה והופסק."
        runtime.stopLocked()
    }

    private companion object {
        val TRANSIENT_REASONS: Set<PairingFailureReason> = setOf(
            PairingFailureReason.NETWORK_UNAVAILABLE,
            PairingFailureReason.INSECURE_TRANSPORT,
            PairingFailureReason.HTTPS_REQUIRED,
            PairingFailureReason.RATE_LIMITED,
        )
        val OWNER_TERMINAL_REASONS: Set<PairingFailureReason> = setOf(
            PairingFailureReason.CLAIM_EXPIRED,
            PairingFailureReason.CLAIM_REJECTED,
            PairingFailureReason.CLAIM_CONSUMED,
            PairingFailureReason.APPROVAL_EXPIRED,
            PairingFailureReason.INVALID_RESPONSE,
            PairingFailureReason.IDENTITY_INVALID,
            PairingFailureReason.PROTOCOL_MISMATCH,
            PairingFailureReason.HTTP_ERROR,
        )
    }
}
