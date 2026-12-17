package io.github.davidrotner.masach.remote.pairing

import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

internal object PairingPatterns {
    val OPAQUE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$")
    val PAIRING_CODE = Regex("^[0-9]{8}$")
    val VERIFICATION_NUMBER = Regex("^[0-9]{6}$")
    val NONCE = Regex("^[A-Za-z0-9_-]{43}$")
    val POLL_SECRET = Regex("^[A-Za-z0-9_-]{32,128}$")
    val SHA256_HEX = Regex("^[0-9a-f]{64}$")
    val SEMVER = Regex("^[0-9]+\\.[0-9]+\\.[0-9]+(-[0-9A-Za-z.-]{1,32})?$")
    val GIT_REVISION = Regex("^[0-9a-f]{7,40}$")
}

internal object PairingValidation {
    const val PROTOCOL_VERSION = "1.0"

    fun requireProtocolVersion(map: Map<String, JsonValue>) {
        val version = (map["protocolVersion"] as? JsonValue.Str)?.value
        if (version != PROTOCOL_VERSION) {
            throw PairingException(PairingFailureReason.PROTOCOL_MISMATCH)
        }
    }

    fun requireString(map: Map<String, JsonValue>, name: String): String {
        val value = (map[name] as? JsonValue.Str)?.value
        if (value == null) throw invalid("missing_$name")
        return value
    }

    fun requirePattern(
        value: String,
        regex: Regex,
        reason: PairingFailureReason = PairingFailureReason.INVALID_RESPONSE,
    ): String {
        if (!regex.matches(value)) throw PairingException(reason)
        return value
    }

    fun parseTimestamp(value: String, reason: PairingFailureReason = PairingFailureReason.INVALID_RESPONSE): Instant {
        if (value.length !in 20..40) throw PairingException(reason)
        return try {
            Instant.parse(value)
        } catch (_: DateTimeParseException) {
            throw PairingException(reason)
        } catch (_: ArithmeticException) {
            throw PairingException(reason)
        }
    }

    fun requireTimestamp(map: Map<String, JsonValue>, name: String): Instant =
        parseTimestamp(requireString(map, name))

    /**
     * Expiry must be strictly in the future and no further than the contract
     * lifetime plus a small clock-skew allowance. This prevents an unbounded
     * pairing code/challenge lifetime returned by a compromised/buggy server.
     */
    fun requireBoundedDeadline(
        expiresAt: Instant,
        now: Instant,
        maxLifetime: Duration,
        skew: Duration,
        expiredReason: PairingFailureReason,
    ): Instant {
        if (!expiresAt.isAfter(now)) throw PairingException(expiredReason)
        val latest = try {
            now.plus(maxLifetime).plus(skew)
        } catch (_: ArithmeticException) {
            throw invalid("deadline_overflow")
        }
        if (expiresAt.isAfter(latest)) throw invalid("deadline_too_far")
        return expiresAt
    }

    fun requireRoomName(value: String): String {
        if (value.length !in 1..64) throw invalid("room_name_length")
        if (value.any { it.code < 0x20 || it.code == 0x7F }) throw invalid("room_name_control")
        return value
    }

    fun invalid(message: String = "invalid_response"): PairingException {
        if (message.startsWith("missing_") || message == "invalid_response") {
            return PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        return PairingException(PairingFailureReason.INVALID_RESPONSE)
    }
}
