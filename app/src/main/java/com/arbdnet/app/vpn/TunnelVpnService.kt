package com.arbdnet.app.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import com.arbdnet.app.data.SecureProfileStore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class TunnelVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.arbdnet.app.vpn.START"
        const val ACTION_STOP = "com.arbdnet.app.vpn.STOP"
        const val EXTRA_PROFILE_ID = "profile_id"
        private const val MTU = 1500
        private const val SOCKS_PORT = 41080

        private val _status = MutableStateFlow("Disconnected")
        val status: StateFlow<String> = _status
        private val _log = MutableStateFlow("")
        val logText: StateFlow<String> = _log

        fun appendLog(line: String, persist: Boolean = true) {
            _log.value = _log.value + "\n" + line
            if (persist) CrashReporter.logLine(line)
        }
        fun clearLog() { _log.value = "" }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> onFatal(e) })
    private var job: Job? = null
    private var tun: ParcelFileDescriptor? = null
    private var engine: DnsttSshEngine? = null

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
            ACTION_STOP -> stopVpn()
            ACTION_START -> startVpn(intent.getStringExtra(EXTRA_PROFILE_ID))
        }
        return START_NOT_STICKY
    }

    private fun startVpn(profileId: String?) {
        if (tun != null) return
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
        _status.value = "Connecting…"
        job = scope.launch {
            val eng = DnsttSshEngine(applicationContext)
            engine = eng
            val ok = eng.start(cfg) { appendLog(it) }
            if (!ok) {
                _status.value = "Failed"
                appendLog("Tunnel/SSH failed, VPN not started.")
                stopSelf()
                return@launch
            }
            val builder = Builder()
                .setSession("ARBDNEt")
                .setMtu(MTU)
                .addAddress("10.7.0.2", 32)
                .addRoute("0.0.0.0", 0)
                .addDnsServer(Tun2Socks.MAPDNS_ADDRESS)
                // Keep our own app outside the VPN so the DNSTT client does not loop.
                .addDisallowedApplication(packageName)
            val fd = builder.establish()
            if (fd == null) {
                _status.value = "Failed"
                appendLog("VPN permission not granted or TUN could not open.")
                eng.stop { appendLog(it) }
                stopSelf()
                return@launch
            }
            tun = fd
            appendLog("TUN interface established. Starting tun2socks...")
            // Give the native library its own duplicate so it can close it without
            // clashing with ParcelFileDescriptor ownership (fdsan abort on Android 10+).
            val nativeFd = try {
                ParcelFileDescriptor.dup(fd.fileDescriptor).detachFd()
            } catch (e: Exception) {
                appendLog("ERROR: cannot duplicate TUN fd: ${e.message}")
                -1
            }
            val rc = if (nativeFd < 0) -2 else Tun2Socks.start(cacheDir, nativeFd, "127.0.0.1", SOCKS_PORT, MTU)
            if (rc != 0) {
                appendLog("tun2socks start failed (code $rc). Stopping VPN.")
                stopVpn()
                return@launch
            }
            _status.value = "Connected"
            appendLog("VPN connected. Device traffic goes through the tunnel.")
        }
    }

    private fun stopVpn() {
        _status.value = "Disconnecting…"
        try { if (Tun2Socks.available) Tun2Socks.stop() } catch (_: Throwable) {}
        try { tun?.close() } catch (_: Throwable) {}
        tun = null
        val e = engine
        engine = null
        scope.launch {
            e?.stop { appendLog(it) }
            _status.value = "Disconnected"
            appendLog("VPN stopped.")
            stopSelf()
        }
    }

    override fun onRevoke() { stopVpn() }

    override fun onDestroy() {
        try { tun?.close() } catch (_: Throwable) {}
        scope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }
}
