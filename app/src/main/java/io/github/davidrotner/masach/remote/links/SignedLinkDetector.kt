package io.github.davidrotner.masach.remote.links

/**
 * Conservative hint that a public URL carries a signed/time-limited token.
 * Used only to require explicit approval before handing the raw URL to an
 * external browser; the flag itself is never logged or persisted.
 */
object SignedLinkDetector {
    private val SIGNED_QUERY_NAMES = setOf(
        "sig",
        "signature",
        "token",
        "auth",
        "access_token",
        "expires",
        "expire",
        "expiry",
        "key",
        "api_key",
        "apikey",
        "policy",
        "key-pair-id",
        "googleaccessid",
        "x-amz-signature",
        "x-amz-credential",
        "x-amz-security-token",
        "x-amz-expires",
        "x-goog-signature",
        "x-goog-credential",
        "x-goog-date",
        "x-goog-expires",
        "x-goog-signedheaders",
        "x-goog-algorithm",
        "hdnts",
        "hdnea",
        "sfn",
        "sigt",
        "skoid",
        "sktid"
    )

    fun looksSigned(link: ValidatedLink): Boolean {
        val names = link.queryParameterNames()
        if (names.any { it in SIGNED_QUERY_NAMES }) return true
        // Signed path tokens commonly look like high-entropy segments without
        // an extension (e.g. /<long-token>/video). Keep this heuristic narrow.
        val path = link.pathAndQuery.substringBefore('?')
        val segments = path.split('/')
        return segments.any { segment ->
            segment.length >= 48 && looksHighEntropyToken(segment)
        }
    }

    private fun looksHighEntropyToken(segment: String): Boolean {
        var letters = 0
        var digits = 0
        for (ch in segment) {
            when {
                ch in 'A'..'Z' || ch in 'a'..'z' -> letters++
                ch in '0'..'9' -> digits++
                ch == '-' || ch == '_' -> Unit
                else -> return false
            }
        }
        val total = segment.length
        return letters >= total / 4 && digits >= maxOf(4, total / 8)
    }
}
