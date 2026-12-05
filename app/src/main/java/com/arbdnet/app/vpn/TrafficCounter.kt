package com.arbdnet.app.vpn

import java.util.concurrent.atomic.AtomicLong

/** Bytes relayed through the SSH tunnel (counted in the SOCKS relay), used for live speed. */
object TrafficCounter {
    val rx = AtomicLong()
    val tx = AtomicLong()
    fun reset() { rx.set(0); tx.set(0) }
}
