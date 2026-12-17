package io.github.davidrotner.masach.remote.pairing

import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Isolated local hub subprocess bound to 127.0.0.1 on an ephemeral port with
 * ephemeral test PKI generated at test time. No production trust bypass and no
 * external network access.
 */
internal class LocalHub(
    timing: Map<String, JsonValue> = emptyMap(),
) : AutoCloseable {
    private val tempDir: File = Files.createTempDirectory("masach-pairing-hub-test").toFile()
    private val repoRoot: File = requireNotNull(repoFile("hub/__main__.py").absoluteFile.parentFile?.parentFile)
    private val pkiDir = File(tempDir, "pki")
    private val dataDir = File(tempDir, "data")
    private val configFile = File(tempDir, "hub-config.json")
    private val consoleSocket = File(tempDir, "console.sock")
    private val consoleToken = File(tempDir, "console.token")
    private val logFile = File(tempDir, "hub.log")
    val port: Int = freePort()
    val caPem: String
    private var process: Process? = null

    init {
        require(repoRoot.isDirectory) { "repository root not found" }
        runPython(
            listOf(
                "gen-test-certs",
                "--dir", pkiDir.absolutePath,
                "--hostname", "localhost",
                "--ip", "127.0.0.1",
            )
        )
        val caCert = File(pkiDir, "ca_cert.pem")
        val caKey = File(pkiDir, "ca_key.pem")
        val serverCert = File(pkiDir, "server_cert.pem")
        val serverKey = File(pkiDir, "server_key.pem")
        caPem = caCert.readText(Charsets.UTF_8).trim()
        val fields = linkedMapOf<String, JsonValue>(
            "public_origin" to JsonValue.Str("https://localhost:$port"),
            "bind_hosts" to JsonValue.Arr(listOf(JsonValue.Str("127.0.0.1"))),
            "bind_port" to JsonValue.Num(port.toString(), port.toDouble()),
            "data_dir" to JsonValue.Str(dataDir.absolutePath),
            "remote_dir" to JsonValue.Str(File(repoRoot, "remote").absolutePath),
            "tls_cert" to JsonValue.Str(serverCert.absolutePath),
            "tls_key" to JsonValue.Str(serverKey.absolutePath),
            "client_ca_cert" to JsonValue.Str(caCert.absolutePath),
            "client_ca_key" to JsonValue.Str(caKey.absolutePath),
            "console_socket" to JsonValue.Str(consoleSocket.absolutePath),
            "console_token_file" to JsonValue.Str(consoleToken.absolutePath),
        )
        if (timing.isNotEmpty()) fields["timing"] = JsonValue.Obj(timing)
        configFile.writeText(PairingJson.stringify(JsonValue.Obj(fields)), Charsets.UTF_8)
        val started = ProcessBuilder(
            "python3", "-m", "hub", "serve", "--config", configFile.absolutePath
        )
            .directory(repoRoot)
            .redirectErrorStream(true)
            .redirectOutput(logFile)
            .start()
        process = started
        waitUntilReady(started)
    }

    val origin: ServerOrigin get() = loopbackTestOrigin(port)

    fun invite(roomName: String): String {
        val result = console(listOf("invitation", "--room-name", roomName))
        return (result["code"] as JsonValue.Str).value
    }

    fun approveTvClaim(claimId: String, verificationNumber: String) {
        console(
            listOf(
                "decision",
                "--claim-id", claimId,
                "--verification-number", verificationNumber,
                "--decision", "approve",
            )
        )
    }

    fun revokeDevice(deviceId: String) {
        console(listOf("revoke-device", "--device-id", deviceId))
    }

    private fun console(args: List<String>): Map<String, JsonValue> {
        val output = runPython(listOf("console", "--config", configFile.absolutePath) + args)
        return PairingJson.objectValue(output)
    }

    private fun runPython(args: List<String>): String {
        val proc = ProcessBuilder(listOf("python3", "-m", "hub") + args)
            .directory(repoRoot)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        if (!proc.waitFor(20, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            error("local hub command timeout")
        }
        if (proc.exitValue() != 0) {
            error("local hub command failed (${proc.exitValue()}): ${output.take(2000)}")
        }
        return output
    }

    private fun waitUntilReady(proc: Process) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) {
            if (!proc.isAlive) {
                val log = if (logFile.isFile) logFile.readText(Charsets.UTF_8).take(2000) else ""
                error("local hub exited early (${proc.exitValue()}): $log")
            }
            if (consoleToken.isFile && consoleSocket.exists()) {
                try {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress("127.0.0.1", port), 200)
                    }
                    return
                } catch (_: Exception) {
                    // Retry until listener/console are up.
                }
            }
            Thread.sleep(50)
        }
        val log = if (logFile.isFile) logFile.readText(Charsets.UTF_8).take(2000) else ""
        error("local hub did not become ready: $log")
    }

    override fun close() {
        val proc = process
        process = null
        if (proc != null) {
            proc.destroy()
            if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                proc.waitFor(2, TimeUnit.SECONDS)
            }
        }
        tempDir.deleteRecursively()
    }

    companion object {
        private fun freePort(): Int {
            ServerSocket(0).use { return it.localPort }
        }
    }
}
