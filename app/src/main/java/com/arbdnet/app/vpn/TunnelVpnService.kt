package com.arbdnet.app.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import com.arbdnet.app.MainActivity
import com.arbdnet.app.R
import com.arbdnet.app.data.ProfileKind
import com.arbdnet.app.data.SecureProfileStore
import com.arbdnet.app.data.SettingsStore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.net.HttpURLConnection
import java.net.URL

class TunnelVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.arbdnet.app.vpn.START"
        const val ACTION_STOP = "com.arbdnet.app.vpn.STOP"
        const val EXTRA_PROFILE_ID = "profile_id"
        private const val MTU = 1500
        private const val SOCKS_PORT = 41080
        private const val CHANNEL_ID = "arbdnet_vpn"
        private const val NOTIF_ID = 1001
        private const val MAX_AUTO_RECONNECT = 5
        /** V2Ray: apps keep sending but nothing comes back for this long -> the tunnel is stuck. */
        private const val STALL_MS = 60_000L

        private val _status = MutableStateFlow("Disconnected")
        val status: StateFlow<String> = _status
        private val _log = MutableStateFlow("")
        val logText: StateFlow<String> = _log
        /** SystemClock.elapsedRealtime() when the VPN became connected, 0 when not connected. */
        private val _connectedAt = MutableStateFlow(0L)
        val connectedAt: StateFlow<Long> = _connectedAt
        private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

        fun appendLog(line: String, persist: Boolean = true) {
            val t = synchronized(clock) { clock.format(Date()) }
            val stamped = "$t $line"
            // Keep the in-memory log bounded; a long session must not grow it without limit.
            _log.update { cur ->
                val next = cur + "\n" + stamped
                if (next.length > 40_000) next.takeLast(30_000).substringAfter('\n') else next
            }
            if (persist) CrashReporter.logLine(stamped)
        }
        fun clearLog() { _log.value = "" }
    }

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> onFatal(e) }
    )
    @Volatile private var job: Job? = null
    @Volatile private var monitor: Job? = null
    @Volatile private var statsJob: Job? = null
    private var tun: ParcelFileDescriptor? = null
    @Volatile private var nativeFd = -1
    private var engine: TunnelEngine? = null
    @Volatile private var stopping = false
    @Volatile private var pendingStart: String? = null
    @Volatile private var currentProfileId: String? = null
    @Volatile private var currentProfileName: String = ""
    @Volatile private var currentKind: ProfileKind = ProfileKind.SLOWDNS_SSH
    @Volatile private var reconnectAttempts = 0

    private fun onFatal(e: Throwable) {
        appendLog("ERROR (caught): ${e.javaClass.simpleName}: ${e.message}")
        appendLog(e.stackTrace.take(6).joinToString("\n") { "  at $it" })
        _status.value = "Failed"
        stopVpn()
    }

    override fun onCreate() {
        super.onCreate()
        CrashReporter.init(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                pendingStart = null
                stopVpn()
            }
            ACTION_START -> {
                reconnectAttempts = 0
                val id = intent.getStringExtra(EXTRA_PROFILE_ID)
                if (stopping) {
                    pendingStart = id
                    appendLog("Previous disconnect still finishing; will connect right after.")
                } else {
                    startVpn(id)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startVpn(profileId: String?) {
        if (tun != null || job?.isActive == true) {
            appendLog("Already connecting or connected.")
            return
        }
        appendLog("Connect requested. Loading tun2socks library...")
        if (!Tun2Socks.available) {
            _status.value = "Failed"
            appendLog("VPN not started: tun2socks failed to load: ${Tun2Socks.loadError}")
            stopSelf()
            return
        }
        val cfg = SecureProfileStore(this).load().firstOrNull { it.id == profileId }
        if (cfg == null) {
            _status.value = "Failed"
            appendLog("VPN not started: no server selected.")
            stopSelf()
            return
        }
        currentProfileId = cfg.id
        currentProfileName = cfg.profileName
        currentKind = cfg.kind
        _status.value = "Connecting…"
        job = scope.launch {
            val eng: TunnelEngine =
                if (cfg.kind == ProfileKind.V2RAY) V2RayEngine(applicationContext) else DnsttSshEngine(applicationContext)
            engine = eng
            val ok = eng.start(cfg) { appendLog(it) }
            if (stopping) return@launch
            if (!ok) {
                _status.value = "Failed"
                appendLog("Tunnel/SSH failed, VPN not started.")
                stopSelf()
                return@launch
            }
            // V2Ray profiles can use a real DNS server through the tunnel (UDP works with Xray);
            // otherwise hev answers DNS itself (fast fake DNS).
            val vpnDns = cfg.vpnDns.trim().takeIf { cfg.kind == ProfileKind.V2RAY && it.isNotEmpty() }
                ?: Tun2Socks.MAPDNS_ADDRESS
            val builder = Builder()
                .setSession("ARBDNEt VPN")
                .setMtu(MTU)
                .addAddress("10.7.0.2", 32)
                .addRoute("0.0.0.0", 0)
                .addDnsServer(vpnDns)
                // Keep our own app outside the VPN so the DNSTT client does not loop.
                .addDisallowedApplication(packageName)
            val fd = builder.establish()
            if (stopping) { try { fd?.close() } catch (_: Throwable) { }; return@launch }
            if (fd == null) {
                _status.value = "Failed"
                appendLog("VPN permission not granted or TUN could not open.")
                eng.stop { appendLog(it) }
                stopSelf()
                return@launch
            }
            tun = fd
            appendLog("TUN interface established. Starting tun2socks...")
            // The native library gets its own duplicate so closing it cannot clash with
            // ParcelFileDescriptor ownership (fdsan abort on Android 10+).
            val dupFd = try {
                ParcelFileDescriptor.dup(fd.fileDescriptor).detachFd()
            } catch (e: Exception) {
                appendLog("ERROR: cannot duplicate TUN fd: ${e.message}")
                -1
            }
            nativeFd = dupFd
            val rc = if (dupFd < 0) -2 else Tun2Socks.start(cacheDir, dupFd, "127.0.0.1", SOCKS_PORT, MTU, if (cfg.kind == ProfileKind.V2RAY) 81920 else 0)
            if (rc != 0) {
                appendLog("tun2socks start failed (code $rc). Stopping VPN.")
                _status.value = "Failed"
                stopVpn()
                return@launch
            }
            TrafficCounter.reset()
            _connectedAt.value = SystemClock.elapsedRealtime()
            _status.value = "Connected"
            appendLog("VPN connected. Device traffic goes through the tunnel.")
            showConnectedNotification()
            ensureWakeLock()
            startMonitor()
            if (cfg.kind == ProfileKind.V2RAY) {
                startStats()
                scope.launch { V2RayEngine.probe(cfg.v2ViaDns) { appendLog(it) } }
            }
        }
    }

    /**
     * Watches the tunnel. If DNSTT or SSH dies the TUN would silently blackhole all traffic,
     * so we tear everything down and (if enabled) reconnect automatically.
     */
    /** Downloads at most 256 KiB through the active VPN route and returns measured Mbps. */
    private suspend fun runSpeedProbe256k(): Double = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val conn = (URL("https://speed.cloudflare.com/__down?bytes=262144&cachebust=${System.currentTimeMillis()}").openConnection() as HttpURLConnection)
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 10_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("Cache-Control", "no-cache, no-store")
            conn.setRequestProperty("Accept-Encoding", "identity")
            val started = SystemClock.elapsedRealtimeNanos()
            val code = conn.responseCode
            if (code !in 200..299) throw java.io.IOException("HTTP $code")
            var total = 0L
            val buffer = ByteArray(8192)
            conn.inputStream.use { input ->
                while (total < 256L * 1024L) {
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), 256L * 1024L - total).toInt())
                    if (n < 0) break
                    total += n
                }
            }
            val elapsed = (SystemClock.elapsedRealtimeNanos() - started).coerceAtLeast(1L) / 1_000_000_000.0
            if (total < 32 * 1024L) throw java.io.IOException("Only $total bytes received")
            total * 8.0 / elapsed / 1_000_000.0
        } finally {
            conn.disconnect()
        }
    }

    private fun startMonitor() {
        monitor?.cancel()
        monitor = scope.launch {
            val upSince = SystemClock.elapsedRealtime()
            // 30-second windows let Auto Server Boost react sooner without constantly probing the network.
            var statT = upSince
            var statRx = TrafficCounter.rx.get()
            var statTx = TrafficCounter.tx.get()
            var statQ = UdpRelay.QUERIES.get()
            var lowSpeedTests = 0       // consecutive 256 KB tests below the boost threshold
            var lastBoostTest = upSince
            var collapsedMinutes = 0    // consecutive windows with upload active but almost no download
            var lastAutoRefresh = 0L
            var lastRegular = 0L
            var lastCollapse = 0L
            while (true) {
                // V2Ray profiles check less often (battery); SSH profiles keep the original 4 s.
                delay(if (currentKind == ProfileKind.V2RAY) 8000 else 4000)
                if (stopping) break
                TrafficCounter.commit(SettingsStore(applicationContext))
                ensureWakeLock()
                val tNow = SystemClock.elapsedRealtime()
                // Regular port change every 90 s (test of the per-port throttling idea).
                if (currentKind == ProfileKind.V2RAY && tNow - lastRegular >= 90_000 &&
                    SettingsStore(applicationContext).rotateRegular
                ) {
                    lastRegular = tNow
                    appendLog("Regular port change: relay moved to new UDP ports (${UdpRelay.rotateAll()} relays).")
                }
                if (tNow - statT >= 30_000) {
                    val secs = (tNow - statT) / 1000.0
                    val rxNow = TrafficCounter.rx.get()
                    val txNow = TrafficCounter.tx.get()
                    val rxDelta = (rxNow - statRx).coerceAtLeast(0)
                    val txDelta = (txNow - statTx).coerceAtLeast(0)
                    val down = rxDelta * 8 / secs / 1_000_000.0 // Mbit/s
                    val up = txDelta * 8 / secs / 1_000_000.0
                    val qNow = UdpRelay.QUERIES.get()
                    val qps = (qNow - statQ) / secs
                    statQ = qNow
                    val tun = if (currentKind == ProfileKind.V2RAY) V2RayEngine.tunnelsText() else ""
                    appendLog(
                        "Speed last ${secs.toInt()}s: down %.2f Mbps, up %.2f Mbps, %d queries/s".format(down, up, qps.toInt()) +
                            (if (tun.isNotEmpty()) " | tunnels $tun, restarts ${V2RayEngine.restarts.get()}" else "") +
                            (if (TrafficCounter.visible.value) "" else " | screen off/app hidden")
                    )
                    statT = tNow; statRx = rxNow; statTx = txNow
                    // Auto Server Boost now uses a real, capped 256 KB HTTPS download probe every 3 minutes.
                    // The probe runs from the VPN app process without protect(), so it follows the VPN route.
                    if (currentKind == ProfileKind.V2RAY && SettingsStore(applicationContext).autoServerBoost &&
                        tNow - lastBoostTest >= 3 * 60_000L && V2RayEngine.tunnelsText().isNotEmpty()
                    ) {
                        lastBoostTest = tNow
                        val testedMbps = runCatching { runSpeedProbe256k() }.getOrNull()
                        if (testedMbps == null) {
                            lowSpeedTests = 0
                            appendLog("AUTO SERVER BOOST: 256 KB data test failed or timed out; no tunnel change made.")
                        } else {
                            appendLog("AUTO SERVER BOOST: 256 KB VPN data test = %.2f Mbps.".format(testedMbps))
                            if (testedMbps < 1.0) lowSpeedTests++ else lowSpeedTests = 0
                            if (lowSpeedTests >= 2 && (lastAutoRefresh == 0L || tNow - lastAutoRefresh >= 3 * 60_000L)) {
                                lastAutoRefresh = tNow
                                lowSpeedTests = 0
                                appendLog("AUTO SERVER BOOST: two consecutive tests below 1.00 Mbps; refreshing DNSTT tunnels one at a time.")
                                V2RayEngine.refreshTunnels { appendLog(it) }
                            }
                        }
                    }
                    // Speed collapsed (sending, almost nothing back): new UDP source ports for the relay.
                    if (down < 0.15 && up >= 0.15) collapsedMinutes++ else collapsedMinutes = 0
                    if (collapsedMinutes >= 1 && currentKind == ProfileKind.V2RAY &&
                        SettingsStore(applicationContext).rotateOnCollapse && tNow - lastCollapse >= 2 * 60_000
                    ) {
                        lastCollapse = tNow
                        collapsedMinutes = 0
                        appendLog("Speed collapsed: relay moved to new UDP ports (${UdpRelay.rotateAll()} relays). Watch the next Speed line.")
                    }
                }

                if (!engineHealthy()) {
                    handleTunnelLost("Tunnel dropped (SSH or DNSTT ended).")
                    break
                }
                // V2Ray: after 90 s up, earlier drops no longer use up the reconnect attempts.
                if (currentKind == ProfileKind.V2RAY && SystemClock.elapsedRealtime() - upSince > 90_000) {
                    reconnectAttempts = 0
                }
            }
        }
    }

    private fun handleTunnelLost(message: String) {
        appendLog(message)
        val auto = SettingsStore(applicationContext).autoReconnect
        if (auto && reconnectAttempts < MAX_AUTO_RECONNECT) {
            reconnectAttempts++
            appendLog("Auto reconnect attempt $reconnectAttempts/$MAX_AUTO_RECONNECT...")
            pendingStart = currentProfileId
        } else if (auto) {
            appendLog("Auto reconnect gave up after $MAX_AUTO_RECONNECT attempts.")
        }
        stopVpn()
    }

    private fun engineHealthy(): Boolean =
        if (currentKind == ProfileKind.V2RAY) V2RayEngine.isHealthy() else DnsttSshEngine.isHealthy()

    /**
     * V2Ray profiles. Live speed comes from hev's packet counters, and the same counters detect a
     * stuck tunnel at no data cost: apps keep sending but nothing comes back for 60 s -> reconnect.
     * Samples every 1 s while the screen is on top, every 10 s in the background (battery).
     */
    private fun startStats() {
        statsJob?.cancel()
        statsJob = scope.launch {
            var lastTx = 0L
            var lastRx = 0L
            var stallSince = 0L
            var txAtStall = 0L
            // hev counters may carry over from an earlier run: count only what is new in this session.
            val b0 = Tun2Socks.stats()
            val baseTx = if (b0 != null && b0.size >= 4) b0[1] else 0L
            val baseRx = if (b0 != null && b0.size >= 4) b0[3] else 0L
            while (true) {
                if (TrafficCounter.visible.value) {
                    delay(1000)
                } else {
                    // Wakes at once when the app comes back to the screen.
                    withTimeoutOrNull(10_000) { TrafficCounter.visible.first { it } }
                }
                if (stopping) break
                val st = Tun2Socks.stats() ?: continue
                if (st.size < 4) continue
                val tx = (st[1] - baseTx).coerceAtLeast(0L)
                val rx = (st[3] - baseRx).coerceAtLeast(0L)
                // hev counts from the TUN's point of view, so for V2Ray its "tx" is what the apps downloaded.
                // Your screenshot (28 MB down / 67 MB up during a speed test) showed the two swapped, so they are swapped here.
                TrafficCounter.tx.set(rx)
                TrafficCounter.rx.set(tx)
                val now = SystemClock.elapsedRealtime()
                if (rx > lastRx) {
                    stallSince = 0L // something came back: alive
                } else if (tx > lastTx && stallSince == 0L) {
                    stallSince = now
                    txAtStall = lastTx
                }
                lastTx = tx
                lastRx = rx
                if (stallSince != 0L && now - stallSince >= STALL_MS && tx - txAtStall >= 4096) {
                    handleTunnelLost("No data came back for ${STALL_MS / 1000} s while apps were sending. The tunnel looks stuck.")
                    break
                }
            }
        }
    }

    /**
     * Full teardown in a fixed order, on a background thread, so that a new connection never
     * starts while the old tunnel is still half alive (stale SSH/DNSTT/hev/TUN state).
     */
    private fun stopVpn() {
        if (stopping) return
        stopping = true
        val keepFailed = _status.value == "Failed"
        val wasConnected = _connectedAt.value != 0L
        _connectedAt.value = 0L
        _status.value = "Disconnecting…"
        scope.launch {
            try {
                appendLog("Stopping VPN...")
                releaseWakeLock()
                try { TrafficCounter.commit(SettingsStore(applicationContext)) } catch (_: Throwable) { }
                monitor?.cancel()
                monitor = null
                statsJob?.cancel()
                statsJob = null
                job?.cancel()
                job = null
                if (Tun2Socks.available) {
                    Tun2Socks.stop()
                    appendLog("tun2socks stopped")
                }
                closeNativeFd()
                try { tun?.close() } catch (_: Throwable) { }
                tun = null
                val e = engine
                engine = null
                e?.stop { appendLog(it) }
                DnsttSshEngine.killLeftovers()
                V2RayEngine.killLeftovers()
                appendLog("Engine cleaned up")
            } catch (t: Throwable) {
                appendLog("Stop error: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                stopping = false
                val next = pendingStart
                pendingStart = null
                if (next != null) {
                    appendLog("Reconnecting...")
                    startVpn(next)
                } else {
                    _status.value = if (keepFailed) "Failed" else "Disconnected"
                    appendLog("VPN stopped.")
                    // Let go of foreground mode but keep the notification, so the next line can replace or cancel it.
                    try { stopForeground(STOP_FOREGROUND_DETACH) } catch (_: Throwable) { }
                    if (wasConnected) showDisconnectedNotification() else cancelNotification()
                    stopSelf()
                }
            }
        }
    }

    // ---------- notifications (plain notifications; the system also shows its own VPN key icon)

    private fun notificationManager(): NotificationManager {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "VPN status", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return nm
    }

    private fun baseNotification(title: String, text: String): Notification.Builder {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_vpn)
            .setLargeIcon(BitmapFactory.decodeResource(resources, R.drawable.logo_header))
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
    }

    private fun showConnectedNotification() {
        val n = try {
            // Creates the notification channel if it does not exist yet. startForeground() does not do that,
            // and Android then kills the app with "Bad notification for startForeground: invalid channel".
            notificationManager()
            val stopPi = PendingIntent.getService(
                this, 1,
                Intent(this, TunnelVpnService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            baseNotification("ARBDNEt VPN connected", currentProfileName)
                .setOngoing(true)
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stat_vpn), "Disconnect", stopPi
                    ).build()
                )
                .build()
        } catch (_: Throwable) {
            return
        }
        // Foreground service: Android keeps the VPN process alive when the screen is off or memory is low.
        // The notification is required for that, so it is shown even when "Notifications" is off.
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (_: Throwable) {
            appendLog("Could not run as a foreground service; using a normal notification.")
            if (SettingsStore(this).notifications) {
                try { notificationManager().notify(NOTIF_ID, n) } catch (_: Throwable) { }
            }
        }
    }

    // ---------- wake lock (setting "Keep speed up with the screen off")

    private var wakeLock: PowerManager.WakeLock? = null

    private fun ensureWakeLock() {
        try {
            if (!SettingsStore(this).keepAwake) { releaseWakeLock(); return }
            val wl = wakeLock ?: getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ARBDNEt:tunnel")
                .also { it.setReferenceCounted(false); wakeLock = it }
            // Timeout as a safety net; the monitor loop takes it again when it runs out.
            if (!wl.isHeld) wl.acquire(6 * 60 * 60 * 1000L)
        } catch (_: Throwable) { }
    }

    private fun releaseWakeLock() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) { }
    }

    private fun showDisconnectedNotification() {
        if (!SettingsStore(this).notifications) { cancelNotification(); return }
        try {
            val n = baseNotification("ARBDNEt VPN disconnected", "Tap to open the app")
                .setAutoCancel(true)
                .setTimeoutAfter(10_000)
                .build()
            notificationManager().notify(NOTIF_ID, n)
        } catch (_: Throwable) { }
    }

    private fun cancelNotification() {
        try { getSystemService(NotificationManager::class.java).cancel(NOTIF_ID) } catch (_: Throwable) { }
    }

    /** Closes the native copy of the TUN fd if the native library did not already close it. */
    private fun closeNativeFd() {
        val fd = nativeFd
        nativeFd = -1
        if (fd < 0) return
        try {
            val target = Os.readlink("/proc/self/fd/$fd")
            if (target.contains("tun")) {
                ParcelFileDescriptor.adoptFd(fd).close()
                appendLog("Closed leftover TUN fd")
            }
        } catch (_: Throwable) {
            // Already closed by native code.
        }
    }

    override fun onRevoke() { stopVpn() }

    override fun onDestroy() {
        // Last-resort cleanup so nothing keeps running or holding ports after the service dies.
        _connectedAt.value = 0L
        releaseWakeLock()
        try { if (Tun2Socks.available) Tun2Socks.requestStop() } catch (_: Throwable) { }
        closeNativeFd()
        try { tun?.close() } catch (_: Throwable) { }
        tun = null
        DnsttSshEngine.killLeftovers()
        V2RayEngine.killLeftovers()
        scope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }
}
