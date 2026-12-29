package com.arbdnet.app.vpn

import android.content.Context
import com.arbdnet.app.data.SettingsStore
import com.arbdnet.app.data.TunnelConfig
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Properties
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Stage 1 engine: DNSTT client (bundled as libdnstt.so) -> local TCP port -> SSH login,
 * followed by one test connection through the SSH server.
 *
 * This is NOT a VPN yet: no TUN interface is created and no device traffic is routed.
 */
class DnsttSshEngine(private val context: Context) : TunnelEngine {
    companion object {
        const val LOCAL_PORT = 41022
        const val SOCKS_PORT = 41080
        private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

        // Shared on purpose: a new engine instance must be able to kill leftovers of an old one.
        @Volatile private var process: Process? = null
        @Volatile private var session: Session? = null
        @Volatile private var socks: Socks5Server? = null

        /** True while the DNSTT process is alive and the SSH session is connected. */
        fun isHealthy(): Boolean = process?.isAlive == true && session?.isConnected == true

        /** Stops SOCKS, SSH and the DNSTT process, and waits briefly for the process to exit. */
        fun killLeftovers() {
            UdpRelay.closeAll()
            try { socks?.stop() } catch (_: Exception) { }
            socks = null
            try { session?.disconnect() } catch (_: Exception) { }
            session = null
            val p = process
            process = null
            try {
                p?.destroyForcibly()
                p?.waitFor(3, TimeUnit.SECONDS)
            } catch (_: Throwable) { }
        }
    }

    fun isRunning(): Boolean = process?.isAlive == true

    override suspend fun start(cfg: TunnelConfig, log: (String) -> Unit): Boolean = withContext(Dispatchers.IO) {
        stopInternal()
        val key = cfg.dnsPublicKey.filter { !it.isWhitespace() }
        val domain = cfg.tunnelDomain.ifBlank { cfg.nameserver }.trim()
        // v1.9.5: a blank DNS field used to become the broken resolver string ":53" here (no check caught
        // it), which dnstt-client would fail on with a low-level error instead of a clear message. Other
        // SlowDNS clients treat a blank DNS field as "use the phone/operator's own DNS" -- on some networks
        // that is the only resolver not actively interfered with (see BUILD_STATUS.txt). Match that.
        val resolver = cfg.dnsResolver.trim().ifBlank {
            ResolverScanner.phoneDns(context).firstOrNull()?.also {
                log("No DNS resolver set in the profile; using the phone's own DNS: $it")
            } ?: ""
        }.let { if (it.contains(":")) it else "$it:53" }

        if (domain.isBlank()) { log("ERROR: nameserver / tunnel domain is empty"); return@withContext false }
        if (!HEX64.matches(key)) { log("ERROR: public key must be exactly 64 hex characters"); return@withContext false }
        if (cfg.sshUsername.isBlank() || cfg.sshPassword.isEmpty()) {
            log("ERROR: enter SSH username and password in Servers > Edit")
            return@withContext false
        }

        val settings = SettingsStore(context)
        val timeoutMs = settings.connectTimeoutSec * 1000
        val keepMs = settings.keepAliveSec * 1000

        val bin = File(context.applicationInfo.nativeLibraryDir, "libdnstt.so")
        if (!bin.exists()) {
            log("ERROR: DNSTT binary not found at ${bin.path} (CPU not supported by this build?)")
            return@withContext false
        }

        // Resolver relay (see UdpRelay): with 2+ resolvers in the profile, the single SSH tunnel uses all of them.
        var dnsttResolver = resolver
        val tcpEndpoints = DnsTransport.endpoints(settings.dnsTransport)
        val useRelay = settings.resolverRelay && tcpEndpoints.isEmpty()
        if (tcpEndpoints.isNotEmpty()) {
            dnsttResolver = tcpEndpoints.first()
            log("DNS transport: ${DnsTransport.label(settings.dnsTransport)} via $dnsttResolver (no resolver relay).")
        }
        UdpRelay.maxQps = if (useRelay) settings.queryCap else 0
        var listed = cfg.resolverList()
        if (useRelay && settings.useOperatorDns) {
            val (merged, added) = ResolverScanner.withOperatorDns(context, listed)
            if (added.isNotEmpty()) {
                listed = merged
                log("Operator DNS added to the resolver list: ${added.joinToString(", ")}")
            }
        }
        if (useRelay && listed.size >= 2) {
            try {
                var usable = listed
                val res = ResolverScanner.check(domain, listed, cfg.dnsRecordType)
                val answered = res.filter { it.ok >= 1 }
                if (answered.isNotEmpty()) {
                    val silent = res.filter { it.ok == 0 }
                    if (silent.isNotEmpty()) log("No answer from ${silent.joinToString(", ") { it.resolver.removeSuffix(":53") }}; not using them.")
                    usable = answered.map { it.resolver }
                    log("Resolvers: " + answered.joinToString(", ") { "${it.resolver.removeSuffix(":53")} ${it.medianMs} ms" })
                }
                val rs = UdpRelay.parse(usable)
                if (rs.size >= 2) {
                    UdpRelay(UdpRelay.BASE_PORT, rs, UdpRelay.Sink { log(it) }).start()
                    dnsttResolver = "127.0.0.1:${UdpRelay.BASE_PORT}"
                    log("Resolver relay on: DNSTT uses ${rs.size} resolvers at once.")
                } else if (rs.size == 1) {
                    dnsttResolver = usable.first()
                }
            } catch (e: Exception) {
                UdpRelay.closeAll()
                log("Resolver relay could not start (${e.message}); using the main resolver only.")
            }
        }

        // v1.9.0: libdnstt.so is now built from VayDNS (a dnstt fork, see build.yml). By default it runs in
        // -dnstt-compat mode (original dnstt wire format, TXT only) so every existing profile and every stock
        // dnstt-server keeps working unmodified. Only a profile with a non-AUTOMATIC/TXT dnsRecordType drops
        // compat mode; that REQUIRES the provider's server to run vaydns-server with the same -record-type,
        // a stock dnstt-server will not answer those queries.
        val recType = cfg.dnsRecordType
        val compat = !recType.needsVayDnsServer()
        if (compat) {
            log("Starting DNSTT (vaydns-client, dnstt-compat mode): resolver=$dnsttResolver domain=$domain")
        } else {
            log("Starting DNSTT (vaydns-client, native mode, record-type=${recType.flagValue()}): resolver=$dnsttResolver domain=$domain")
            log("NOTE: the provider's server must run vaydns-server with -record-type ${recType.flagValue()} (not plain dnstt-server), or this will not connect.")
        }
        val ready = java.util.concurrent.CountDownLatch(1)
        try {
            val args = buildList {
                addAll(DnsTransport.args(dnsttResolver))
                if (compat) add("-dnstt-compat") else {
                    add("-record-type"); add(recType.flagValue())
                }
                add("-pubkey"); add(key)
                add("-domain"); add(domain)
                add("-listen"); add("127.0.0.1:$LOCAL_PORT")
            }
            val started = ProcessBuilder(listOf(bin.absolutePath) + args).redirectErrorStream(true).start()
            process = started
            thread(isDaemon = true, name = "dnstt-log") {
                try {
                    started.inputStream.bufferedReader().forEachLine {
                        log("dnstt: $it")
                        if (it.contains("begin session")) ready.countDown()
                    }
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            log("ERROR: cannot start DNSTT: ${e.message}")
            return@withContext false
        }

        // Start SSH as soon as DNSTT reports its session (max 4 s) instead of a fixed 2 s wait.
        ready.await(4, TimeUnit.SECONDS)
        delay(150)
        val proc = process
        if (proc == null || !proc.isAlive) {
            val code = try { proc?.exitValue() } catch (_: Exception) { null }
            log("ERROR: DNSTT exited early (exit code $code)")
            stopInternal()
            return@withContext false
        }

        log("DNSTT running. SSH login via 127.0.0.1:$LOCAL_PORT (timeout ${timeoutMs / 1000} s)")
        try {
            val jsch = JSch()
            val s = jsch.getSession(cfg.sshUsername, "127.0.0.1", LOCAL_PORT)
            s.setPassword(cfg.sshPassword)
            val props = Properties()
            props.setProperty("StrictHostKeyChecking", "no")
            props.setProperty("PreferredAuthentications", "password,keyboard-interactive")
            s.setConfig(props)
            s.setServerAliveInterval(keepMs)
            s.setServerAliveCountMax(3)
            s.connect(timeoutMs)
            session = s
            log("SSH authenticated. Server: ${s.serverVersion}")
            log("SSH host key: ${s.hostKey.type} ${s.hostKey.getFingerPrint(jsch)}")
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

    override suspend fun stop(log: (String) -> Unit) = withContext(Dispatchers.IO) {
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

    private fun stopInternal() = killLeftovers()
}
