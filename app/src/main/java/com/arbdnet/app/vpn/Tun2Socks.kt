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
    private const val TCP_BUFFER = 131072
    private const val TASK_STACK = 20480 + TCP_BUFFER

    fun start(cacheDir: File, tunFd: Int, socksHost: String, socksPort: Int, mtu: Int, taskStack: Int = 0): Int {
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
                // v1.8.0: bigger TCP buffer (hev default 64 KB) = more data in flight per connection over a high-latency
                // DNS tunnel. hev needs task-stack >= 20480 + tcp-buffer-size. Shorter idle timeouts free dead sessions sooner.
                "  task-stack-size: ${maxOf(taskStack, TASK_STACK)}\n" +
                "  tcp-buffer-size: $TCP_BUFFER\n" +
                "  udp-copy-buffer-nums: 16\n" +
                "  tcp-read-write-timeout: 180000\n" +
                "  udp-read-write-timeout: 30000\n" +
                "  log-level: warn\n"
            )
            if (TProxyService.TProxyStartService(cfg.absolutePath, tunFd)) 0 else -3
        } catch (e: Throwable) {
            -1
        }
    }

    /** Non-blocking stop request (safe on the main thread). */
    fun requestStop() {
        try { TProxyService.TProxyStopService() } catch (_: Throwable) { }
    }

    /**
     * hev counters: [txPackets, txBytes, rxPackets, rxBytes]. Used for the live speed with V2Ray
     * profiles (the SSH engine counts bytes in its SOCKS relay instead).
     * If Upload/Download look swapped on a real phone, swap tx/rx where this is consumed.
     */
    fun stats(): LongArray? = try { TProxyService.TProxyGetStats() } catch (_: Throwable) { null }

    fun isRunning(): Boolean = try { TProxyService.TProxyIsRunning() } catch (_: Throwable) { false }

    /** Stops hev and waits up to 3 s until it has really exited. Call from a background thread. */
    fun stop() {
        requestStop()
        val deadline = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < deadline && isRunning()) {
            try { Thread.sleep(100) } catch (_: InterruptedException) { break }
        }
    }
}
