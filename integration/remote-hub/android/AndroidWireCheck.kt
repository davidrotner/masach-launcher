// Test-only Kotlin harness compiled together with the real Android
// remote/commands sources. It parses captured hub WSS frames with the actual
// CommandWireParser and can feed those frames through one real CommandGate.
import io.github.davidrotner.masach.remote.commands.CommandAction
import io.github.davidrotner.masach.remote.commands.CommandGate
import io.github.davidrotner.masach.remote.commands.CommandParseException
import io.github.davidrotner.masach.remote.commands.CommandPorts
import io.github.davidrotner.masach.remote.commands.CommandRole
import io.github.davidrotner.masach.remote.commands.CommandWireParser
import io.github.davidrotner.masach.remote.commands.GateDecision
import io.github.davidrotner.masach.remote.commands.GuestLinkApprovalPrompt
import io.github.davidrotner.masach.remote.commands.HomeControlPort
import io.github.davidrotner.masach.remote.commands.HostState
import io.github.davidrotner.masach.remote.commands.LinkControlPort
import io.github.davidrotner.masach.remote.commands.LinkDisposition
import io.github.davidrotner.masach.remote.commands.LinkOpenRequest
import io.github.davidrotner.masach.remote.commands.LinkOpenResult
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalApprovalModalPort
import io.github.davidrotner.masach.remote.commands.NavigationDirection
import io.github.davidrotner.masach.remote.commands.PlayerControlPort
import io.github.davidrotner.masach.remote.commands.ServerMessage
import io.github.davidrotner.masach.remote.commands.StopPlaybackResult
import io.github.davidrotner.masach.remote.commands.UpdateCommandPort
import io.github.davidrotner.masach.remote.commands.UpdateMode
import io.github.davidrotner.masach.remote.commands.UpdatePortResult
import java.io.File
import java.time.Instant
import java.util.Base64

private class FakeHome : HomeControlPort {
    var calls = 0
    override fun navigate(direction: NavigationDirection) { calls++ }
    override fun select() { calls++ }
    override fun back() { calls++ }
    override fun openApp(packageId: String): Boolean {
        calls++
        return true
    }
}

private class FakeLink : LinkControlPort {
    var calls = 0
    override fun open(request: LinkOpenRequest): LinkOpenResult {
        calls++
        return LinkOpenResult.Opened(LinkDisposition.BUILT_IN_PLAYER_OPENING, handedOff = false)
    }
}

private class FakePlayer : PlayerControlPort {
    var calls = 0
    override fun stopPlayback(): StopPlaybackResult {
        calls++
        return StopPlaybackResult.Stopped
    }
}

private class FakeUpdate : UpdateCommandPort {
    var calls = 0
    override fun check(): UpdatePortResult {
        calls++
        return UpdatePortResult.Accepted
    }
    override fun setMode(mode: UpdateMode): UpdatePortResult {
        calls++
        return UpdatePortResult.Accepted
    }
    override fun requestDownload(): UpdatePortResult {
        calls++
        return UpdatePortResult.Accepted
    }
}

private class FakeApproval : LocalApprovalModalPort {
    var shown = 0
    override fun showGuestLinkApproval(prompt: GuestLinkApprovalPrompt): Boolean {
        shown++
        return true
    }
    override fun dismissApprovalModal(kind: LocalApprovalKind) {
        // no-op test sink
    }
}

private fun decode(value: String): String =
    String(Base64.getDecoder().decode(value), Charsets.UTF_8)

private fun kind(message: ServerMessage): String = when (message) {
    is ServerMessage.Command -> "Command"
    is ServerMessage.Cancel -> "Cancel"
    is ServerMessage.UpdateCommand -> "UpdateCommand"
}

private fun parseMode(file: File) {
    for (line in file.readLines(Charsets.UTF_8)) {
        if (line.isEmpty()) continue
        val parts = line.split('\t')
        val label = parts[0]
        val frame = decode(parts[1])
        try {
            val message = CommandWireParser.parseServerMessage(frame)
            println("$label\tOK\t${kind(message)}")
        } catch (error: CommandParseException) {
            println("$label\tFAIL\tparse:${error.reason.name}")
        } catch (error: RuntimeException) {
            println("$label\tFAIL\truntime:${error.javaClass.simpleName}")
        }
    }
}

private fun decisionSummary(decision: GateDecision): String = when (decision) {
    is GateDecision.Command -> {
        val terminal = decision.terminal
        val outcome = terminal.result?.outcome?.wire ?: "none"
        val disposition = terminal.result?.disposition?.wire ?: "none"
        val rejection = terminal.rejection?.code?.wire ?: "none"
        "COMMAND\tstatus=${terminal.status.wire}\toutcome=$outcome\tdisposition=$disposition" +
            "\trejection=$rejection\tduplicate=${terminal.duplicate}\tsequence=${terminal.sequence}"
    }
    is GateDecision.Update -> {
        val terminal = decision.terminal
        val rejection = terminal.rejection?.code?.wire ?: "none"
        "UPDATE\tstatus=${terminal.status.wire}\trejection=$rejection" +
            "\tduplicate=${terminal.duplicate}\tsequence=${terminal.sequence}"
    }
    is GateDecision.AwaitingApproval ->
        "AWAITING\trequestId=${decision.requestId}\tsequence=${decision.sequence}" +
            "\taction=${decision.action.wire}\tduplicate=${decision.duplicate}"
    is GateDecision.DuplicateConflict -> "DUPLICATE_CONFLICT\trequestId=${decision.requestId}"
    is GateDecision.RejectedUnparseable -> "UNPARSEABLE\treason=${decision.reason.name}"
    GateDecision.Ignored -> "IGNORED"
}

private fun mixedMode(
    file: File,
    roleWire: String,
    connectionId: String,
    instanceId: String,
    approvedPackages: Set<String>,
) {
    val role = CommandRole.fromWire(roleWire) ?: error("unknown role $roleWire")
    val home = FakeHome()
    val link = FakeLink()
    val player = FakePlayer()
    val update = FakeUpdate()
    val approval = FakeApproval()
    val ports = CommandPorts(home, link, player, update, approval)
    val host = HostState(
        approvedPackages = approvedPackages,
        roomName = "integration-room",
    )
    val gate = CommandGate(
        ports = ports,
        instanceId = instanceId,
        role = role,
        connectionId = connectionId,
        initialState = host,
    )
    for (line in file.readLines(Charsets.UTF_8)) {
        if (line.isEmpty()) continue
        val parts = line.split('\t')
        val label = parts[0]
        val originRole = parts[1]
        val frame = decode(parts[2])
        try {
            val message = CommandWireParser.parseServerMessage(frame)
            val now: Instant = when (message) {
                is ServerMessage.Command -> message.issuedAt.plusMillis(10)
                is ServerMessage.UpdateCommand -> message.issuedAt.plusMillis(10)
                is ServerMessage.Cancel -> message.sentAt
            }
            val decision = gate.handle(message, now)
            println("$label\t$originRole\t${decisionSummary(decision)}")
        } catch (error: CommandParseException) {
            println("$label\t$originRole\tUNPARSEABLE\treason=${error.reason.name}")
        }
    }
    println("__counters__\trole=$roleWire\thomeCalls=${home.calls}\tlinkCalls=${link.calls}" +
        "\tupdateCalls=${update.calls}\tapprovalsShown=${approval.shown}" +
        "\tlastCompleted=${gate.lastCompleted}\texpectedSequence=${gate.expectedSequence}")
}

fun main(args: Array<String>) {
    require(args.size >= 2) { "usage: parse <file> | mixed <file> <role> <connectionId> <instanceId> <approvedCsv>" }
    when (args[0]) {
        "parse" -> parseMode(File(args[1]))
        "mixed" -> {
            require(args.size >= 6) { "mixed requires role, connectionId, instanceId, approvedCsv" }
            val approved = args[5].split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            mixedMode(File(args[1]), args[2], args[3], args[4], approved)
        }
        else -> error("unknown mode ${args[0]}")
    }
}
