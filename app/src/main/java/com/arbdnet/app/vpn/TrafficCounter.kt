package com.arbdnet.app.vpn

import com.arbdnet.app.data.SettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicLong

/** Bytes relayed through the tunnel, used for live speed and for the saved data-usage total. */
object TrafficCounter {
    val rx = AtomicLong()
    val tx = AtomicLong()

    // Part of this session already added to the saved lifetime total.
    private var savedRx = 0L
    private var savedTx = 0L

    @Synchronized
    fun reset() { rx.set(0); tx.set(0); savedRx = 0; savedTx = 0 }

    /** Adds the bytes counted since the last call to the saved total. Cheap when nothing changed. */
    @Synchronized
    fun commit(store: SettingsStore) {
        val r = rx.get()
        val t = tx.get()
        val dr = r - savedRx
        val dt = t - savedTx
        if (dr <= 0 && dt <= 0) return
        store.addUsage(dr.coerceAtLeast(0), dt.coerceAtLeast(0))
        savedRx = r
        savedTx = t
    }

    /**
     * True while the app screen is on top. Background timers sleep when it is false so the phone
     * is not woken every second just to update a screen nobody is looking at.
     */
    val visible = MutableStateFlow(false)

    /** Bytes of this session not yet in the saved total (for showing an up-to-date total). */
    @Synchronized
    fun unsaved(): Pair<Long, Long> = Pair(rx.get() - savedRx, tx.get() - savedTx)
}
