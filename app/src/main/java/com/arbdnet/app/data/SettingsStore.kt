package com.arbdnet.app.data

import android.content.Context

/** Small non-secret app settings (SharedPreferences). Secrets stay in SecureProfileStore. */
class SettingsStore(context: Context) {
    private val p = context.getSharedPreferences("arbdnet_settings", Context.MODE_PRIVATE)

    init {
        // v1.7.9 one-time tuning from field tests: the query cap made the speed worse (OFF is faster), and new UDP ports
        // on a speed collapse bring the speed back. Applied once, so the person can still change both afterwards.
        if (!p.getBoolean("tune_v179", false)) {
            p.edit().putInt("query_cap", 0).putBoolean("rotate_on_collapse", true).putBoolean("tune_v179", true).apply()
        }
    }

    var smartRecord: Boolean
        get() = p.getBoolean("smart_record", false)
        set(v) { p.edit().putBoolean("smart_record", v).apply() }

    var hideInLogs: Boolean
        get() = p.getBoolean("hide_logs", false)
        set(v) { p.edit().putBoolean("hide_logs", v).apply() }

    var autoReconnect: Boolean
        get() = p.getBoolean("auto_reconnect", true)
        set(v) { p.edit().putBoolean("auto_reconnect", v).apply() }

    var notifications: Boolean
        get() = p.getBoolean("notifications", true)
        set(v) { p.edit().putBoolean("notifications", v).apply() }

    /** Resolvers that recently left SlowDNS tunnels stuck are skipped for this long. */
    private val badResolverMs = 20L * 60 * 1000

    private fun loadBadResolvers(): Map<String, Long> {
        val now = System.currentTimeMillis()
        val out = LinkedHashMap<String, Long>()
        for (part in (p.getString("bad_resolvers", "") ?: "").split(';')) {
            val kv = part.split('=')
            if (kv.size != 2) continue
            val t = kv[1].toLongOrNull() ?: continue
            if (now - t in 0..badResolverMs) out[kv[0]] = t
        }
        return out
    }

    fun badResolvers(): Set<String> = loadBadResolvers().keys

    fun markBadResolver(resolver: String) {
        val m = LinkedHashMap(loadBadResolvers())
        m[resolver] = System.currentTimeMillis()
        p.edit().putString("bad_resolvers", m.entries.joinToString(";") { "${it.key}=${it.value}" }).apply()
    }

    /** Hold a partial wake lock while connected so the speed stays up with the screen off. */
    var keepAwake: Boolean
        get() = p.getBoolean("keep_awake", false)
        set(v) { p.edit().putBoolean("keep_awake", v).apply() }

    /**
     * Resolver relay (default ON): dnstt-client talks to a local UDP relay that spreads its DNS queries over all
     * resolvers of the profile and drops slow or dead ones within seconds. Stock dnstt, works with any server.
     */
    var resolverRelay: Boolean
        get() = p.getBoolean("resolver_relay", true)
        set(v) { p.edit().putBoolean("resolver_relay", v).apply() }

    /**
     * Add the phone's own mobile-network DNS (Robi, Airtel, GP ...) to the resolver list at connect time (default ON).
     * The operator's DNS is close and not shared with the world, so it is usually faster and rate-limits less than 8.8.8.8.
     * Only used with the resolver relay. Needs no change in the profile.
     */
    var useOperatorDns: Boolean
        get() = p.getBoolean("use_operator_dns", true)
        set(v) { p.edit().putBoolean("use_operator_dns", v).apply() }

    /**
     * Auto Server Boost (default ON): use the adaptive resolver relay and monitor active traffic.
     * If download remains below 1 Mbps for four 30-second windows, refresh DNSTT sessions one at a
     * time. This improves path selection/recovery; it cannot increase the remote server's capacity.
     */
    var autoServerBoost: Boolean
        get() = p.getBoolean("auto_refresh", true)
        set(v) { p.edit().putBoolean("auto_refresh", v).apply() }

    /** Backward-compatible alias for older service/settings code. */
    var autoRefresh: Boolean
        get() = autoServerBoost
        set(v) { autoServerBoost = v }

    /** Test (v1.7.5): when the speed collapses, give the resolver relay new UDP source ports. Default ON again since v1.7.9 (field test: it brings the speed back). */
    var rotateOnCollapse: Boolean
        get() = p.getBoolean("rotate_on_collapse", true)
        set(v) { p.edit().putBoolean("rotate_on_collapse", v).apply() }

    /** Test (v1.7.5): give the relay new UDP source ports every 90 s, even when the speed is fine. Default OFF since v1.7.6. */
    var rotateRegular: Boolean
        get() = p.getBoolean("rotate_regular", false)
        set(v) { p.edit().putBoolean("rotate_regular", v).apply() }

    /**
     * Stable speed mode (v1.7.7): most DNS queries per second the resolver relay sends (0 = off). Idea: the speed comes in bursts
     * (3-7 Mbps for 1-2 minutes) followed by 3-5 minutes of ~0.03 Mbps; a cap may keep it below whatever throttles. Only with the relay.
     */
    var queryCap: Int
        get() = p.getInt("query_cap", 0)
        set(v) { p.edit().putInt("query_cap", v).apply() }

    /** DNS transport for SlowDNS (v1.8.0): "udp" (default), "dot" or "doh". See DnsTransport. */
    var dnsTransport: String
        get() = p.getString("dns_transport", "udp") ?: "udp"
        set(v) { p.edit().putString("dns_transport", v).apply() }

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
