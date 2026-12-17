package io.github.davidrotner.masach.remote.transfers.video

import io.github.davidrotner.masach.remote.pairing.PublicKeyJwk
import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import io.github.davidrotner.masach.remote.transfers.TransferApprovalDecision
import io.github.davidrotner.masach.remote.transfers.TransferApprovalRequest
import io.github.davidrotner.masach.remote.transfers.TransferApprovalSubmitResult
import io.github.davidrotner.masach.remote.transfers.TransferApprovalTransport
import io.github.davidrotner.masach.remote.transfers.TransferReceiverBinding
import io.github.davidrotner.masach.remote.transfers.TransferRequesterRole
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import javax.net.ssl.X509KeyManager

internal const val V_DEVICE = "dev_video_tv_000001"
internal const val V_ROOM = "room_video_living_01"
internal const val V_HUB = "https://hub.example.test"
internal const val V_CONNECTION = "conn_video_sync_0001"
internal const val V_INSTANCE = "inst_video_sync_0001"
internal const val V_APPROVAL = "trappr_video_00000001"
internal const val V_GRANT = "grant_video_guest_0001"
internal val V_T0: Instant = Instant.parse("2026-12-16T12:00:00Z")

internal class VideoTestClock(var now: Instant = V_T0) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
}

internal fun videoSha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun videoBinding(
    deviceId: String = V_DEVICE,
    roomId: String = V_ROOM,
    origin: String = V_HUB,
    notBefore: Instant = V_T0.minusSeconds(3_600),
    notAfter: Instant = V_T0.plusSeconds(86_400),
): TransferReceiverBinding = TransferReceiverBinding(
    deviceId = deviceId,
    roomId = roomId,
    roomName = "סלון וידאו",
    serverOrigin = ServerOrigin.parse(origin),
    notBefore = notBefore,
    notAfter = notAfter,
)

private class VideoStubKeyManager : X509KeyManager {
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseClientAlias(
        keyType: Array<out String>?,
        issuers: Array<out Principal>?,
        socket: java.net.Socket?,
    ): String? = null
    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseServerAlias(
        keyType: String?,
        issuers: Array<out Principal>?,
        socket: java.net.Socket?,
    ): String? = null
    override fun getCertificateChain(alias: String?): Array<X509Certificate>? = null
    override fun getPrivateKey(alias: String?): PrivateKey? = null
}

internal fun videoIdentity(
    origin: String = V_HUB,
    deviceId: String = V_DEVICE,
    roomId: String = V_ROOM,
    notBefore: Instant = V_T0.minusSeconds(3_600),
    notAfter: Instant = V_T0.plusSeconds(86_400),
): TvClientIdentity {
    val generator = KeyPairGenerator.getInstance("EC")
    generator.initialize(ECGenParameterSpec("secp256r1"))
    val pair = generator.generateKeyPair()
    return TvClientIdentity(
        serverOrigin = ServerOrigin.parse(origin),
        deviceId = deviceId,
        roomId = roomId,
        roomName = "סלון וידאו",
        keyAlias = "video-synthetic-test-key",
        publicKeyJwk = PublicKeyJwk.fromPublicKey(pair.public),
        certificateChainPem = listOf("-----BEGIN CERTIFICATE-----\nAA==\n-----END CERTIFICATE-----"),
        certificateFingerprintSha256 = "0".repeat(64),
        notBefore = notBefore,
        notAfter = notAfter,
        keyManager = VideoStubKeyManager(),
    )
}

internal fun syntheticVideoBytes(size: Int = 2_048): ByteArray =
    ByteArray(size) { index -> ((index * 31 + 7) % 251).toByte() }

internal fun videoReceipt(
    bytes: ByteArray = syntheticVideoBytes(),
    transferId: String = "transfer_video_00000001",
    receiptId: String = "receipt_video_00000001",
    targetDeviceId: String = V_DEVICE,
    sha256Override: String? = null,
    sizeOverride: Long? = null,
    readyAt: Instant = V_T0,
    expiresAt: Instant = V_T0.plusSeconds(900),
): VideoTransferReceipt = VideoTransferReceipt(
    receiptId = receiptId,
    transferId = transferId,
    targetDeviceId = targetDeviceId,
    mediaType = VideoTransferMediaType.MP4,
    sizeBytes = sizeOverride ?: bytes.size.toLong(),
    sha256 = sha256Override ?: videoSha256Hex(bytes),
    readyAt = readyAt,
    expiresAt = expiresAt,
)

internal fun videoIncoming(
    receipt: VideoTransferReceipt = videoReceipt(),
    roomId: String = V_ROOM,
    role: TransferRequesterRole = TransferRequesterRole.ROOM_OWNER,
    guestApprovalSatisfied: Boolean = false,
): VideoIncomingTransfer = VideoIncomingTransfer(
    receipt = receipt,
    roomId = roomId,
    requesterRole = role,
    guestApprovalSatisfied = guestApprovalSatisfied,
)

internal fun videoReadyFrame(
    receipt: VideoTransferReceipt = videoReceipt(),
    role: String = "room_owner",
    roomId: String = V_ROOM,
    deviceId: String = V_DEVICE,
    connectionId: String = V_CONNECTION,
    targetInstanceId: String = V_INSTANCE,
    mediaType: String = "video/mp4",
): String = buildString {
    append("{")
    append("\"type\":\"transfer.ready\",")
    append("\"protocolVersion\":\"1.0\",")
    append("\"connectionId\":\"$connectionId\",")
    append("\"targetInstanceId\":\"$targetInstanceId\",")
    append("\"deviceId\":\"$deviceId\",")
    append("\"roomId\":\"$roomId\",")
    append("\"requesterRole\":\"$role\",")
    append("\"receipt\":{")
    append("\"receiptId\":\"${receipt.receiptId}\",")
    append("\"transferId\":\"${receipt.transferId}\",")
    append("\"targetDeviceId\":\"${receipt.targetDeviceId}\",")
    append("\"mediaType\":\"$mediaType\",")
    append("\"sizeBytes\":${receipt.sizeBytes},")
    append("\"sha256\":\"${receipt.sha256}\",")
    append("\"readyAt\":\"${receipt.readyAt}\",")
    append("\"expiresAt\":\"${receipt.expiresAt}\"")
    append("}}")
}

internal fun videoApprovalFrame(
    requestId: String = V_APPROVAL,
    bytes: ByteArray = syntheticVideoBytes(),
    mediaType: String = "video/mp4",
    connectionId: String = V_CONNECTION,
    targetInstanceId: String = V_INSTANCE,
): String =
    """{"type":"transfer.approval_required","protocolVersion":"1.0","connectionId":"$connectionId","targetInstanceId":"$targetInstanceId","requestId":"$requestId","role":"guest_share","grantId":"$V_GRANT","approvalMode":"tv_physical_per_item","mediaType":"$mediaType","sizeBytes":${bytes.size},"sha256":"${videoSha256Hex(bytes)}"}"""

internal class FakeVideoRangeResponse(
    override val statusCode: Int = 206,
    headers: Map<String, List<String>> = emptyMap(),
    body: ByteArray = ByteArray(0),
    private val providedStream: InputStream? = null,
) : VideoRangeResponse {
    private val headerMap: Map<String, List<String>> =
        headers.mapKeys { it.key.lowercase() }
    override val bodyStream: InputStream = providedStream ?: ByteArrayInputStream(body)
    var closed: Boolean = false

    override fun headerValues(name: String): List<String> =
        headerMap[name.lowercase()].orEmpty()

    override fun close() {
        if (closed) return
        closed = true
        runCatching { bodyStream.close() }
    }
}

internal fun validRangeHeaders(
    start: Long,
    end: Long,
    total: Long,
    extra: Map<String, List<String>> = emptyMap(),
): Map<String, List<String>> = buildMap {
    put("Content-Type", listOf("application/octet-stream"))
    put("Content-Length", listOf((end - start + 1).toString()))
    put("Content-Range", listOf("bytes $start-$end/$total"))
    put("Accept-Ranges", listOf("bytes"))
    put("Cache-Control", listOf("no-store"))
    putAll(extra)
}

internal class RecordingVideoRangeTransport(
    var handler: (VideoRangeRequest) -> VideoRangeOpenResult = {
        VideoRangeOpenResult.Failed(VideoRangeTransportFailure.NETWORK_UNAVAILABLE)
    },
) : VideoRangeTransport {
    val requests = ArrayList<VideoRangeRequest>()
    override fun openRange(request: VideoRangeRequest): VideoRangeOpenResult {
        requests += request
        return handler(request)
    }
}

internal class FakeVideoPlaybackEngine : VideoPlaybackEngine {
    var attachedListener: VideoPlaybackListener? = null
    val opened = ArrayList<Triple<VideoPlaybackPlan, Boolean, VideoPlaybackListener?>>()
    var playCount = 0
    var pauseCount = 0
    var stopCount = 0
    val seeks = ArrayList<Long>()
    var positionMs: Long = 0L
    var reportedDurationMs: Long = -1L
    var throwOnOpen: Throwable? = null

    override fun setListener(listener: VideoPlaybackListener?) {
        attachedListener = listener
    }

    override fun open(plan: VideoPlaybackPlan, playWhenReady: Boolean) {
        throwOnOpen?.let { throw it }
        opened += Triple(plan, playWhenReady, attachedListener)
    }

    override fun play() {
        playCount += 1
    }

    override fun pause() {
        pauseCount += 1
    }

    override fun stop() {
        stopCount += 1
    }

    override fun seekTo(positionMs: Long) {
        this.positionMs = positionMs
        seeks += positionMs
    }

    override fun currentPositionMs(): Long = positionMs

    override fun durationMs(): Long = reportedDurationMs

    fun emitTracks(summary: VideoTrackSummary) = attachedListener?.onTracksChanged(summary)
    fun emitVideoSize(width: Int, height: Int) = attachedListener?.onVideoSizeChanged(width, height)
    fun emitDuration(durationMs: Long) = attachedListener?.onDurationChanged(durationMs)
    fun emitFirstFrame() = attachedListener?.onFirstFrameRendered()
    fun emitEnded() = attachedListener?.onPlaybackEnded()
    fun emitError(failure: VideoTransferFailureCode) = attachedListener?.onPlayerError(failure)
}

internal fun validTracks(
    width: Int = 1_920,
    height: Int = 1_080,
    frameRate: Float? = 30f,
    withAudio: Boolean = true,
): VideoTrackSummary = VideoTrackSummary(
    buildList {
        add(
            VideoTrackInfo(
                kind = VideoTrackKind.VIDEO,
                mimeType = "video/avc",
                width = width,
                height = height,
                frameRate = frameRate,
            )
        )
        if (withAudio) {
            add(
                VideoTrackInfo(
                    kind = VideoTrackKind.AUDIO,
                    mimeType = "audio/mp4a-latm",
                )
            )
        }
    },
)

internal class RecordingVideoCallbacks : VideoTransferPlaybackCallbacks {
    data class FirstFrame(val transferId: String, val at: Instant)
    var firstFrames = ArrayList<FirstFrame>()
    var ended = ArrayList<String>()
    var stopped = ArrayList<Pair<String?, VideoTransferStopReason>>()
    var failed = ArrayList<Pair<String?, VideoTransferFailureCode>>()

    override fun onFirstFrame(transferId: String, at: Instant) {
        firstFrames += FirstFrame(transferId, at)
    }

    override fun onEnded(transferId: String) {
        ended += transferId
    }

    override fun onStopped(transferId: String?, reason: VideoTransferStopReason) {
        stopped += transferId to reason
    }

    override fun onFailed(transferId: String?, failure: VideoTransferFailureCode) {
        failed += transferId to failure
    }
}

internal class RecordingVideoApprovalTransport(
    var handler: (TransferApprovalRequest) -> TransferApprovalSubmitResult = { request ->
        TransferApprovalSubmitResult.Decided(
            io.github.davidrotner.masach.remote.transfers.TransferApprovalDecisionResponse(
                requestId = request.requestId,
                decision = request.decision,
                decidedAt = V_T0,
            )
        )
    },
) : TransferApprovalTransport {
    val requests = ArrayList<TransferApprovalRequest>()
    override fun submitDecision(request: TransferApprovalRequest): TransferApprovalSubmitResult {
        requests += request
        return handler(request)
    }
}

internal fun approvalDecisionFor(request: TransferApprovalRequest): TransferApprovalSubmitResult =
    TransferApprovalSubmitResult.Decided(
        io.github.davidrotner.masach.remote.transfers.TransferApprovalDecisionResponse(
            requestId = request.requestId,
            decision = if (request.decision == TransferApprovalDecision.APPROVE) {
                TransferApprovalDecision.APPROVE
            } else {
                TransferApprovalDecision.REJECT
            },
            decidedAt = V_T0,
        )
    )
