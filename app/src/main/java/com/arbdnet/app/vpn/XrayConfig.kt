package com.arbdnet.app.vpn

import com.arbdnet.app.data.TunnelConfig
import com.arbdnet.app.data.V2Network
import com.arbdnet.app.data.V2Protocol
import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds the Xray JSON config for a V2Ray profile.
 * Inbound: local SOCKS5 (with UDP) on 127.0.0.1. Outbound: VLESS or VMess over TCP or WebSocket, TLS optional.
 *
 * KEEP IN SYNC with the sample configs in .github/workflows/build.yml (CI runs `xray run -test`
 * on them so a schema change in a new Xray release is caught before it reaches a phone).
 */
object XrayConfig {
    private val LAN = listOf("127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16")
    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    fun isIpLiteral(h: String) = h.contains(':') || IPV4.matches(h)

    /**
     * [address]/[port] is where Xray connects: the already-resolved server (resolved before the VPN
     * is up), or 127.0.0.1 and the local DNSTT port when the profile runs over SlowDNS.
     */
    /**
     * [probeBase] > 0: add one extra local SOCKS inbound per proxy outbound (127.0.0.1:probeBase+k) that is routed
     * only to outbound k, so the app can test every SlowDNS tunnel on its own.
     */
    fun build(
        cfg: TunnelConfig, address: String, port: Int, socksPort: Int,
        extraPorts: List<Int> = emptyList(), probeBase: Int = 0
    ): String {
        val host = cfg.v2Host.trim()
        // SNI and WebSocket Host header: user value, else the server hostname (not for bare IPs).
        val sni = cfg.v2Sni.trim().ifBlank { if (isIpLiteral(host)) "" else host }
        val ws = cfg.v2Network == V2Network.WS

        // One outbound per local port. With several SlowDNS tunnels each tunnel gets its own outbound.
        fun makeProxy(tag: String, p: Int): JSONObject {
            val user = JSONObject().put("id", cfg.v2Uuid.trim()).put("level", 0)
            if (cfg.v2Protocol == V2Protocol.VLESS) {
                user.put("encryption", "none")
                if (cfg.v2Flow.isNotEmpty()) user.put("flow", cfg.v2Flow)
            } else {
                user.put("alterId", 0).put("security", "auto")
            }
            val server = JSONObject().put("address", address).put("port", p).put("users", JSONArray().put(user))
            val settings = JSONObject().put("vnext", JSONArray().put(server))

            val stream = JSONObject().put("network", if (ws) "ws" else "tcp")
            // Send small packets at once (lower latency over the tunnel) and keep idle connections alive.
            stream.put(
                "sockopt",
                JSONObject().put("tcpNoDelay", true).put("tcpKeepAliveIdle", 30).put("tcpKeepAliveInterval", 15)
            )
            if (cfg.v2Tls) {
                stream.put("security", "tls")
                val tls = JSONObject().put("fingerprint", "chrome")
                if (sni.isNotEmpty()) tls.put("serverName", sni)
                if (ws) tls.put("alpn", JSONArray().put("http/1.1"))
                stream.put("tlsSettings", tls)
            } else {
                stream.put("security", "none")
            }
            if (ws) {
                val wsSettings = JSONObject().put("path", cfg.v2WsPath.ifBlank { "/" })
                if (sni.isNotEmpty()) wsSettings.put("headers", JSONObject().put("Host", sni))
                if (cfg.v2HostHeader.isNotBlank()) wsSettings.put("headers", JSONObject().put("Host", cfg.v2HostHeader))
                stream.put("wsSettings", wsSettings)
            }

            val proxy = JSONObject()
                .put("tag", tag)
                .put("protocol", if (cfg.v2Protocol == V2Protocol.VLESS) "vless" else "vmess")
                .put("settings", settings)
                .put("streamSettings", stream)
            if (cfg.v2Mux && cfg.v2Flow.isEmpty()) proxy.put("mux", JSONObject().put("enabled", true).put("concurrency", 8))
            return proxy
        }

        val multi = extraPorts.isNotEmpty()
        val proxies = JSONArray()
        if (multi) {
            (listOf(port) + extraPorts).forEachIndexed { i, p -> proxies.put(makeProxy("proxy-$i", p)) }
        } else {
            proxies.put(makeProxy("proxy", port))
        }
        val direct = JSONObject().put("tag", "direct").put("protocol", "freedom").put("settings", JSONObject())
        val block = JSONObject().put("tag", "block").put("protocol", "blackhole").put("settings", JSONObject())

        val inbound = JSONObject()
            .put("tag", "socks-in")
            .put("listen", "127.0.0.1")
            .put("port", socksPort)
            .put("protocol", "socks")
            .put("settings", JSONObject().put("auth", "noauth").put("udp", true).put("ip", "127.0.0.1"))

        val inbounds = JSONArray().put(inbound)
        val rules = JSONArray()
        if (probeBase > 0) {
            for (k in 0 until proxies.length()) {
                val tag = if (multi) "proxy-$k" else "proxy"
                inbounds.put(
                    JSONObject().put("tag", "probe-$k").put("listen", "127.0.0.1").put("port", probeBase + k)
                        .put("protocol", "socks")
                        .put("settings", JSONObject().put("auth", "noauth").put("udp", false).put("ip", "127.0.0.1"))
                )
                rules.put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put("probe-$k")).put("outboundTag", tag))
            }
        }
        // Block QUIC (UDP 443): over a slow DNS tunnel it only stalls; apps then fall back to TCP at once.
        rules.put(
            JSONObject().put("type", "field").put("network", "udp").put("port", "443").put("outboundTag", "block")
        )
        if (cfg.blockAds) {
            val ads = listOf("doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
                "applovin.com", "unityads.unity3d.com", "adcolony.com", "vungle.com", "inmobi.com", "startappservice.com")
            rules.put(JSONObject().put("type", "field").put("domain", JSONArray(ads.map { "domain:$it" })).put("outboundTag", "block"))
        }
        if (cfg.v2BypassLan) {
            rules.put(
                JSONObject().put("type", "field").put("ip", JSONArray(LAN)).put("outboundTag", "direct")
            )
        }
        // Several SlowDNS tunnels: every new connection goes to the next tunnel in turn.
        if (multi) {
            rules.put(JSONObject().put("type", "field").put("network", "tcp,udp").put("balancerTag", "dns-bal"))
        }

        val outbounds = JSONArray()
        for (i in 0 until proxies.length()) outbounds.put(proxies.getJSONObject(i))
        outbounds.put(direct).put(block)

        val routing = JSONObject().put("domainStrategy", "AsIs").put("rules", rules)
        if (multi) {
            routing.put(
                "balancers",
                JSONArray().put(
                    JSONObject().put("tag", "dns-bal").put("selector", JSONArray().put("proxy-"))
                        .put("strategy", JSONObject().put("type", "roundRobin"))
                )
            )
        }

        val root = JSONObject()
            .put("log", JSONObject().put("loglevel", "warning").put("access", "none"))
            .put("inbounds", inbounds)
            .put("outbounds", outbounds)
            .put("routing", routing)
            .put("policy", JSONObject().put("levels", JSONObject().put("0", JSONObject().put("handshake", if (cfg.v2ViaDns) 30 else 8).put("connIdle", 300).put("bufferSize", 128))))
        return root.toString()
    }
}
