package com.arbdnet.app.data

import android.content.Context

/** Small non-secret app settings (SharedPreferences). Secrets stay in SecureProfileStore. */
class SettingsStore(context: Context) {
    private val p = context.getSharedPreferences("arbdnet_settings", Context.MODE_PRIVATE)

    var autoReconnect: Boolean
        get() = p.getBoolean("auto_reconnect", true)
        set(v) { p.edit().putBoolean("auto_reconnect", v).apply() }

    var notifications: Boolean
        get() = p.getBoolean("notifications", true)
        set(v) { p.edit().putBoolean("notifications", v).apply() }

    /** Hold a partial wake lock while connected so the speed stays up with the screen off. */
    var keepAwake: Boolean
        get() = p.getBoolean("keep_awake", true)
        set(v) { p.edit().putBoolean("keep_awake", v).apply() }

    var connectTimeoutSec: Int
        get() = p.getInt("connect_timeout", 60)
        set(v) { p.edit().putInt("connect_timeout", v).apply() }

    var keepAliveSec: Int
        get() = p.getInt("keep_alive", 15)
        set(v) { p.edit().putInt("keep_alive", v).apply() }

    /** Lifetime bytes used through the VPN (downloaded / uploaded), kept until the user resets. */
    var totalRx: Long
        get() = p.getLong("total_rx", 0L)
        set(v) { p.edit().putLong("total_rx", v).apply() }

    var totalTx: Long
        get() = p.getLong("total_tx", 0L)
        set(v) { p.edit().putLong("total_tx", v).apply() }

    /** Wall-clock time (ms) when counting started / was last reset; 0 = not set yet. */
    var usageSince: Long
        get() = p.getLong("usage_since", 0L)
        set(v) { p.edit().putLong("usage_since", v).apply() }

    fun addUsage(rx: Long, tx: Long) {
        if (usageSince == 0L) usageSince = System.currentTimeMillis()
        p.edit().putLong("total_rx", totalRx + rx).putLong("total_tx", totalTx + tx).apply()
    }

    fun resetUsage() {
        p.edit().putLong("total_rx", 0L).putLong("total_tx", 0L).putLong("usage_since", System.currentTimeMillis()).apply()
    }

    var selectedProfileId: String?
        get() = p.getString("selected_profile", null)
        set(v) { p.edit().putString("selected_profile", v).apply() }
}
