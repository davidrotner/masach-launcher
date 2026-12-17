package io.github.davidrotner.masach.ui.remotehome

import android.content.Context
import io.github.davidrotner.masach.remote.linkdispatch.AndroidMainThreadRunner
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import io.github.davidrotner.masach.remote.transfers.OkHttpTransferApprovalTransport
import io.github.davidrotner.masach.remote.transfers.TransferReceiverBinding
import io.github.davidrotner.masach.remote.transfers.video.AndroidVideoTransferReceiver
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferServerSession
import java.time.Clock
import java.util.concurrent.Executor

/** One production Android video receiver + server session + typed delegate. */
internal class AndroidVideoRuntimeSession(
    val delegate: AndroidVideoRuntimeDelegate,
    val receiver: AndroidVideoTransferReceiver,
)

internal fun androidVideoMainThreadRunner(
    runner: AndroidMainThreadRunner,
): VideoMainThreadRunner = object : VideoMainThreadRunner {
    override fun <T> run(block: () -> T): T = runner.run(block)
}

/**
 * Builds the private-hub Android video receiver for exactly one paired session.
 * It is constructed only from a verified mTLS identity; the public hub URL is
 * never used. Production capability remains `video=false` until device QA.
 */
internal fun createAndroidVideoRuntimeSession(
    context: Context,
    identity: TvClientIdentity,
    clock: Clock,
    serialExecutor: Executor,
    workerExecutor: Executor,
    mainThread: VideoMainThreadRunner,
    hooks: VideoRuntimeHooks,
): AndroidVideoRuntimeSession {
    val appContext = context.applicationContext
    val binding = TransferReceiverBinding.fromIdentity(identity)
    val bridge = VideoRuntimePlaybackBridge(serialExecutor)
    val receiver = AndroidVideoTransferReceiver(
        context = appContext,
        identity = identity,
        clock = clock,
        callbacks = bridge.callbacks,
    )
    val session = VideoTransferServerSession(
        binding = binding,
        controller = receiver.controller,
        approvalTransport = OkHttpTransferApprovalTransport(identity, clock),
        clock = clock,
    )
    val delegate = AndroidVideoRuntimeDelegate(
        binding = binding,
        controller = receiver.controller,
        session = session,
        bridge = bridge,
        serialExecutor = serialExecutor,
        workerExecutor = workerExecutor,
        mainThread = mainThread,
        clock = clock,
        hooks = hooks,
        releaseReceiver = { receiver.release() },
    )
    return AndroidVideoRuntimeSession(delegate = delegate, receiver = receiver)
}
