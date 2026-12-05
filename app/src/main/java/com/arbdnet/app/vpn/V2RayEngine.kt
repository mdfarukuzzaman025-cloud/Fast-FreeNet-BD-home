package com.arbdnet.app.vpn

import android.content.Context
import android.os.SystemClock
import com.arbdnet.app.data.TunnelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * V2Ray engine: runs the Xray-core binary (bundled as libxray.so, built in CI) with a local
 * SOCKS5 inbound on 127.0.0.1:41080. hev-socks5-tunnel connects the TUN to that port.
 *
 * Two modes:
 *  - Direct V2Ray: Xray connects to the server host:port.
 *  - SlowDNS + V2Ray: the DNSTT client (libdnstt.so) opens a local TCP port that the provider's
 *    DNSTT server forwards to its V2Ray inbound; Xray's outbound connects to that local port.
 */
class V2RayEngine(private val context: Context) : TunnelEngine {
    companion object {
        const val SOCKS_PORT = 41080
        private const val DNSTT_PORT = 41022

        // Shared on purpose: a new engine instance must be able to kill leftovers of an old one.
        @Volatile private var process: Process? = null
        @Volatile private var dnstt: Process? = null

        fun isHealthy(): Boolean {
            val d = dnstt
            return process?.isAlive == true && (d == null || d.isAlive)
        }

        fun killLeftovers() {
            val p = process
            val d = dnstt
            process = null
            dnstt = null
            try { p?.destroyForcibly() } catch (_: Throwable) { }
            try { d?.destroyForcibly() } catch (_: Throwable) { }
            try {
                p?.waitFor(3, TimeUnit.SECONDS)
                d?.waitFor(3, TimeUnit.SECONDS)
            } catch (_: Throwable) { }
        }

        /**
         * Log-only end-to-end check after connecting: HEAD request to 1.1.1.1:80 through the local
         * SOCKS5 port. It does not change the connection state; it tells the user in Logs whether
         * the server really answers (wrong UUID / SNI / path / blocked server show up here).
         */
        suspend fun probe(viaDns: Boolean, log: (String) -> Unit) = withContext(Dispatchers.IO) {
            val t0 = SystemClock.elapsedRealtime()
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress("127.0.0.1", SOCKS_PORT), 2000)
                    s.soTimeout = if (viaDns) 25_000 else 10_000 // a DNS tunnel needs more time
                    val out = s.getOutputStream()
                    val inp = DataInputStream(s.getInputStream())
                    out.write(byteArrayOf(5, 1, 0)); out.flush()
                    val greet = ByteArray(2); inp.readFully(greet)
                    out.write(byteArrayOf(5, 1, 0, 1, 1, 1, 1, 1, 0, 80)); out.flush() // CONNECT 1.1.1.1:80
                    val head = ByteArray(4); inp.readFully(head)
                    if (head[1].toInt() != 0) {
                        log("Tunnel check failed: SOCKS reply code ${head[1]}")
                        return@use
                    }
                    val rest = when (head[3].toInt()) {
                        1 -> 6
                        4 -> 18
                        3 -> inp.readUnsignedByte() + 2
                        else -> 6
                    }
                    inp.readFully(ByteArray(rest))
                    out.write("HEAD / HTTP/1.1\r\nHost: 1.1.1.1\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    val line = inp.bufferedReader().readLine()
                    val ms = SystemClock.elapsedRealtime() - t0
                    if (line.isNullOrBlank()) {
                        log("Tunnel check: connected but no reply (check UUID, TLS/SNI, WS path, or server is blocked)")
                    } else {
                        log("Tunnel check OK in $ms ms: ${line.take(60)}")
                    }
                }
            } catch (e: Exception) {
                log("Tunnel check failed: ${e.javaClass.simpleName}: ${e.message} (server unreachable, wrong UUID, TLS/SNI/path mismatch, or blocked)")
            }
        }
    }

    override suspend fun start(cfg: TunnelConfig, log: (String) -> Unit): Boolean = withContext(Dispatchers.IO) {
        killLeftovers()
        DnsttSshEngine.killLeftovers() // free the shared local ports
        val problems = cfg.validate()
        if (problems.isNotEmpty()) { log("ERROR: ${problems.first()}"); return@withContext false }

        val bin = File(context.applicationInfo.nativeLibraryDir, "libxray.so")
        if (!bin.exists()) {
            log("ERROR: Xray binary not found at ${bin.path} (CPU not supported by this build?)")
            return@withContext false
        }

        val host = cfg.v2Host.trim()
        val address: String
        val port: Int
        val target: String
        if (cfg.v2ViaDns) {
            if (!startDnstt(cfg, log)) { killLeftovers(); return@withContext false }
            address = "127.0.0.1"
            port = DNSTT_PORT
            target = "SlowDNS ${cfg.nameserver.trim()}"
        } else {
            address = resolve(host, log) ?: return@withContext false
            port = cfg.v2Port
            target = "$host:${cfg.v2Port}"
        }

        val workDir = File(context.cacheDir, "xray").apply { mkdirs() }
        val cfgFile = File(workDir, "config.json")
        try {
            cfgFile.writeText(XrayConfig.build(cfg, address, port, SOCKS_PORT))
        } catch (e: Exception) {
            log("ERROR: cannot write Xray config: ${e.message}")
            return@withContext false
        }

        log("Starting Xray: ${cfg.v2Protocol.name} ${cfg.v2Network.name}${if (cfg.v2Tls) " + TLS" else ""} -> $target")
        try {
            val pb = ProcessBuilder(bin.absolutePath, "run", "-c", cfgFile.absolutePath).redirectErrorStream(true)
            pb.environment()["XRAY_LOCATION_ASSET"] = workDir.absolutePath
            // Fewer Go threads: less CPU wake-up and battery use; plenty for tunnel speeds.
            pb.environment()["GOMAXPROCS"] = "2"
            val started = pb.start()
            process = started
            val limiter = LineLimiter(log)
            thread(isDaemon = true, name = "xray-log") {
                try {
                    started.inputStream.bufferedReader().forEachLine { limiter.emit("xray: $it") }
                } catch (_: Exception) { }
            }
        } catch (e: Exception) {
            log("ERROR: cannot start Xray: ${e.message}")
            try { cfgFile.delete() } catch (_: Throwable) { }
            return@withContext false
        }

        // Fast start: go as soon as the local SOCKS port accepts connections (usually < 1 s).
        val deadline = SystemClock.elapsedRealtime() + 6000
        var ready = false
        while (SystemClock.elapsedRealtime() < deadline) {
            val p = process
            if (p == null || !p.isAlive) break
            if (portOpen()) { ready = true; break }
            delay(60)
        }
        // The config holds the UUID: remove it as soon as Xray has read it.
        try { cfgFile.delete() } catch (_: Throwable) { }

        if (!ready) {
            val code = try { process?.exitValue() } catch (_: Exception) { null }
            log("ERROR: Xray did not become ready" + (if (code != null) " (exit code $code)" else "") + ". See the xray lines above.")
            killLeftovers()
            return@withContext false
        }
        log("Xray ready on 127.0.0.1:$SOCKS_PORT")
        true
    }

    override suspend fun stop(log: (String) -> Unit) = withContext(Dispatchers.IO) {
        killLeftovers()
        log("Xray stopped")
    }

    /** Starts the DNSTT client for SlowDNS + V2Ray profiles and waits until it reports its session. */
    private fun startDnstt(cfg: TunnelConfig, log: (String) -> Unit): Boolean {
        val key = cfg.dnsPublicKey.filter { !it.isWhitespace() }
        val domain = cfg.tunnelDomain.ifBlank { cfg.nameserver }.trim()
        val resolver = cfg.dnsResolver.trim().let { if (it.contains(":")) it else "$it:53" }
        val bin = File(context.applicationInfo.nativeLibraryDir, "libdnstt.so")
        if (!bin.exists()) {
            log("ERROR: DNSTT binary not found at ${bin.path} (CPU not supported by this build?)")
            return false
        }
        log("Starting DNSTT: resolver=$resolver domain=$domain")
        val ready = CountDownLatch(1)
        try {
            val pb = ProcessBuilder(
                bin.absolutePath, "-udp", resolver, "-pubkey", key, domain, "127.0.0.1:$DNSTT_PORT"
            ).redirectErrorStream(true)
            pb.environment()["GOMAXPROCS"] = "2"
            val p = pb.start()
            dnstt = p
            val limiter = LineLimiter(log)
            thread(isDaemon = true, name = "dnstt-log") {
                try {
                    p.inputStream.bufferedReader().forEachLine {
                        if (it.contains("begin session")) ready.countDown()
                        // dnstt prints two lines for every connection; browsing makes hundreds per
                        // minute, and each line costs CPU and a file write. Keep everything else.
                        if (it.contains("begin stream") || it.contains("end stream")) return@forEachLine
                        limiter.emit("dnstt: $it")
                    }
                } catch (_: Exception) { }
            }
        } catch (e: Exception) {
            log("ERROR: cannot start DNSTT: ${e.message}")
            return false
        }
        ready.await(4, TimeUnit.SECONDS)
        try { Thread.sleep(150) } catch (_: InterruptedException) { }
        val p = dnstt
        if (p == null || !p.isAlive) {
            log("ERROR: DNSTT exited early. Check resolver, NS domain and public key.")
            return false
        }
        return true
    }

    private fun portOpen(): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", SOCKS_PORT), 150); true }
    } catch (_: Exception) {
        false
    }

    /**
     * Resolves the server name BEFORE the VPN exists (this app is excluded from the VPN anyway),
     * because the Go resolver inside a plain linux binary cannot read Android's DNS settings.
     */
    private fun resolve(host: String, log: (String) -> Unit): String? {
        if (XrayConfig.isIpLiteral(host)) return host
        var found: List<InetAddress>? = null
        var err: Exception? = null
        val t = thread(isDaemon = true, name = "xray-resolve") {
            try { found = InetAddress.getAllByName(host).toList() } catch (e: Exception) { err = e }
        }
        t.join(8000)
        val list = found
        if (list.isNullOrEmpty()) {
            log("ERROR: cannot resolve $host: ${err?.message ?: "timeout"}")
            return null
        }
        val pick = list.firstOrNull { it is Inet4Address } ?: list.first()
        val ip = pick.hostAddress
        if (ip.isNullOrBlank()) { log("ERROR: cannot resolve $host"); return null }
        log("Resolved $host -> $ip")
        return ip
    }
}

/**
 * Lets at most [max] lines through per [windowMs]; the rest are counted and summarized.
 * Stops a failing connection storm from flooding the log (CPU, file writes, memory).
 */
private class LineLimiter(
    private val log: (String) -> Unit,
    private val max: Int = 20,
    private val windowMs: Long = 10_000
) {
    private var windowStart = 0L
    private var count = 0
    private var dropped = 0

    @Synchronized
    fun emit(line: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - windowStart >= windowMs) {
            if (dropped > 0) log("($dropped similar log lines hidden)")
            windowStart = now
            count = 0
            dropped = 0
        }
        if (count < max) {
            count++
            log(line)
        } else {
            dropped++
        }
    }
}
