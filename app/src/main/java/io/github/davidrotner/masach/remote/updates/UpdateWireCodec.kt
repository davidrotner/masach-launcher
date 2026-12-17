package io.github.davidrotner.masach.remote.updates

import io.github.davidrotner.masach.remote.commands.CommandContract
import io.github.davidrotner.masach.remote.commands.TerminalStatus
import io.github.davidrotner.masach.remote.commands.UpdateRejection
import io.github.davidrotner.masach.remote.commands.UpdateRejectionCode
import io.github.davidrotner.masach.remote.commands.UpdateTerminal
import java.time.Instant
import java.time.format.DateTimeFormatter

/** Result of strict closed wire encoding; rejected output is never partially returned. */
sealed interface UpdateWireResult {
    data class Encoded(val json: String) : UpdateWireResult
    data class Rejected(val reason: UpdateWireRejection) : UpdateWireResult
}

enum class UpdateWireRejection {
    INVALID_FIELD,
    MESSAGE_TOO_LARGE,
}

/** Shared contract constants and strict field validation for update wire models. */
internal object UpdateContractRules {
    const val PROTOCOL_VERSION = "1.0"
    const val MAX_FRAME_BYTES = 65_536
    const val MAX_VERSION_CODE = 2_100_000_000
    const val MAX_UPDATE_BYTES = 524_288_000L
    const val MIN_VERSION_CODE = 1
    const val MIN_BYTES = 1L
    const val MIN_TIMESTAMP_LENGTH = 20
    const val MAX_TIMESTAMP_LENGTH = 40

    private val SEMVER = Regex("^[0-9]+\\.[0-9]+\\.[0-9]+(-[0-9A-Za-z.-]{1,32})?$")
    private val STABLE_RELEASE_TAG = Regex("^tv-v[0-9]+\\.[0-9]+\\.[0-9]+$")
    private val SHA256 = Regex("^[0-9a-f]{64}$")
    private val GIT_REVISION = Regex("^[0-9a-f]{7,40}$")
    private val TIMESTAMP =
        Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z$")

    fun isValidVersionCode(value: Int): Boolean = value in MIN_VERSION_CODE..MAX_VERSION_CODE

    fun isValidVersionName(value: String): Boolean = value.length in 1..64 && SEMVER.matches(value)

    fun isValidStableVersionName(value: String): Boolean =
        value.length in 1..60 && Regex("^[0-9]+\\.[0-9]+\\.[0-9]+$").matches(value)

    fun isValidChannel(channel: ContractChannel): Boolean = channel == ContractChannel.STABLE ||
        channel == ContractChannel.BETA || channel == ContractChannel.DEBUG

    fun isValidGitRevision(value: String?): Boolean =
        value == null || value == "unknown" || GIT_REVISION.matches(value)

    fun isValidSha256(value: String?): Boolean = value == null || SHA256.matches(value)

    fun isValidReleaseTag(value: String): Boolean =
        value.length in 8..64 && STABLE_RELEASE_TAG.matches(value)

    fun formatTimestamp(instant: Instant): String? {
        val formatted = try {
            DateTimeFormatter.ISO_INSTANT.format(instant)
        } catch (_: RuntimeException) {
            return null
        }
        if (formatted.length !in MIN_TIMESTAMP_LENGTH..MAX_TIMESTAMP_LENGTH) return null
        if (!TIMESTAMP.matches(formatted)) return null
        return formatted
    }

    fun isValidTimestamp(instant: Instant): Boolean = formatTimestamp(instant) != null

    fun isValidUpdateState(state: ContractUpdateState): Boolean {
        if (state.schemaVersion != ContractUpdateState.SCHEMA_VERSION) return false
        if (state.revision < 0L) return false
        if (state.installPolicy != UPDATE_INSTALL_POLICY) return false
        if (!isValidTimestamp(state.updatedAt)) return false

        val installed = state.installed
        if (!isValidVersionName(installed.versionName)) return false
        if (!isValidVersionCode(installed.versionCode)) return false
        if (!isValidChannel(installed.channel)) return false
        if (!isValidGitRevision(installed.gitRevision)) return false

        if (!isValidTimestamp(state.autoUpdate.updatedAt)) return false

        val check = state.lastCheck
        when (check.status) {
            ContractCheckStatus.NEVER -> {
                if (check.checkedAt != null || check.errorCode != null) return false
            }
            ContractCheckStatus.IN_PROGRESS -> {
                if (check.checkedAt != null && !isValidTimestamp(check.checkedAt)) return false
                if (check.errorCode != null) return false
            }
            ContractCheckStatus.SUCCEEDED -> {
                if (check.checkedAt == null || !isValidTimestamp(check.checkedAt)) return false
                if (check.errorCode != null) return false
            }
            ContractCheckStatus.FAILED -> {
                if (check.checkedAt != null && !isValidTimestamp(check.checkedAt)) return false
                if (check.errorCode == null) return false
            }
        }

        val available = state.availableUpdate
        if (available != null) {
            if (!isValidStableVersionName(available.versionName)) return false
            if (!isValidVersionCode(available.versionCode)) return false
            if (available.versionCode <= installed.versionCode) return false
            if (available.channel != ContractChannel.STABLE) return false
            if (available.sizeBytes !in MIN_BYTES..MAX_UPDATE_BYTES) return false
            if (!isValidReleaseTag(available.releaseTag)) return false
            if (available.releaseTag != "tv-v${available.versionName}") return false
        }

        val download = state.download
        if (download.bytesDownloaded !in 0L..MAX_UPDATE_BYTES) return false
        if (download.totalBytes != null && download.totalBytes !in MIN_BYTES..MAX_UPDATE_BYTES) {
            return false
        }
        if (download.totalBytes != null && download.bytesDownloaded > download.totalBytes) return false
        if (!isValidSha256(download.verifiedSha256)) return false
        if (download.startedAt != null && !isValidTimestamp(download.startedAt)) return false
        if (download.completedAt != null && !isValidTimestamp(download.completedAt)) return false
        when (download.status) {
            ContractDownloadStatus.NONE -> {
                if (download.bytesDownloaded != 0L ||
                    download.verifiedSha256 != null ||
                    download.startedAt != null ||
                    download.completedAt != null ||
                    download.errorCode != null
                ) {
                    return false
                }
            }
            ContractDownloadStatus.READY -> {
                if (download.verifiedSha256 == null ||
                    download.completedAt == null ||
                    download.totalBytes == null ||
                    download.errorCode != null
                ) {
                    return false
                }
                if (download.bytesDownloaded != download.totalBytes) return false
            }
            ContractDownloadStatus.FAILED -> {
                if (download.errorCode == null || download.verifiedSha256 != null) return false
            }
            ContractDownloadStatus.CANCELLED -> {
                if (download.verifiedSha256 != null) return false
                if (download.errorCode != null && download.errorCode != ContractUpdateErrorCode.CANCELLED) {
                    return false
                }
            }
            ContractDownloadStatus.DOWNLOADING,
            ContractDownloadStatus.VERIFYING,
            -> {
                if (download.errorCode != null ||
                    download.verifiedSha256 != null ||
                    download.completedAt != null
                ) {
                    return false
                }
            }
        }

        val install = state.install
        if (install.approvalPolicy != UPDATE_INSTALL_POLICY) return false
        if (install.requestedVersionCode != null && !isValidVersionCode(install.requestedVersionCode)) {
            return false
        }
        if (install.verifiedVersionCode != null && !isValidVersionCode(install.verifiedVersionCode)) {
            return false
        }
        if (install.approvedAt != null && !isValidTimestamp(install.approvedAt)) return false
        if (install.installerOpenedAt != null && !isValidTimestamp(install.installerOpenedAt)) return false
        if (install.verifiedAt != null && !isValidTimestamp(install.verifiedAt)) return false
        when (install.status) {
            ContractInstallStatus.IDLE -> {
                if (install.verifiedVersionCode != null ||
                    install.verifiedAt != null ||
                    install.errorCode != null
                ) {
                    return false
                }
            }
            ContractInstallStatus.APPROVAL_AVAILABLE -> {
                if (install.requestedVersionCode == null ||
                    install.approvedAt != null ||
                    install.installerOpenedAt != null ||
                    install.verifiedVersionCode != null ||
                    install.verifiedAt != null ||
                    install.errorCode != null
                ) {
                    return false
                }
            }
            ContractInstallStatus.AWAITING_TV_APPROVAL -> {
                if (install.requestedVersionCode == null ||
                    install.approvedAt != null ||
                    install.installerOpenedAt != null ||
                    install.verifiedVersionCode != null ||
                    install.verifiedAt != null ||
                    install.errorCode != null
                ) {
                    return false
                }
            }
            ContractInstallStatus.INSTALLING -> {
                if (install.requestedVersionCode == null ||
                    install.approvedAt == null ||
                    install.installerOpenedAt == null ||
                    install.verifiedVersionCode != null ||
                    install.verifiedAt != null ||
                    install.errorCode != null
                ) {
                    return false
                }
            }
            ContractInstallStatus.INSTALLED_UNVERIFIED -> {
                if (install.requestedVersionCode == null ||
                    install.installerOpenedAt == null ||
                    install.verifiedVersionCode != null ||
                    install.verifiedAt != null ||
                    install.errorCode != null
                ) {
                    return false
                }
            }
            ContractInstallStatus.VERIFIED -> {
                if (install.requestedVersionCode == null ||
                    install.approvedAt == null ||
                    install.installerOpenedAt == null ||
                    install.verifiedVersionCode == null ||
                    install.verifiedAt == null ||
                    install.errorCode != null
                ) {
                    return false
                }
                if (install.verifiedVersionCode != install.requestedVersionCode) return false
            }
            ContractInstallStatus.FAILED -> {
                if (install.errorCode == null) return false
                if (install.verifiedVersionCode != null || install.verifiedAt != null) return false
            }
        }

        val verification = state.verification
        if (verification.expectedVersionCode != null &&
            !isValidVersionCode(verification.expectedVersionCode)
        ) {
            return false
        }
        if (verification.reportedVersionCode != null &&
            !isValidVersionCode(verification.reportedVersionCode)
        ) {
            return false
        }
        if (verification.verifiedAt != null && !isValidTimestamp(verification.verifiedAt)) return false
        when (verification.status) {
            ContractVerificationStatus.VERIFIED -> {
                if (install.status != ContractInstallStatus.VERIFIED) return false
                val expected = verification.expectedVersionCode ?: return false
                val reported = verification.reportedVersionCode ?: return false
                if (verification.verifiedAt == null) return false
                if (reported != expected) return false
                if (install.verifiedVersionCode != reported) return false
                if (installed.versionCode != reported) return false
            }
            ContractVerificationStatus.UNVERIFIED,
            ContractVerificationStatus.AWAITING_REPORT,
            -> {
                if (verification.verifiedAt != null) return false
                if (install.status == ContractInstallStatus.VERIFIED) return false
                if (verification.status == ContractVerificationStatus.AWAITING_REPORT &&
                    verification.expectedVersionCode == null
                ) {
                    return false
                }
            }
        }
        return true
    }
}

/**
 * Strict bounded dependency-free encoder for TV-to-hub update WSS messages.
 *
 * Output is closed (only contract fields in fixture order), compact, UTF-8,
 * validated before encoding and capped at the 65536-byte WSS frame limit. It
 * never emits engine paths, URLs, release notes, signed metadata, keys,
 * pending-install request ids or other private data.
 */
object UpdateWireCodec {
    fun encodeUpdateResult(
        deviceId: String,
        instanceId: String,
        terminal: UpdateTerminal,
    ): UpdateWireResult {
        if (!CommandContract.isOpaqueId(deviceId)) {
            return UpdateWireResult.Rejected(UpdateWireRejection.INVALID_FIELD)
        }
        if (!CommandContract.isOpaqueId(instanceId)) {
            return UpdateWireResult.Rejected(UpdateWireRejection.INVALID_FIELD)
        }
        if (!CommandContract.isOpaqueId(terminal.requestId)) {
            return UpdateWireResult.Rejected(UpdateWireRejection.INVALID_FIELD)
        }
        if (terminal.sequence < 1) {
            return UpdateWireResult.Rejected(UpdateWireRejection.INVALID_FIELD)
        }
        val completedAt = UpdateContractRules.formatTimestamp(terminal.completedAt)
            ?: return UpdateWireResult.Rejected(UpdateWireRejection.INVALID_FIELD)
        if (!isValidTerminalStatus(terminal.status, terminal.rejection)) {
            return UpdateWireResult.Rejected(UpdateWireRejection.INVALID_FIELD)
        }
        val action = when (terminal.action.wire) {
            "check", "setMode", "requestDownload" -> terminal.action.wire
            else -> return UpdateWireResult.Rejected(UpdateWireRejection.INVALID_FIELD)
        }

        val json = buildString(256) {
            append('{')
            append("\"type\":\"update.result\",")
            append("\"protocolVersion\":\"").append(UpdateContractRules.PROTOCOL_VERSION).append("\",")
            append("\"deviceId\":").append(quote(deviceId)).append(',')
            append("\"instanceId\":").append(quote(instanceId)).append(',')
            append("\"requestId\":").append(quote(terminal.requestId)).append(',')
            append("\"sequence\":").append(terminal.sequence).append(',')
            append("\"action\":").append(quote(action)).append(',')
            append("\"status\":").append(quote(terminal.status.wire)).append(',')
            append("\"completedAt\":").append(quote(completedAt)).append(',')
            append("\"duplicate\":").append(terminal.duplicate).append(',')
            append("\"rejection\":")
            val rejection = terminal.rejection
            if (rejection == null) {
                append("null")
            } else {
                append("{\"code\":").append(quote(rejection.code.wire))
                append(",\"retryable\":").append(rejection.retryable).append('}')
            }
            append('}')
        }
        return bounded(json)
    }

    fun encodeUpdateState(
        deviceId: String,
        instanceId: String,
        state: ContractUpdateState,
    ): UpdateWireResult {
        if (!CommandContract.isOpaqueId(deviceId)) {
            return UpdateWireResult.Rejected(UpdateWireRejection.INVALID_FIELD)
        }
        if (!CommandContract.isOpaqueId(instanceId)) {
            return UpdateWireResult.Rejected(UpdateWireRejection.INVALID_FIELD)
        }
        if (!UpdateContractRules.isValidUpdateState(state)) {
            return UpdateWireResult.Rejected(UpdateWireRejection.INVALID_FIELD)
        }
        val updatedAt = UpdateContractRules.formatTimestamp(state.updatedAt)
            ?: return UpdateWireResult.Rejected(UpdateWireRejection.INVALID_FIELD)
        val autoUpdatedAt = UpdateContractRules.formatTimestamp(state.autoUpdate.updatedAt)
            ?: return UpdateWireResult.Rejected(UpdateWireRejection.INVALID_FIELD)

        val json = buildString(1024) {
            append('{')
            append("\"type\":\"update.state\",")
            append("\"protocolVersion\":\"").append(UpdateContractRules.PROTOCOL_VERSION).append("\",")
            append("\"deviceId\":").append(quote(deviceId)).append(',')
            append("\"instanceId\":").append(quote(instanceId)).append(',')
            append("\"updateState\":{")
            append("\"schemaVersion\":").append(state.schemaVersion).append(',')
            append("\"revision\":").append(state.revision).append(',')
            append("\"updatedAt\":").append(quote(updatedAt)).append(',')
            append("\"installPolicy\":").append(quote(state.installPolicy)).append(',')
            append("\"installed\":{")
            append("\"versionName\":").append(quote(state.installed.versionName)).append(',')
            append("\"versionCode\":").append(state.installed.versionCode).append(',')
            append("\"channel\":").append(quote(state.installed.channel.wire)).append(',')
            append("\"gitRevision\":")
            val revision = state.installed.gitRevision
            if (revision == null) append("null") else append(quote(revision))
            append("},")
            append("\"autoUpdate\":{")
            append("\"mode\":").append(quote(state.autoUpdate.mode.wire)).append(',')
            append("\"updatedAt\":").append(quote(autoUpdatedAt)).append("},")
            append("\"lastCheck\":{")
            append("\"status\":").append(quote(state.lastCheck.status.wire)).append(',')
            append("\"checkedAt\":")
            appendTimestampOrNull(state.lastCheck.checkedAt)
            append(",\"errorCode\":")
            appendErrorCodeOrNull(state.lastCheck.errorCode)
            append("},")
            append("\"availableUpdate\":")
            val available = state.availableUpdate
            if (available == null) {
                append("null")
            } else {
                append('{')
                append("\"versionName\":").append(quote(available.versionName)).append(',')
                append("\"versionCode\":").append(available.versionCode).append(',')
                append("\"channel\":").append(quote(available.channel.wire)).append(',')
                append("\"sizeBytes\":").append(available.sizeBytes).append(',')
                append("\"releaseTag\":").append(quote(available.releaseTag))
                append('}')
            }
            append(',')
            append("\"download\":{")
            val download = state.download
            append("\"status\":").append(quote(download.status.wire)).append(',')
            append("\"bytesDownloaded\":").append(download.bytesDownloaded).append(',')
            append("\"totalBytes\":")
            val total = download.totalBytes
            if (total == null) append("null") else append(total)
            append(",\"verifiedSha256\":")
            val sha = download.verifiedSha256
            if (sha == null) append("null") else append(quote(sha))
            append(",\"startedAt\":")
            appendTimestampOrNull(download.startedAt)
            append(",\"completedAt\":")
            appendTimestampOrNull(download.completedAt)
            append(",\"errorCode\":")
            appendErrorCodeOrNull(download.errorCode)
            append("},")
            append("\"install\":{")
            val install = state.install
            append("\"status\":").append(quote(install.status.wire)).append(',')
            append("\"approvalPolicy\":").append(quote(install.approvalPolicy)).append(',')
            append("\"requestedVersionCode\":")
            appendIntOrNull(install.requestedVersionCode)
            append(",\"approvedAt\":")
            appendTimestampOrNull(install.approvedAt)
            append(",\"installerOpenedAt\":")
            appendTimestampOrNull(install.installerOpenedAt)
            append(",\"verifiedVersionCode\":")
            appendIntOrNull(install.verifiedVersionCode)
            append(",\"verifiedAt\":")
            appendTimestampOrNull(install.verifiedAt)
            append(",\"errorCode\":")
            appendErrorCodeOrNull(install.errorCode)
            append("},")
            append("\"verification\":{")
            val verification = state.verification
            append("\"status\":").append(quote(verification.status.wire)).append(',')
            append("\"expectedVersionCode\":")
            appendIntOrNull(verification.expectedVersionCode)
            append(",\"reportedVersionCode\":")
            appendIntOrNull(verification.reportedVersionCode)
            append(",\"verifiedAt\":")
            appendTimestampOrNull(verification.verifiedAt)
            append("}")
            append("}}")
        }
        return bounded(json)
    }

    private fun isValidTerminalStatus(status: TerminalStatus, rejection: UpdateRejection?): Boolean =
        when (status) {
            TerminalStatus.APPLIED, TerminalStatus.CANCELLED -> rejection == null
            TerminalStatus.REJECTED -> rejection != null
        }

    private fun bounded(json: String): UpdateWireResult {
        val bytes = json.toByteArray(Charsets.UTF_8).size
        if (bytes > UpdateContractRules.MAX_FRAME_BYTES) {
            return UpdateWireResult.Rejected(UpdateWireRejection.MESSAGE_TOO_LARGE)
        }
        return UpdateWireResult.Encoded(json)
    }

    private fun StringBuilder.appendTimestampOrNull(value: Instant?) {
        if (value == null) {
            append("null")
        } else {
            val formatted = UpdateContractRules.formatTimestamp(value)
                ?: error("validated timestamp failed to format")
            append(quote(formatted))
        }
    }

    private fun StringBuilder.appendIntOrNull(value: Int?) {
        if (value == null) append("null") else append(value)
    }

    private fun StringBuilder.appendErrorCodeOrNull(value: ContractUpdateErrorCode?) {
        if (value == null) append("null") else append(quote(value.wire))
    }

    private fun quote(value: String): String {
        val out = StringBuilder(value.length + 2)
        out.append('"')
        for (ch in value) {
            when {
                ch == '"' -> out.append("\\\"")
                ch == '\\' -> out.append("\\\\")
                ch == '\b' -> out.append("\\b")
                ch == '\u000C' -> out.append("\\f")
                ch == '\n' -> out.append("\\n")
                ch == '\r' -> out.append("\\r")
                ch == '\t' -> out.append("\\t")
                ch.code < 0x20 || ch.code == 0x7F -> {
                    out.append("\\u")
                    out.append(ch.code.toString(16).padStart(4, '0'))
                }
                else -> out.append(ch)
            }
        }
        out.append('"')
        return out.toString()
    }
}
