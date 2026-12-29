package com.arbdnet.app.vpn

import android.content.Context
import android.os.SystemClock
import com.arbdnet.app.data.DnsRecordType
import com.arbdnet.app.data.SettingsStore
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
import java.util.concurrent.atomic.AtomicBoolean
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
        /** Most tunnels used when the resolver relay is on. */
        const val RELAY_MAX_TUNNELS = 6
        const val TCP_MAX_TUNNELS = 4
        // A tunnel is "stuck" when dnstt reports STUCK_HITS failed stream openings within STUCK_WINDOW_MS.
        private const val STUCK_HITS = 3
        private const val STUCK_WINDOW_MS = 90_000L
        private const val RESTART_COOLDOWN_MS = 30_000L
        /** After this many stuck tunnels on one resolver, the resolver counts as bad. */
        private const val BAD_AFTER = 2

        // Which resolver each tunnel uses now, and how many tunnels got stuck on each resolver. Guarded by poolLock.
        private val poolLock = Any()
        private val tunnelResolver = arrayOfNulls<String>(MAX_TUNNELS)
        private val stuckCount = HashMap<String, Int>()
        private var poolResolvers: List<String> = emptyList()
        private val lastRestart = LongArray(MAX_TUNNELS)
        private val refreshRunning = AtomicBoolean(false)

        /** True while the tunnels talk to local UDP relays (spreading queries over all resolvers) instead of one resolver each. */
        @Volatile private var relayMode = false
        @Volatile private var relayResolvers: List<UdpRelay.Resolver> = emptyList()

        // Shared on purpose: a new engine instance must be able to kill leftovers of an old one.
        @Volatile private var process: Process? = null
        private val tunnelSlots = AtomicReferenceArray<Process?>(MAX_TUNNELS)
        @Volatile private var tunnelCount = 0
        /** Bumped on every stop so an old watchdog thread notices and ends. */
        @Volatile private var watchGen = 0

        /** Tunnel restarts since the last connect (for the once-a-minute speed line in Logs). */
        val restarts = java.util.concurrent.atomic.AtomicInteger()

        /** "alive/total" of the DNSTT tunnels, e.g. "5/6"; empty when no tunnels run. */
        fun tunnelsText(): String {
            val n = tunnelCount
            if (n == 0) return ""
            var a = 0
            for (i in 0 until n) if (tunnelSlots.get(i)?.isAlive == true) a++
            return "$a/$n"
        }

        /**
         * Refreshes DNSTT sessions strictly one at a time. Wait for the watchdog to replace each
         * process before touching the next one, so the remaining tunnels can keep carrying traffic.
         */
        fun refreshTunnels(log: (String) -> Unit) {
            val n = tunnelCount
            if (n == 0 || !refreshRunning.compareAndSet(false, true)) return
            val gen = watchGen
            thread(isDaemon = true, name = "dnstt-refresh") {
                try {
                    log("Auto Refresh: refreshing $n DNSTT tunnels one at a time; VPN remains connected.")
                    for (i in 0 until n) {
                        if (gen != watchGen) return@thread
                        val old = tunnelSlots.get(i)
                        if (old == null || !old.isAlive) continue
                        try { old.destroyForcibly() } catch (_: Throwable) { }
                        try { old.waitFor(2, TimeUnit.SECONDS) } catch (_: Throwable) { }
                        // Watchdog checks every 3 seconds. Do not restart another tunnel until this
                        // slot has a different, live process, or stop the refresh if recovery fails.
                        val deadline = SystemClock.elapsedRealtime() + 15_000L
                        var recovered = false
                        while (gen == watchGen && SystemClock.elapsedRealtime() < deadline) {
                            val current = tunnelSlots.get(i)
                            if (current != null && current !== old && current.isAlive) {
                                recovered = true
                                break
                            }
                            try { Thread.sleep(300) } catch (_: InterruptedException) { return@thread }
                        }
                        if (gen != watchGen) return@thread
                        if (!recovered) {
                            log("Auto Refresh stopped: tunnel #$i did not recover; other tunnels were left untouched.")
                            return@thread
                        }
                        log("Auto Refresh: tunnel #$i recovered; continuing with the next tunnel.")
                    }
                    log("Auto Refresh completed. All refreshed tunnels were recovered.")
                } finally {
                    refreshRunning.set(false)
                }
            }
        }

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
            UdpRelay.closeAll()
            relayMode = false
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
        restarts.set(0)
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
        if (cfg.v2ViaDns) {
            val ports = startDnsttTunnels(cfg, log)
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
            cfgFile.writeText(XrayConfig.build(cfg, address, port, SOCKS_PORT, extraPorts))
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

    /**
     * Starts the DNSTT client(s) for SlowDNS + V2Ray profiles: [TunnelConfig.dnsTunnels] separate
     * processes, tunnel i on 127.0.0.1:(DNSTT_BASE_PORT + i).
     *
     * Resolvers: the list is checked first (2 quick queries each); resolvers that do not answer, or
     * that left tunnels stuck in the last 20 minutes, are left out, and the fastest come first.
     * With the resolver relay (default, 2+ resolvers) every tunnel uses all resolvers through a local UDP relay;
     * otherwise a tunnel that gets stuck is moved to the best other resolver (see onTunnelStuck).
     * Returns the local ports of the tunnels that started; empty means failure.
     */
    private suspend fun startDnsttTunnels(cfg: TunnelConfig, log: (String) -> Unit): List<Int> {
        val key = cfg.dnsPublicKey.filter { !it.isWhitespace() }
        val domain = cfg.tunnelDomain.ifBlank { cfg.nameserver }.trim()
        val settings0 = SettingsStore(context)
        // v1.8.0: DoT/DoH = fixed public endpoints, TCP based, no UDP relay (one connection per tunnel).
        val tcpEndpoints = DnsTransport.endpoints(settings0.dnsTransport)
        val tcpMode = tcpEndpoints.isNotEmpty()
        val useRelay = settings0.resolverRelay && !tcpMode
        UdpRelay.maxQps = if (useRelay) settings0.queryCap else 0
        var all = if (tcpMode) tcpEndpoints else cfg.resolverList()
        if (tcpMode) log("DNS transport: ${DnsTransport.label(settings0.dnsTransport)} (${tcpEndpoints.size} public resolvers, no resolver relay).")
        // v1.9.5: a blank DNS field (no dnsResolver, no dnsResolvers) used to mean "no resolver" -> hard
        // error, connect never attempted. Other SlowDNS clients treat a blank DNS field as "use the
        // phone/operator's own configured DNS", which on some networks is the ONLY resolver that is not
        // actively interfered with (see BUILD_STATUS.txt). Match that: fall back to the phone's own DNS
        // servers (ConnectivityManager's LinkProperties, same source as ResolverScanner.phoneDns) before
        // giving up, in UDP mode only (DoT/DoH already use their own fixed endpoint list).
        if (!tcpMode && all.isEmpty()) {
            val phone = ResolverScanner.phoneDns(context)
            if (phone.isNotEmpty()) {
                all = phone.map { "$it:53" }
                log("No DNS resolver set in the profile; using the phone's own DNS: ${phone.joinToString(", ")}")
            }
        }
        // Operator DNS (Robi / Airtel ...): added to the list for this connection only (the profile is not changed).
        if (useRelay && settings0.useOperatorDns) {
            val (merged, added) = ResolverScanner.withOperatorDns(context, all)
            if (added.isNotEmpty()) {
                all = merged
                log("Operator DNS added to the resolver list: ${added.joinToString(", ")}")
            }
        }
        // With the relay every tunnel already uses ALL resolvers, so many tunnels only add radio wake-ups
        // (battery) and queries per resolver (rate limits). More than RELAY_MAX_TUNNELS does not help.
        var n = cfg.dnsTunnels.coerceIn(1, MAX_TUNNELS)
        if (tcpMode && n > TCP_MAX_TUNNELS) {
            log("Using $TCP_MAX_TUNNELS tunnels instead of $n: each DoT/DoH tunnel is one long TLS connection.")
            n = TCP_MAX_TUNNELS
        }
        if (useRelay && all.size >= 2 && n > RELAY_MAX_TUNNELS) {
            log("Using $RELAY_MAX_TUNNELS tunnels instead of $n: with the resolver relay more tunnels only cost battery.")
            n = RELAY_MAX_TUNNELS
        }
        val bin = File(context.applicationInfo.nativeLibraryDir, "libdnstt.so")
        if (!bin.exists()) {
            log("ERROR: DNSTT binary not found at ${bin.path} (CPU not supported by this build?)")
            return emptyList()
        }
        if (all.isEmpty()) { log("ERROR: no DNS resolver set"); return emptyList() }

        // 1) leave out resolvers that failed recently
        val avoid = SettingsStore(context).badResolvers()
        var usable = all.filter { it !in avoid }
        if (usable.size < all.size) {
            if (usable.isEmpty()) {
                usable = all
                log("All resolvers left tunnels stuck recently; trying them again.")
            } else {
                log("Skipping resolvers that left tunnels stuck in the last 20 minutes: ${all.filter { it in avoid }.joinToString(", ") { it.removeSuffix(":53") }}")
            }
        }
        // 2) leave out resolvers that do not answer now; fastest first
        if (!tcpMode && usable.size > 1) {
            val res = ResolverScanner.check(domain, usable, cfg.dnsRecordType)
            val answered = res.filter { it.ok >= 1 }
            if (answered.isEmpty()) {
                log("Resolver check got no answers (no internet?); using the list as it is.")
            } else {
                val silent = res.filter { it.ok == 0 }
                if (silent.isNotEmpty()) log("No answer from ${silent.joinToString(", ") { it.resolver.removeSuffix(":53") }}; not using them.")
                usable = answered.map { it.resolver }
                log("Resolvers: " + answered.joinToString(", ") { "${it.resolver.removeSuffix(":53")} ${it.medianMs} ms" })
            }
        }
        // Resolver relay: each tunnel's dnstt-client talks to a local UDP relay that spreads its queries over ALL
        // usable resolvers (stock dnstt, any server). One session then uses every resolver at once, and a slow or
        // dead resolver is dropped inside the relay within seconds, with no tunnel restart.
        var relayOn = false
        if (useRelay && usable.size >= 2) {
            val rs = UdpRelay.parse(usable)
            if (rs.size >= 2) {
                try {
                    for (i in 0 until n) UdpRelay(UdpRelay.BASE_PORT + i, rs, UdpRelay.Sink { log(it) }).start()
                    relayResolvers = rs
                    relayOn = true
                } catch (e: Exception) {
                    UdpRelay.closeAll()
                    log("Resolver relay could not start (${e.message}); using one resolver per tunnel instead.")
                }
            }
        }
        relayMode = relayOn
        log(
            if (relayOn) "Starting $n DNSTT tunnel(s) through the resolver relay over ${relayResolvers.size} resolvers, domain=$domain"
            else if (n == 1) "Starting DNSTT: resolver=${usable[0]} domain=$domain"
            else "Starting $n DNSTT tunnels over ${usable.size} resolver(s) domain=$domain"
        )
        synchronized(poolLock) {
            poolResolvers = usable
            stuckCount.clear()
            for (i in 0 until MAX_TUNNELS) {
                tunnelResolver[i] = if (i < n) {
                    if (relayOn) "127.0.0.1:${UdpRelay.BASE_PORT + i}" else usable[i % usable.size]
                } else null
                lastRestart[i] = 0L
            }
        }
        tunnelCount = n
        val limiter = LineLimiter(log, max = if (n > 1) 40 else 20)
        val latches = List(n) { CountDownLatch(1) }
        val resolverOf = { i: Int -> synchronized(poolLock) { tunnelResolver[i] } ?: usable[0] }
        for (i in 0 until n) {
            launchTunnel(bin, i, n, resolverOf(i), key, domain, cfg.dnsRecordType, limiter, latches[i], log)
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

        // Watchdog: a tunnel that dies (or is stopped by onTunnelStuck) is restarted on the same port,
        // on the resolver it is assigned now, so the Xray config stays valid.
        val gen = watchGen
        thread(isDaemon = true, name = "dnstt-watchdog") {
            var tick = 0
            while (gen == watchGen) {
                try { Thread.sleep(3000) } catch (_: InterruptedException) { return@thread }
                if (gen != watchGen) return@thread
                tick++
                if (relayMode && tick % 20 == 0) log("Resolvers: " + UdpRelay.summary(relayResolvers)) // about once a minute
                for (i in alive) {
                    val pr = tunnelSlots.get(i)
                    if (gen == watchGen && (pr == null || !pr.isAlive)) {
                        val r = resolverOf(i)
                        restarts.incrementAndGet()
                        log("Tunnel #$i is restarting on 127.0.0.1:${DNSTT_BASE_PORT + i} via ${r.removeSuffix(":53")}")
                        launchTunnel(bin, i, n, r, key, domain, cfg.dnsRecordType, limiter, CountDownLatch(1), log)
                    }
                }
            }
        }
        return alive.map { DNSTT_BASE_PORT + it }
    }

    /**
     * Called when tunnel [idx] (process [p]) reported several failed stream openings in a short time,
     * i.e. its resolver is not carrying the traffic. The tunnel moves to the best other resolver; when
     * a second tunnel gets stuck on the same resolver, that resolver is treated as bad: its remaining
     * tunnels move away at once and it is skipped for the next 20 minutes. No test traffic is needed.
     */
    private fun onTunnelStuck(idx: Int, p: Process, log: (String) -> Unit) {
        if (relayMode) {
            // The relay already steers queries away from bad resolvers, so a stuck session is restarted on the
            // same relay (fresh DNSTT session); there is no resolver to move it to.
            val t = SystemClock.elapsedRealtime()
            synchronized(poolLock) {
                if (tunnelSlots.get(idx) !== p) return
                if (t - lastRestart[idx] < RESTART_COOLDOWN_MS) return
                lastRestart[idx] = t
            }
            log("Tunnel #$idx stopped carrying traffic; restarting it. Resolvers: ${UdpRelay.summary(relayResolvers)}")
            try { p.destroyForcibly() } catch (_: Throwable) { }
            return
        }
        val now = SystemClock.elapsedRealtime()
        var msg = ""
        var others: List<Int> = emptyList()
        var badResolver: String? = null
        synchronized(poolLock) {
            if (tunnelSlots.get(idx) !== p) return            // output of an old process of this tunnel
            if (now - lastRestart[idx] < RESTART_COOLDOWN_MS) return
            lastRestart[idx] = now
            val failed = tunnelResolver[idx]
            if (failed != null) stuckCount[failed] = (stuckCount[failed] ?: 0) + 1
            val target = chooseResolver(idx, failed)
            tunnelResolver[idx] = target
            msg = "Tunnel #$idx is stuck on ${failed?.removeSuffix(":53")}; moving it to ${target.removeSuffix(":53")}."
            if (failed != null && (stuckCount[failed] ?: 0) == BAD_AFTER) {
                badResolver = failed
                others = (0 until tunnelCount).filter { it != idx && tunnelResolver[it] == failed }
                for (j in others) { tunnelResolver[j] = chooseResolver(j, failed); lastRestart[j] = now }
            }
        }
        log(msg)
        val bad = badResolver
        if (bad != null) {
            try { SettingsStore(context).markBadResolver(bad) } catch (_: Throwable) { }
            log("Resolver ${bad.removeSuffix(":53")} left $BAD_AFTER tunnels stuck: it is skipped for 20 minutes" +
                (if (others.isNotEmpty()) " and its other tunnels (${others.joinToString { "#$it" }}) are moved now." else "."))
        }
        // The watchdog starts them again, on their new resolvers, within a few seconds.
        try { tunnelSlots.get(idx)?.destroyForcibly() } catch (_: Throwable) { }
        for (j in others) try { tunnelSlots.get(j)?.destroyForcibly() } catch (_: Throwable) { }
    }

    /** The resolver (other than [failed], if there is another) with the fewest stuck tunnels, then the fewest tunnels. Call with poolLock held. */
    private fun chooseResolver(idx: Int, failed: String?): String {
        val all = poolResolvers
        if (all.isEmpty()) return failed ?: ""
        val load = HashMap<String, Int>()
        for (i in 0 until tunnelCount) if (i != idx) tunnelResolver[i]?.let { load[it] = (load[it] ?: 0) + 1 }
        val others = all.filter { it != failed }
        val pool = if (others.isEmpty()) all else others
        return pool.minByOrNull { (stuckCount[it] ?: 0) * 100 + (load[it] ?: 0) } ?: all[0]
    }

    private fun launchTunnel(
        bin: File, i: Int, total: Int, resolver: String, key: String, domain: String, recordType: DnsRecordType,
        limiter: LineLimiter, ready: CountDownLatch, log: (String) -> Unit
    ) {
        try {
            // v1.9.0: libdnstt.so is VayDNS now (named flags, not positional; see DnsttSshEngine.kt for the
            // same change and why). -dnstt-compat unless the profile asked for a specific record type.
            val compat = !recordType.needsVayDnsServer()
            val pb = ProcessBuilder(
                listOf(bin.absolutePath) + DnsTransport.args(resolver) +
                    (if (compat) listOf("-dnstt-compat") else listOf("-record-type", recordType.flagValue())) +
                    listOf("-pubkey", key, "-domain", domain, "-listen", "127.0.0.1:${DNSTT_BASE_PORT + i}")
            ).redirectErrorStream(true)
            // Many tunnels: one Go thread each is enough and keeps CPU and battery use down.
            pb.environment()["GOMAXPROCS"] = if (total > 2) "1" else "2"
            val p = pb.start()
            tunnelSlots.set(i, p)
            val prefix = if (total > 1) "dnstt#$i" else "dnstt"
            thread(isDaemon = true, name = "dnstt-log-$i") {
                val hitTimes = LongArray(STUCK_HITS)
                var hitCount = 0
                try {
                    p.inputStream.bufferedReader().forEachLine {
                        if (it.contains("begin session")) ready.countDown()
                        if (it.contains("opening stream:")) {
                            // dnstt could not open a stream through its resolver. STUCK_HITS of these
                            // within STUCK_WINDOW_MS means the tunnel is not carrying traffic.
                            val now = SystemClock.elapsedRealtime()
                            hitTimes[hitCount % STUCK_HITS] = now
                            hitCount++
                            if (hitCount >= STUCK_HITS && now - hitTimes[hitCount % STUCK_HITS] <= STUCK_WINDOW_MS) {
                                hitCount = 0
                                onTunnelStuck(i, p, log)
                            }
                        }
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
