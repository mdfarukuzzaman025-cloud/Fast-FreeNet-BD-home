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

    var connectTimeoutSec: Int
        get() = p.getInt("connect_timeout", 60)
        set(v) { p.edit().putInt("connect_timeout", v).apply() }

    var keepAliveSec: Int
        get() = p.getInt("keep_alive", 15)
        set(v) { p.edit().putInt("keep_alive", v).apply() }

    var selectedProfileId: String?
        get() = p.getString("selected_profile", null)
        set(v) { p.edit().putString("selected_profile", v).apply() }
}
