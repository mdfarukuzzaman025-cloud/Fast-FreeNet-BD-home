package com.arbdnet.app.vpn

/**
 * How dnstt-client reaches the resolver (v1.8.0): plain UDP/53 (default, as before), DNS-over-TLS (853) or
 * DNS-over-HTTPS. DoT/DoH are TCP-based, so they are not hit by per-flow UDP throttling or random UDP loss.
 * With DoT/DoH there is no resolver relay (it is UDP only): every tunnel keeps one connection to one public resolver.
 */
object DnsTransport {
    const val UDP = "udp"
    const val DOT = "dot"
    const val DOH = "doh"

    private val DOT_ENDPOINTS = listOf("8.8.8.8:853", "8.8.4.4:853", "1.1.1.1:853", "1.0.0.1:853")
    // IP addresses, not host names: the dnstt binary has no working system resolver on Android (it asks [::1]:53 and
    // gets "connection refused", seen in the v1.8.0 field log). The certificates of Google and Cloudflare contain these IPs.
    private val DOH_ENDPOINTS = listOf(
        "https://8.8.8.8/dns-query", "https://1.1.1.1/dns-query", "https://8.8.4.4/dns-query", "https://1.0.0.1/dns-query"
    )

    /** Fixed public endpoints for DoT/DoH; empty for UDP (the profile's resolver list is used). */
    fun endpoints(t: String): List<String> = when (t) {
        DOT -> DOT_ENDPOINTS
        DOH -> DOH_ENDPOINTS
        else -> emptyList()
    }

    /** Endpoint list when the profile's own DNS is https://, tls:// or dot://, else null. */
    fun custom(r: String): List<String>? {
        val t = r.trim()
        if (t.startsWith("https://")) return listOf(t.replace("//dns.google/", "//8.8.8.8/").replace("//cloudflare-dns.com/", "//1.1.1.1/"))
        if (!t.startsWith("tls://") && !t.startsWith("dot://")) return null
        val h = t.substringAfter("://").trimEnd('/').replace("dns.google", "8.8.8.8")
        return listOf(if (h.contains(":")) h else "$h:853")
    }

    /** dnstt-client flag + address for one resolver string. */
    fun args(resolver: String): List<String> = when {
        resolver.startsWith("https://") -> listOf("-doh", resolver)
        resolver.endsWith(":853") -> listOf("-dot", resolver)
        else -> listOf("-udp", resolver)
    }

    fun label(t: String): String = when (t) {
        DOT -> "DoT (TLS, port 853)"
        DOH -> "DoH (HTTPS)"
        else -> "UDP (port 53)"
    }

    fun next(t: String): String = when (t) { UDP -> DOT; DOT -> DOH; else -> UDP }
}
