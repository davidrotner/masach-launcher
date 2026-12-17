package io.github.davidrotner.masach.remote.pairing

import java.time.Duration

/**
 * Failure reasons exposed to UI/WSS integration. Messages are fixed Hebrew
 * strings and never contain pairing codes, poll secrets, keys, links or room
 * content.
 */
enum class PairingFailureReason(val code: String, val hebrewMessage: String) {
    INSECURE_TRANSPORT("insecure_transport", "החיבור לשרת אינו HTTPS מאומת. לא ניתן לצמד."),
    NETWORK_UNAVAILABLE("network_unavailable", "לא ניתן להגיע לשרת הבית. בדקו את החיבור ונסו שוב."),
    HTTP_ERROR("http_error", "השרת דחה את הבקשה. נסו שוב או צרו קשר עם מנהל הבית."),
    RATE_LIMITED("rate_limited", "יותר מדי ניסיונות. המתינו ונסו שוב."),
    INVALID_RESPONSE("invalid_response", "תשובת השרת אינה תקינה או אינה עומדת בחוזה. הצימוד נעצר."),
    CHALLENGE_EXPIRED("challenge_expired", "אתגר הצימוד פג. התחילו צימוד מחדש."),
    CODE_INVALID("code_invalid", "קוד הצימוד אינו בן שמונה ספרות."),
    CLAIM_EXPIRED("claim_expired", "קוד הצימוד או בקשת הצימוד פגו. פתחו קוד חדש."),
    CLAIM_REJECTED("claim_rejected", "הבקשה נדחתה. לא ניתנה הרשאה."),
    CLAIM_CONSUMED("claim_consumed", "בקשת הצימוד כבר נוצלה. יש להתחיל צימוד חדש."),
    IDENTITY_INVALID("identity_invalid", "שרשרת התעודות או המפתח הציבורי אינם תואמים. הצימוד נדחה."),
    KEY_LOST("key_lost", "מפתח הצימוד המקומי אבד. יש לצמד מחדש כדי לקבל מזהה חדש."),
    PAIRING_MISSING("pairing_missing", "הטלוויזיה אינה מצומדת כרגע."),
    CERTIFICATE_EXPIRED("certificate_expired", "תעודת הטלוויזיה פגה. יש לחדש או לצמד מחדש."),
    STORAGE_ERROR("storage_error", "לא ניתן לשמור או לקרוא את פרטי הצימוד המקומיים."),
    APPROVAL_EXPIRED("approval_expired", "חלון האישור פג. יש ליצור קוד צימוד חדש."),
    APPROVAL_NOT_ACTIVE("approval_not_active", "אין חלון אישור פיזי פעיל."),
    PROTOCOL_MISMATCH("protocol_version_mismatch", "גרסת הפרוטוקול אינה תואמת. יש לעדכן את האפליקציה."),
    UNSUPPORTED_KEY("unsupported_key", "מפתח הצימוד אינו EC P-256 תקין."),
    RENEWAL_MISMATCH("renewal_mismatch", "התעודה המחודשת אינה שייכת לאותו מכשיר וחדר."),
    RENEWAL_FAILED("renewal_failed", "חידוש התעודה נכשל. נסו שוב, ואם הבעיה נמשכת צמדו מחדש מהקונסולה."),
    HTTPS_REQUIRED("https_required", "נדרש שרת HTTPS בעל שם מאומת.");

    companion object {
        fun fromCode(code: String): PairingFailureReason? = values().firstOrNull { it.code == code }
    }
}

class PairingException(
    val reason: PairingFailureReason,
    val httpStatus: Int? = null,
    val serverErrorCode: String? = null,
    val supportCode: String? = null,
    val retryAfterSeconds: Int? = null,
    cause: Throwable? = null,
) : Exception(reason.hebrewMessage, cause) {
    init {
        // Keep a synthetic-safe support code only when it matches the contract.
        require(supportCode == null || SUPPORT_CODE.matches(supportCode)) { "bad support code" }
    }

    override fun toString(): String =
        "PairingException(reason=${reason.code}, httpStatus=$httpStatus, serverErrorCode=$serverErrorCode)"

    companion object {
        private val SUPPORT_CODE = Regex("^SUP-[A-Z0-9]{6}$")

        internal fun supportCodeOrNull(value: String?): String? =
            value?.takeIf { SUPPORT_CODE.matches(it) }
    }
}

/** Hard limits from contracts/v1/policies/constants.json and local UI bounds. */
data class PairingConfig(
    val challengeTtl: Duration = Duration.ofSeconds(120),
    val codeTtl: Duration = Duration.ofSeconds(120),
    val maxCumulativeAttempts: Int = 5,
    /** Small allowance for server/client clock drift while keeping lifetimes bounded. */
    val clockSkew: Duration = Duration.ofSeconds(5),
    /** Bound for the local physical approval modal (contract leaves exact value open). */
    val localApprovalWindow: Duration = Duration.ofSeconds(120),
    val connectTimeoutMs: Int = 10_000,
    val readTimeoutMs: Int = 15_000,
    /** Renewal challenge bound from contracts/v1 (<= 120 s). */
    val renewalChallengeTtl: Duration = Duration.ofSeconds(120),
    /** Server-side recovery grace after rotation; longer attempts require re-pairing. */
    val recoveryGrace: Duration = Duration.ofSeconds(300),
) {
    init {
        require(!challengeTtl.isNegative && !challengeTtl.isZero) { "challengeTtl" }
        require(challengeTtl <= Duration.ofSeconds(120)) { "challengeTtl exceeds contract" }
        require(!codeTtl.isNegative && !codeTtl.isZero) { "codeTtl" }
        require(codeTtl <= Duration.ofSeconds(120)) { "codeTtl exceeds contract" }
        require(maxCumulativeAttempts in 1..5) { "maxCumulativeAttempts must be <= 5" }
        require(!clockSkew.isNegative && clockSkew <= Duration.ofSeconds(30)) { "clockSkew" }
        require(!localApprovalWindow.isNegative && !localApprovalWindow.isZero) { "localApprovalWindow" }
        require(localApprovalWindow <= Duration.ofSeconds(120)) { "localApprovalWindow exceeds bound" }
        require(connectTimeoutMs in 1..30_000) { "connectTimeoutMs" }
        require(readTimeoutMs in 1..30_000) { "readTimeoutMs" }
        require(!renewalChallengeTtl.isNegative && !renewalChallengeTtl.isZero) { "renewalChallengeTtl" }
        require(renewalChallengeTtl <= Duration.ofSeconds(120)) { "renewalChallengeTtl exceeds contract" }
        require(!recoveryGrace.isNegative && !recoveryGrace.isZero) { "recoveryGrace" }
        require(recoveryGrace <= Duration.ofSeconds(300)) { "recoveryGrace exceeds contract" }
    }
}
