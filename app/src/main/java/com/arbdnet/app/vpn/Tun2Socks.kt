package com.arbdnet.app.vpn

import hev.htproxy.TProxyService
import java.io.File

/**
 * Bridge between the Android TUN file descriptor and the local SOCKS5 proxy,
 * using the official hev-socks5-tunnel library (built with ndk-build in CI).
 * If the library is missing or fails to load, available == false and the VPN
 * refuses to start, so the phone's internet is never cut off by mistake.
 */
object Tun2Socks {
    var loadError: String? = null
        private set

    val available: Boolean = try {
        System.loadLibrary("hev-socks5-tunnel")
        true
    } catch (e: Throwable) {
        loadError = "${e.javaClass.simpleName}: ${e.message}"
        false
    }

    /** DNS address the VPN advertises; hev answers it itself (mapdns). */
    const val MAPDNS_ADDRESS = "198.18.0.2"

    fun start(cacheDir: File, tunFd: Int, socksHost: String, socksPort: Int, mtu: Int): Int {
        return try {
            val cfg = File(cacheDir, "hev-tunnel.yml")
            cfg.writeText(
                "tunnel:\n" +
                "  mtu: $mtu\n" +
                "socks5:\n" +
                "  port: $socksPort\n" +
                "  address: $socksHost\n" +
                "  udp: 'udp'\n" +
                "mapdns:\n" +
                "  address: $MAPDNS_ADDRESS\n" +
                "  port: 53\n" +
                "  network: 100.64.0.0\n" +
                "  netmask: 255.192.0.0\n" +
                "  cache-size: 10000\n" +
                "misc:\n" +
                "  log-level: warn\n"
            )
            if (TProxyService.TProxyStartService(cfg.absolutePath, tunFd)) 0 else -3
        } catch (e: Throwable) {
            -1
        }
    }

    fun stop() {
        try { TProxyService.TProxyStopService() } catch (_: Throwable) { }
    }
}
