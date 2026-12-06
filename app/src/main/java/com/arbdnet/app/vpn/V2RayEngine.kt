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
import java.util.concurrent.atomic.AtomicReferenceArray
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
        /** SlowDNS tunnel number i listens on 127.0.0.1:(DNSTT_BASE_PORT + i). */
        private const val DNSTT_BASE_PORT = 41100
        const val MAX_TUNNELS = 16
        /** Test inbound for tunnel position k listens on 127.0.0.1:(PROBE_BASE_PORT + k). */
        private const val PROBE_BASE_PORT = 41300
        private const val HEALTH_PERIOD_MS = 4000L
        private const val HEALTH_FAILS = 2
        private const val HEALTH_TIMEOUT_MS = 20_000

        // Shared on purpose: a new engine instance must be able to kill leftovers of an old one.
        @Volatile private var process: Process? = null
        private val tunnelSlots = AtomicReferenceArray<Process?>(MAX_TUNNELS)
        @Volatile private var tunnelCount = 0
        /** Tunnel i uses resolvers[(i + shift[i]) % size]; the health check bumps the shift to move a tunnel to another resolver. */
        private val resolverShift = java.util.concurrent.atomic.AtomicIntegerArray(MAX_TUNNELS)
        @Volatile private var currentResolvers: List<String> = emptyList()
        /** Bumped on every stop so an old watchdog thread notices and ends. */
        @Volatile private var watchGen = 0

        fun isHealthy(): Boolean {
            if (process?.isAlive != true) return false
            val n = tunnelCount
            if (n == 0) return true
            // One dead tunnel is restarted by the watchdog; only "all dead" counts as broken.
            for (i in 0 until n) if (tunnelSlots.get(i)?.isAlive == true) return true
            return false
        }

        fun killLeftovers() {
            watchGen++
            val all = ArrayList<Process>()
            process?.let { all.add(it) }
            process = null
            for (i in 0 until MAX_TUNNELS) tunnelSlots.getAndSet(i, null)?.let { all.add(it) }
            tunnelCount = 0
            for (x in all) try { x.destroyForcibly() } catch (_: Throwable) { }
            // One shared deadline, so 32 processes never add up to 32 x 3 seconds.
            val end = SystemClock.elapsedRealtime() + 3000
            for (x in all) {
                try {
                    val left = end - SystemClock.elapsedRealtime()
                    if (left > 0) x.waitFor(left, TimeUnit.MILLISECONDS)
                } catch (_: Throwable) { }
            }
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
        var extraPorts: List<Int> = emptyList()
        var dnsPorts: List<Int> = emptyList()
        if (cfg.v2ViaDns) {
            val ports = startDnsttTunnels(cfg, log)
            dnsPorts = ports
            if (ports.isEmpty()) { killLeftovers(); return@withContext false }
            address = "127.0.0.1"
            port = ports.first()
            extraPorts = ports.drop(1)
            target = "SlowDNS ${cfg.nameserver.trim()}" + if (ports.size > 1) " x${ports.size} tunnels" else ""
        } else {
            address = resolve(host, log) ?: return@withContext false
            port = cfg.v2Port
            target = "$host:${cfg.v2Port}"
        }

        val workDir = File(context.cacheDir, "xray").apply { mkdirs() }
        val cfgFile = File(workDir, "config.json")
        try {
            cfgFile.writeText(XrayConfig.build(cfg, address, port, SOCKS_PORT, extraPorts, if (cfg.v2ViaDns) PROBE_BASE_PORT else 0))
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
        if (cfg.v2ViaDns) startHealthLoop(dnsPorts, log)
        true
    }

    override suspend fun stop(log: (String) -> Unit) = withContext(Dispatchers.IO) {
        killLeftovers()
        log("Xray stopped")
    }

    /**
     * Starts the DNSTT client(s) for SlowDNS + V2Ray profiles: [TunnelConfig.dnsTunnels] separate
     * processes, tunnel i on 127.0.0.1:(DNSTT_BASE_PORT + i), using the resolver list in turn.
     * Returns the local ports of the tunnels that started; empty means failure.
     */
    private fun startDnsttTunnels(cfg: TunnelConfig, log: (String) -> Unit): List<Int> {
        val key = cfg.dnsPublicKey.filter { !it.isWhitespace() }
        val domain = cfg.tunnelDomain.ifBlank { cfg.nameserver }.trim()
        val resolvers = cfg.resolverList()
        val n = cfg.dnsTunnels.coerceIn(1, MAX_TUNNELS)
        val bin = File(context.applicationInfo.nativeLibraryDir, "libdnstt.so")
        if (!bin.exists()) {
            log("ERROR: DNSTT binary not found at ${bin.path} (CPU not supported by this build?)")
            return emptyList()
        }
        if (resolvers.isEmpty()) { log("ERROR: no DNS resolver set"); return emptyList() }
        log(
            if (n == 1) "Starting DNSTT: resolver=${resolvers[0]} domain=$domain"
            else "Starting $n DNSTT tunnels over ${resolvers.size} resolver(s): ${resolvers.joinToString(", ")} domain=$domain"
        )
        tunnelCount = n
        val limiter = LineLimiter(log, max = if (n > 1) 40 else 20)
        val latches = List(n) { CountDownLatch(1) }
        currentResolvers = resolvers
        for (i in 0 until MAX_TUNNELS) resolverShift.set(i, 0)
        val resolverOf = { i: Int -> resolvers[(i + resolverShift.get(i)) % resolvers.size] }
        for (i in 0 until n) {
            launchTunnel(bin, i, n, resolverOf(i), key, domain, limiter, latches[i], log)
        }
        // One shared deadline for the whole group, not 4 s per tunnel.
        val end = SystemClock.elapsedRealtime() + 4000
        for (l in latches) {
            val left = end - SystemClock.elapsedRealtime()
            if (left > 0) try { l.await(left, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { }
        }
        try { Thread.sleep(150) } catch (_: InterruptedException) { }

        val alive = ArrayList<Int>()
        for (i in 0 until n) {
            if (tunnelSlots.get(i)?.isAlive == true) alive.add(i)
            else log("Tunnel #$i (${resolverOf(i)}) did not start and is skipped.")
        }
        if (alive.isEmpty()) {
            log("ERROR: DNSTT exited early. Check resolver, NS domain and public key.")
            return emptyList()
        }
        if (n > 1) log("${alive.size} of $n tunnels are running.")

        // Watchdog: a tunnel that dies later is restarted on the same port, so the Xray config stays valid.
        val gen = watchGen
        thread(isDaemon = true, name = "dnstt-watchdog") {
            while (gen == watchGen) {
                try { Thread.sleep(3000) } catch (_: InterruptedException) { return@thread }
                if (gen != watchGen) return@thread
                for (i in alive) {
                    val pr = tunnelSlots.get(i)
                    if (gen == watchGen && (pr == null || !pr.isAlive)) {
                        log("Tunnel #$i died; restarting on 127.0.0.1:${DNSTT_BASE_PORT + i}")
                        launchTunnel(bin, i, n, resolverOf(i), key, domain, limiter, CountDownLatch(1), log)
                    }
                }
            }
        }
        return alive.map { DNSTT_BASE_PORT + it }
    }

    /**
     * Keeps the speed steady over time: tests one tunnel at a time (a small generate_204 request through
     * that tunnel only). A tunnel that fails HEALTH_FAILS checks in a row is killed; the watchdog starts it
     * again, on the next resolver of the list if there is more than one.
     */
    private fun startHealthLoop(ports: List<Int>, log: (String) -> Unit) {
        if (ports.isEmpty()) return
        val gen = watchGen
        val fails = IntArray(ports.size)
        thread(isDaemon = true, name = "tunnel-health") {
            try { Thread.sleep(20_000) } catch (_: InterruptedException) { return@thread } // let the tunnels warm up
            var k = 0
            while (gen == watchGen) {
                val pos = k % ports.size
                k++
                val idx = ports[pos] - DNSTT_BASE_PORT
                val ok = try {
                    LatencyTest.once(PROBE_BASE_PORT + pos, HEALTH_TIMEOUT_MS)
                    true
                } catch (_: Exception) {
                    false
                }
                if (gen != watchGen) return@thread
                if (ok) {
                    fails[pos] = 0
                } else {
                    fails[pos]++
                    if (fails[pos] >= HEALTH_FAILS) {
                        fails[pos] = 0
                        val rs = currentResolvers
                        var msg = "Tunnel #$idx did not answer $HEALTH_FAILS checks in a row; restarting it"
                        if (rs.size > 1) {
                            val shift = resolverShift.incrementAndGet(idx)
                            msg += " on resolver ${rs[(idx + shift) % rs.size]}"
                        }
                        log(msg)
                        try { tunnelSlots.get(idx)?.destroyForcibly() } catch (_: Throwable) { }
                    }
                }
                try { Thread.sleep(HEALTH_PERIOD_MS) } catch (_: InterruptedException) { return@thread }
            }
        }
    }

    private fun launchTunnel(
        bin: File, i: Int, total: Int, resolver: String, key: String, domain: String,
        limiter: LineLimiter, ready: CountDownLatch, log: (String) -> Unit
    ) {
        try {
            val pb = ProcessBuilder(
                bin.absolutePath, "-udp", resolver, "-pubkey", key, domain, "127.0.0.1:${DNSTT_BASE_PORT + i}"
            ).redirectErrorStream(true)
            // Many tunnels: one Go thread each is enough and keeps CPU and battery use down.
            pb.environment()["GOMAXPROCS"] = if (total > 2) "1" else "2"
            // Many tunnels: ask Go to keep each process small so memory stays steady over hours.
            if (total > 2) pb.environment()["GOMEMLIMIT"] = "40MiB"
            val p = pb.start()
            tunnelSlots.set(i, p)
            val prefix = if (total > 1) "dnstt#$i" else "dnstt"
            thread(isDaemon = true, name = "dnstt-log-$i") {
                try {
                    p.inputStream.bufferedReader().forEachLine {
                        if (it.contains("begin session")) ready.countDown()
                        // dnstt prints two lines for every connection; browsing makes hundreds per
                        // minute, and each line costs CPU and a file write. Keep everything else.
                        if (it.contains("begin stream") || it.contains("end stream")) return@forEachLine
                        limiter.emit("$prefix: $it")
                    }
                } catch (_: Exception) { }
            }
        } catch (e: Exception) {
            log("ERROR: cannot start DNSTT #$i: ${e.message}")
        }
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
