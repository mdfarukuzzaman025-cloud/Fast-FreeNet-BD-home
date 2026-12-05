package com.arbdnet.app.vpn

import com.arbdnet.app.data.TunnelConfig

/**
 * A tunnel engine brings up a local SOCKS5 proxy on 127.0.0.1:41080 that forwards through
 * the provider. TunnelVpnService then connects the Android TUN to that proxy (hev-socks5-tunnel).
 *
 * Implementations: DnsttSshEngine (SlowDNS + SSH) and V2RayEngine (Xray: VLESS / VMess).
 * Both engines run outside the VPN (the app is excluded in TunnelVpnService), so no
 * VpnService.protect() call is needed.
 */
interface TunnelEngine {
    suspend fun start(cfg: TunnelConfig, log: (String) -> Unit): Boolean
    suspend fun stop(log: (String) -> Unit)
}
