package com.arbdnet.app

import android.net.Uri
import android.util.Base64
import com.arbdnet.app.data.*
import org.json.JSONObject

/** vless:// and vmess:// links -> Direct V2Ray profile. Unsupported transports return null. */
fun parseLink(text: String): TunnelConfig? = try {
    val t = text.trim()
    val c = if (t.startsWith("vmess://")) {
        val o = JSONObject(String(Base64.decode(t.removePrefix("vmess://"), Base64.DEFAULT)))
        val net = o.optString("net", "tcp")
        require(net == "tcp" || net == "ws")
        TunnelConfig(profileName = o.optString("ps").ifBlank { "VMess" }, kind = ProfileKind.V2RAY,
            v2Protocol = V2Protocol.VMESS, v2Network = if (net == "ws") V2Network.WS else V2Network.TCP,
            v2Host = o.getString("add"), v2Port = o.getString("port").toInt(), v2Uuid = o.getString("id"),
            v2Tls = o.optString("tls") == "tls", v2Sni = o.optString("sni").ifBlank { o.optString("host") },
            v2WsPath = o.optString("path").ifBlank { "/" })
    } else {
        val u = Uri.parse(t)
        fun q(k: String) = u.getQueryParameter(k).orEmpty()
        val net = q("type").ifBlank { "tcp" }
        require(u.scheme == "vless" && (net == "tcp" || net == "ws"))
        require(q("flow") in listOf("", "xtls-rprx-vision") && q("security") in listOf("", "none", "tls"))
        TunnelConfig(profileName = u.fragment ?: "VLESS", kind = ProfileKind.V2RAY,
            v2Network = if (net == "ws") V2Network.WS else V2Network.TCP,
            v2Host = u.host!!, v2Port = u.port, v2Uuid = u.userInfo!!, v2Tls = q("security") == "tls",
            v2Sni = q("sni").ifBlank { q("host") }, v2HostHeader = q("host"), v2Flow = q("flow"), v2WsPath = q("path").ifBlank { "/" })
    }
    c.copy(draft = c.validate().isNotEmpty())
} catch (_: Exception) { null }
