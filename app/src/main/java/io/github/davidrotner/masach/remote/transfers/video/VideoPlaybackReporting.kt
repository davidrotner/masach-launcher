package io.github.davidrotner.masach.remote.transfers.video

/**
 * Maps video receiver failure codes onto the closed, data-free error vocabulary
 * accepted by the shared WSS playback state (`TvPlaybackState`). No raw codec,
 * endpoint, digest or exception detail is ever sent to the coordinator/hub.
 */
internal fun safeVideoPlaybackErrorCode(failure: VideoTransferFailureCode?): String =
    when (failure) {
        VideoTransferFailureCode.UNSUPPORTED_CODEC,
        VideoTransferFailureCode.UNSUPPORTED_TRACKS,
        VideoTransferFailureCode.DRM_NOT_ALLOWED,
        VideoTransferFailureCode.HDR_NOT_ALLOWED,
        VideoTransferFailureCode.VIDEO_LIMITS_EXCEEDED,
        VideoTransferFailureCode.INVALID_DIMENSIONS,
        VideoTransferFailureCode.UNSUPPORTED_MEDIA_TYPE,
        VideoTransferFailureCode.INVALID_RECEIPT,
        VideoTransferFailureCode.RANGE_UNSUPPORTED,
        VideoTransferFailureCode.RANGE_NOT_SATISFIABLE,
        VideoTransferFailureCode.CONTENT_RANGE_MISMATCH,
        VideoTransferFailureCode.CONTENT_LENGTH_MISMATCH,
        VideoTransferFailureCode.SIZE_MISMATCH,
        VideoTransferFailureCode.INVALID_RANGE,
        VideoTransferFailureCode.LIMIT_EXCEEDED,
        -> "player_unsupported_format"

        VideoTransferFailureCode.UNAUTHORIZED,
        VideoTransferFailureCode.FORBIDDEN,
        VideoTransferFailureCode.TLS_VERIFICATION_FAILED,
        VideoTransferFailureCode.IDENTITY_CERTIFICATE_INVALID,
        VideoTransferFailureCode.REDIRECT_FORBIDDEN,
        VideoTransferFailureCode.ENDPOINT_REJECTED,
        -> "forbidden_target"

        VideoTransferFailureCode.NOT_APPROVED,
        VideoTransferFailureCode.GUEST_APPROVAL_SOURCE_NOT_PHYSICAL,
        VideoTransferFailureCode.GUEST_APPROVAL_MISMATCH,
        VideoTransferFailureCode.GUEST_APPROVAL_REJECTED,
        -> "approval_rejected"

        VideoTransferFailureCode.TRANSFER_EXPIRED -> "approval_expired"

        VideoTransferFailureCode.TRANSPORT_FAILURE,
        VideoTransferFailureCode.HTTP_ERROR,
        VideoTransferFailureCode.NOT_FOUND,
        VideoTransferFailureCode.CONFLICT,
        VideoTransferFailureCode.UNSUPPORTED_RESPONSE,
        VideoTransferFailureCode.UNSUPPORTED_CONTENT_ENCODING,
        -> "network_unavailable"

        VideoTransferFailureCode.BUSY,
        VideoTransferFailureCode.NOT_READY,
        VideoTransferFailureCode.PLAYER_ERROR,
        VideoTransferFailureCode.STALE_SESSION,
        VideoTransferFailureCode.INVALID_WIRE,
        VideoTransferFailureCode.CANCELLED,
        VideoTransferFailureCode.ROOM_MISMATCH,
        VideoTransferFailureCode.TARGET_DEVICE_MISMATCH,
        null,
        -> "device_busy"
    }

/** Truthful safe status string for stop/ended reporting (no media metadata). */
internal fun videoStoppedOutcome(reason: VideoTransferStopReason?): String =
    when (reason) {
        VideoTransferStopReason.PHYSICAL_STOP -> "physical_stop"
        VideoTransferStopReason.CONNECTION_LOST -> "connection_lost"
        VideoTransferStopReason.PAIRING_REVOKED -> "pairing_revoked"
        VideoTransferStopReason.AUTHORIZATION_REVOKED -> "authorization_revoked"
        VideoTransferStopReason.EXPIRED -> "expired"
        VideoTransferStopReason.IDENTITY_EXPIRED -> "identity_expired"
        VideoTransferStopReason.LIFECYCLE_STOP -> "lifecycle_stop"
        VideoTransferStopReason.GUEST_REJECTED -> "guest_rejected"
        VideoTransferStopReason.CANCELLED -> "cancelled"
        null -> "stopped"
    }
