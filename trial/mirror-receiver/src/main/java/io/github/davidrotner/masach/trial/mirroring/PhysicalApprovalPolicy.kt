package io.github.davidrotner.masach.trial.mirroring

enum class ApprovalUserAction {
    EXPLICIT_APPROVE,
    EXPLICIT_REJECT,
    DISMISS,
    BACK,
    TIMEOUT,
}

enum class ApprovalOutcome {
    SEND_PHYSICAL_APPROVAL,
    SEND_EXPLICIT_REJECT,
    NO_ACTION,
}

/**
 * Physical TV approval is opt-in only. Dismiss, back, outside touch, timeout
 * and absent input default to reject/no-action and never approve or start.
 */
object PhysicalApprovalPolicy {
    fun outcome(action: ApprovalUserAction): ApprovalOutcome = when (action) {
        ApprovalUserAction.EXPLICIT_APPROVE -> ApprovalOutcome.SEND_PHYSICAL_APPROVAL
        ApprovalUserAction.EXPLICIT_REJECT -> ApprovalOutcome.SEND_EXPLICIT_REJECT
        ApprovalUserAction.DISMISS,
        ApprovalUserAction.BACK,
        ApprovalUserAction.TIMEOUT,
        -> ApprovalOutcome.NO_ACTION
    }

    fun approvalRequestBody(): ByteArray = SignalingPolicy.encodePhysicalApproval()
}
