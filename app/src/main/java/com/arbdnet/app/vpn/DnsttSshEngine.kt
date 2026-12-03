package com.arbdnet.app.vpn

import android.content.Context
import com.arbdnet.app.data.TunnelConfig
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Properties
import kotlin.concurrent.thread

/**
 * Stage 1 engine: DNSTT client (bundled as libdnstt.so) -> local TCP port -> SSH login,
 * followed by one test connection through the SSH server.
 *
 * This is NOT a VPN yet: no TUN interface is created and no device traffic is routed.
 */
class DnsttSshEngine(private val context: Context) {
    companion object {
        const val LOCAL_PORT = 41022
        const val SOCKS_PORT = 41080
        private val HEX64 = Regex("^[0-9a-fA-F]{64}$")
    }

    @Volatile private var process: Process? = null
    @Volatile private var session: Session? = null
    @Volatile private var socks: Socks5Server? = null

    fun isRunning(): Boolean = process?.isAlive == true

    suspend fun start(cfg: TunnelConfig, log: (String) -> Unit): Boolean = withContext(Dispatchers.IO) {
        stopInternal()
        val key = cfg.dnsPublicKey.filter { !it.isWhitespace() }
        val domain = cfg.tunnelDomain.ifBlank { cfg.nameserver }.trim()
        val resolver = cfg.dnsResolver.trim().let { if (it.contains(":")) it else "$it:53" }

        if (domain.isBlank()) { log("ERROR: nameserver / tunnel domain is empty"); return@withContext false }
        if (!HEX64.matches(key)) { log("ERROR: public key must be exactly 64 hex characters"); return@withContext false }
        if (cfg.sshUsername.isBlank() || cfg.sshPassword.isEmpty()) {
            log("ERROR: enter SSH username and password in Servers > Edit")
            return@withContext false
        }

        val bin = File(context.applicationInfo.nativeLibraryDir, "libdnstt.so")
        if (!bin.exists()) {
            log("ERROR: DNSTT binary not found at ${bin.path} (CPU not supported by this build?)")
            return@withContext false
        }

        log("Starting DNSTT: resolver=$resolver domain=$domain")
        try {
            val started = ProcessBuilder(
                bin.absolutePath, "-udp", resolver, "-pubkey", key, domain, "127.0.0.1:$LOCAL_PORT"
            ).redirectErrorStream(true).start()
            process = started
            thread(isDaemon = true, name = "dnstt-log") {
                try {
                    started.inputStream.bufferedReader().forEachLine { log("dnstt: $it") }
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            log("ERROR: cannot start DNSTT: ${e.message}")
            return@withContext false
        }

        delay(2000)
        val proc = process
        if (proc == null || !proc.isAlive) {
            val code = try { proc?.exitValue() } catch (_: Exception) { null }
            log("ERROR: DNSTT exited early (exit code $code)")
            stopInternal()
            return@withContext false
        }

        log("DNSTT running. SSH login via 127.0.0.1:$LOCAL_PORT (can take up to 60 s over DNS)")
        try {
            val jsch = JSch()
            val s = jsch.getSession(cfg.sshUsername, "127.0.0.1", LOCAL_PORT)
            s.setPassword(cfg.sshPassword)
            val props = Properties()
            props.setProperty("StrictHostKeyChecking", "no")
            props.setProperty("PreferredAuthentications", "password,keyboard-interactive")
            s.setConfig(props)
            s.setServerAliveInterval(15000)
            s.connect(60000)
            session = s
            log("SSH authenticated. Server: ${s.serverVersion}")
            log("SSH host key: ${s.hostKey.type} ${s.hostKey.getFingerPrint(jsch)}")
            log(forwardTest(s))
            try {
                val srv = Socks5Server(SOCKS_PORT, { session }, log)
                srv.start()
                socks = srv
                log("Stage 2: SOCKS5 proxy ready at 127.0.0.1:$SOCKS_PORT (TUN not active yet)")
            } catch (e: Exception) {
                log("ERROR: SOCKS5 start failed: ${e.message}")
            }
            true
        } catch (e: Exception) {
            log("ERROR: SSH failed: ${e.message}")
            stopInternal()
            false
        }
    }

    suspend fun stop(log: (String) -> Unit) = withContext(Dispatchers.IO) {
        stopInternal()
        log("Tunnel stopped")
    }

    /** Opens one forwarded connection through the SSH server to prove forwarding works. */
    private fun forwardTest(s: Session): String {
        var ch: ChannelDirectTCPIP? = null
        return try {
            val c = s.openChannel("direct-tcpip") as ChannelDirectTCPIP
            ch = c
            c.setHost("example.com")
            c.setPort(80)
            val input = c.inputStream
            val output = c.outputStream
            c.connect(30000)
            output.write("HEAD / HTTP/1.0\r\nHost: example.com\r\nConnection: close\r\n\r\n".toByteArray())
            output.flush()
            val holder = arrayOfNulls<String>(1)
            val reader = thread(isDaemon = true, name = "fwd-test") {
                holder[0] = try { input.bufferedReader().readLine() } catch (_: Exception) { null }
            }
            reader.join(30000)
            val line = holder[0]
            if (line.isNullOrBlank()) "Forward test: no response (SSH forwarding may be blocked by provider)"
            else "Forward test OK (example.com:80 via SSH): $line"
        } catch (e: Exception) {
            "Forward test failed: ${e.message}"
        } finally {
            try { ch?.disconnect() } catch (_: Exception) { }
        }
    }

    private fun stopInternal() {
        try { socks?.stop() } catch (_: Exception) { }
        socks = null
        try { session?.disconnect() } catch (_: Exception) { }
        session = null
        try { process?.destroyForcibly() } catch (_: Exception) { }
        process = null
    }
}
