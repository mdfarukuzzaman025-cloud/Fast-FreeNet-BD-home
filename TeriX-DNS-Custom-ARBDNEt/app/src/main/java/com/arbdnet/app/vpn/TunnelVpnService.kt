package com.arbdnet.app.vpn

import android.net.VpnService
import android.content.Intent
import android.os.IBinder

/**
 * Android VPN service declaration only; it is not a live tunnel.
 * Do not establish a TUN interface until a real packet-forwarding engine is installed.
 */
class TunnelVpnService : VpnService() {
    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)
}
