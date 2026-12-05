package com.arbdnet.app.vpn

import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicLong

/** Bytes relayed through the tunnel, used for live speed. */
object TrafficCounter {
    val rx = AtomicLong()
    val tx = AtomicLong()
    fun reset() { rx.set(0); tx.set(0) }

    /**
     * True while the app screen is on top. Background timers sleep when it is false so the phone
     * is not woken every second just to update a screen nobody is looking at.
     */
    val visible = MutableStateFlow(false)
}
