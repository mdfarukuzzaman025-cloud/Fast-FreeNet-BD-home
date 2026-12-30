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
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
        /** Last reconnect started by Auto Server Boost (survives the service restart it causes). */
        @Volatile private var lastBoostReconnect = 0L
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

        @Volatile var hide = false
        @Volatile var secrets: List<String> = emptyList()
        private val SENSITIVE = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}|[0-9a-fA-F]{64}|\\b\\d{1,3}(\\.\\d{1,3}){3}\\b")

        fun appendLog(raw: String, persist: Boolean = true) {
            var line = if (hide) SENSITIVE.replace(raw, "***") else raw
            for (s in secrets) line = line.replace(s, "***", true)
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
        try { getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
            NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), netWatch) } catch (_: Exception) { }
    }

    // Only physical networks are watched: our own VPN coming up must never count as a network change.
    private val physical = LinkedHashMap<Network, Boolean>() // network -> is Wi-Fi/Ethernet
    private var lastNet: Network? = null
    private var lastNetReconnect = 0L
    private val netWatch = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            physical[network] = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            check()
        }
        override fun onLost(network: Network) {
            physical.remove(network)
            check()
        }
        private fun check() {
            val best = physical.entries.firstOrNull { it.value }?.key ?: physical.keys.firstOrNull() ?: return
            val changed = lastNet != null && lastNet != best
            lastNet = best
            val now = SystemClock.elapsedRealtime()
            if (changed && _connectedAt.value != 0L && now - lastNetReconnect > 15_000 &&
                SettingsStore(applicationContext).autoReconnect
            ) {
                lastNetReconnect = now
                reconnectAttempts = 0
                handleTunnelLost("Network changed; reconnecting.")
            }
        }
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
        cfg.blocked(com.arbdnet.app.Vault.phoneId(this))?.let {
            _status.value = "Failed"; appendLog("ERROR: $it"); stopSelf(); return
        }
        val prefs = SettingsStore(this)
        hide = prefs.hideInLogs || cfg.locked
        secrets = if (cfg.locked) listOf(cfg.v2Host, cfg.sshHost, cfg.nameserver, cfg.tunnelDomain, cfg.sshUsername, cfg.v2Sni, cfg.v2HostHeader).filter { it.length > 2 } else emptyList()
        currentProfileId = cfg.id
        currentProfileName = cfg.profileName
        currentKind = cfg.kind
        _status.value = "Connecting…"
        job = scope.launch {
            val eng: TunnelEngine =
                if (cfg.kind == ProfileKind.V2RAY) V2RayEngine(applicationContext) else DnsttSshEngine(applicationContext)
            engine = eng
            val types = listOf("AUTOMATIC", "NULL", "CNAME", "A")
            val run = if (prefs.smartRecord) cfg.copy(dnsRecordType = com.arbdnet.app.data.DnsRecordType.valueOf(types[reconnectAttempts % 4])) else cfg
            val ok = eng.start(run) { appendLog(it) }
            if (stopping) return@launch
            if (!ok && reconnectAttempts in (if (prefs.smartRecord) 0 else 1) until MAX_AUTO_RECONNECT) {
                reconnectAttempts++
                appendLog("Reconnect failed; try $reconnectAttempts/$MAX_AUTO_RECONNECT shortly.")
                delay(5000L * reconnectAttempts)
                pendingStart = cfg.id
                stopVpn()
                return@launch
            }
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
    private fun startMonitor() {
        monitor?.cancel()
        monitor = scope.launch {
            val upSince = SystemClock.elapsedRealtime()
            // 30-second windows let Auto Server Boost react sooner without constantly probing the network.
            var statT = upSince
            var statRx = TrafficCounter.rx.get()
            var statTx = TrafficCounter.tx.get()
            var statQ = UdpRelay.QUERIES.get()
            var lastRegular = 0L
            // Auto Server Boost collapse watch (v1.7.10): ~8 s windows of the same hev counters, no test traffic.
            var colT = upSince
            var colRx = TrafficCounter.rx.get()
            var colTx = TrafficCounter.tx.get()
            var lastRotate = 0L
            var collapseStreak = 0      // port changes in a row that did not bring the speed back
            var collapseSince = 0L      // when the current collapse began (0 = speed is fine)
            while (true) {
                // V2Ray profiles check less often (battery); SSH profiles keep the original 4 s.
                delay(if (currentKind == ProfileKind.V2RAY) 8000 else 4000)
                if (stopping) break
                TrafficCounter.commit(SettingsStore(applicationContext))
                ensureWakeLock()
                val saved = SecureProfileStore(applicationContext).load().firstOrNull { it.id == currentProfileId }
                if (saved != null && saved.expiresAt > 0 && System.currentTimeMillis() > saved.expiresAt) {
                    appendLog("This config has expired."); stopVpn(); break
                }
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
                    val perTunnel = UdpRelay.tunnelStatsText(secs)
                    appendLog(
                        "Speed last ${secs.toInt()}s: down %.2f Mbps, up %.2f Mbps, %d queries/s".format(down, up, qps.toInt()) +
                            (if (tun.isNotEmpty()) " | tunnels $tun, restarts ${V2RayEngine.restarts.get()}" else "") +
                            (if (perTunnel.isNotEmpty()) " | per tunnel $perTunnel" else "") +
                            (if (TrafficCounter.visible.value) "" else " | screen off/app hidden")
                    )
                    statT = tNow; statRx = rxNow; statTx = txNow
                }

                // AUTO SERVER BOOST (v1.7.9). Field test: when the speed collapses (apps send, almost nothing comes back),
                // new UDP source ports for the resolver relay bring the speed back; restarting DNSTT sessions did not, and
                // a query-rate cap made things slower. So: detect the collapse from hev's own counters (no test download,
                // no data cost) and give the relay new ports. If several port changes in a row do not help, reconnect.
                var boostLost = false  // Kotlin 2.0: no break out of a lambda, so a flag is used
                val bst = SettingsStore(applicationContext)
                if (tNow - colT >= 8_000) {
                    val cs = (tNow - colT) / 1000.0
                    val rxN = TrafficCounter.rx.get()
                    val txN = TrafficCounter.tx.get()
                    val cDown = (rxN - colRx).coerceAtLeast(0) * 8 / cs / 1_000_000.0
                    val cUp = (txN - colTx).coerceAtLeast(0) * 8 / cs / 1_000_000.0
                    colT = tNow; colRx = rxN; colTx = txN
                    if ((bst.autoServerBoost || bst.rotateOnCollapse) && cDown < 0.15 && cUp >= 0.15) {
                        if (collapseSince == 0L) collapseSince = tNow
                        // First port change fast; if it did not help, keep the gaps longer so the relay is not reset all the time.
                        if (tNow - lastRotate >= (if (collapseStreak == 0) 20_000L else 45_000L)) {
                            lastRotate = tNow
                            collapseStreak++
                            val n = UdpRelay.rotateAll()
                            appendLog("AUTO SERVER BOOST: speed collapsed (down %.2f / up %.2f Mbps); relay moved to new UDP ports (%d relays), try %d.".format(cDown, cUp, n, collapseStreak))
                            if (tNow - collapseSince >= 600_000L &&
                                (lastBoostReconnect == 0L || tNow - lastBoostReconnect >= 1_800_000L) &&
                                bst.autoServerBoost && bst.autoReconnect && currentKind == ProfileKind.V2RAY) {
                                // v1.7.10 field log: reconnecting every 4 minutes never brought the speed back. Rare now.
                                lastBoostReconnect = tNow
                                handleTunnelLost("AUTO SERVER BOOST: no recovery for 10 minutes ($collapseStreak port changes); reconnecting once.")
                                boostLost = true
                            }
                        }
                    } else if (cDown >= 0.5) {
                        if (collapseSince != 0L) {
                            appendLog("AUTO SERVER BOOST: speed is back (down %.2f Mbps) %d s after the collapse began, after %d port change(s).".format(cDown, (tNow - collapseSince) / 1000, collapseStreak))
                        }
                        collapseStreak = 0
                        collapseSince = 0L
                    }
                }
                if (boostLost) break

                if (!engineHealthy()) {
                    handleTunnelLost("Tunnel dropped (SSH or DNSTT ended).")
                    break
                }
                // V2Ray: after 90 s up, earlier drops no longer use up the reconnect attempts.
                if (SystemClock.elapsedRealtime() - upSince > 90_000) {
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
            // v1.7.14: names say what the numbers are. hev's "tx" is what the apps DOWNLOADED, its "rx" what they UPLOADED
            // (the swap below, found with the v1.7.2 screenshot). Before 1.7.14 the stall test below used them the other
            // way round ("upload grew = something came back"), so it could never see "apps send, nothing comes back".
            var lastDown = 0L
            var lastUp = 0L
            var stallSince = 0L
            var upAtStall = 0L
            // hev counters may carry over from an earlier run: count only what is new in this session.
            val b0 = Tun2Socks.stats()
            val baseDown = if (b0 != null && b0.size >= 4) b0[1] else 0L
            val baseUp = if (b0 != null && b0.size >= 4) b0[3] else 0L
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
                val down = (st[1] - baseDown).coerceAtLeast(0L)
                val up = (st[3] - baseUp).coerceAtLeast(0L)
                TrafficCounter.rx.set(down)
                TrafficCounter.tx.set(up)
                val now = SystemClock.elapsedRealtime()
                if (down > lastDown) {
                    stallSince = 0L // something came back: alive
                } else if (up > lastUp && stallSince == 0L) {
                    stallSince = now
                    upAtStall = lastUp
                }
                lastDown = down
                lastUp = up
                if (stallSince != 0L && now - stallSince >= STALL_MS && up - upAtStall >= 4096) {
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
                val old = job
                old?.cancel()
                withTimeoutOrNull(8000) { old?.join() }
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
        try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(netWatch) } catch (_: Exception) { }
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
