package com.arbdnet.app.vpn

/**
 * Bridge between the Android TUN file descriptor and the local SOCKS5 proxy.
 * The native library "tun2socks" must be built and packaged in jniLibs.
 * If it is missing, available == false and VPN will refuse to start,
 * so the phone's internet is never cut off by mistake.
 */
object Tun2Socks {
    val available: Boolean = try {
        System.loadLibrary("tun2socks")
        true
    } catch (e: UnsatisfiedLinkError) {
        false
    }

    @JvmStatic external fun startNative(tunFd: Int, socksHost: String, socksPort: Int, mtu: Int): Int
    @JvmStatic external fun stopNative()
}
