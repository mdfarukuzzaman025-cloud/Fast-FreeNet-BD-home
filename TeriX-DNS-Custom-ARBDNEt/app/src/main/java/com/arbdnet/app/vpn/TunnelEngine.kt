package com.arbdnet.app.vpn

import com.arbdnet.app.data.TunnelConfig

/**
 * Integration contract for the real tunnel stack:
 * DNSTT client -> local TCP forwarding -> SSH client -> SOCKS/TUN packet forwarder.
 *
 * A production implementation must use audited, compatible native/client libraries,
 * protect the tunnel's underlying sockets with VpnService.protect(), forward packets
 * from the TUN file descriptor, handle DNS, reconnects and clean shutdown.
 */
interface TunnelEngine {
    suspend fun start(config: TunnelConfig, protectSocket: (Int) -> Boolean)
    suspend fun stop()
    fun isRunning(): Boolean
}

class MissingTunnelEngine : TunnelEngine {
    override suspend fun start(config: TunnelConfig, protectSocket: (Int) -> Boolean) {
        val problems = config.validate()
        if (problems.isNotEmpty()) throw IllegalArgumentException(problems.joinToString("\n"))
        throw UnsupportedOperationException(
            "Tunnel engine is not integrated. Add a DNSTT client and SSH/TUN forwarding implementation first."
        )
    }
    override suspend fun stop() = Unit
    override fun isRunning(): Boolean = false
}
