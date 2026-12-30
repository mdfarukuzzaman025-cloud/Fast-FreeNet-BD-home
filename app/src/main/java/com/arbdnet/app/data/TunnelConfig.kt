package com.arbdnet.app.data

/**
 * Profile model for ARBDNEt.
 * IMPORTANT: selecting a profile type does not imply protocol compatibility.
 * STANDARD_SLOWDNS needs a provider-specific transport adapter; DNSTT needs
 * the provider's matching public key and tunnel domain.
 */
enum class SlowDnsProtocol {
    DNSTT,
    STANDARD_SLOWDNS
}

/** Which engine runs this profile. */
enum class ProfileKind { SLOWDNS_SSH, V2RAY }

/**
 * DNS record type used to carry downstream (server -> client) tunnel data.
 * AUTOMATIC keeps the original dnstt wire format (TXT only, -dnstt-compat) so every
 * existing profile and every stock dnstt-server keeps working with no changes.
 * Any other value switches the client to native VayDNS mode (no -dnstt-compat) and
 * REQUIRES the server to run vaydns-server with a matching -record-type: a stock
 * dnstt-server only understands TXT and will not answer these.
 */
enum class DnsRecordType {
    AUTOMATIC, TXT, NULL, CNAME, A, AAAA, MX, NS, SRV, CAA;

    /** Flag value vaydns-client/-server expect; AUTOMATIC has no explicit flag (compat mode forces txt). */
    fun flagValue(): String = name.lowercase()

    /** True for the profiles that need a real VayDNS server (not just stock dnstt-server). */
    fun needsVayDnsServer(): Boolean = this != AUTOMATIC && this != TXT

    fun label(): String = when (this) {
        AUTOMATIC -> "Automatic (TXT, works with any dnstt-server)"
        TXT -> "TXT (explicit)"
        NULL -> "NULL"
        CNAME -> "CNAME"
        A -> "A"
        AAAA -> "AAAA"
        MX -> "MX"
        NS -> "NS"
        SRV -> "SRV"
        CAA -> "CAA"
    }
}

enum class V2Protocol { VLESS, VMESS }

enum class V2Network { TCP, WS }

inline fun <reified T : Enum<T>> enumOr(name: String?, default: T): T =
    try { enumValueOf<T>(name ?: "") } catch (_: Exception) { default }

private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

data class TunnelConfig(
    val id: String = java.util.UUID.randomUUID().toString(),
    val profileName: String = "New Provider",
    val protocol: SlowDnsProtocol = SlowDnsProtocol.DNSTT,
    val dnsResolver: String = "8.8.8.8",
    val nameserver: String = "",
    // Keep the provider-supplied key with the profile. Some providers use a
    // different SlowDNS wire protocol; storing a key does not imply DNSTT.
    val dnsPublicKey: String = "",
    // DNSTT-only zone. It must come from the provider and is not guessed.
    val tunnelDomain: String = "",
    // SSH fields shared by both profile types.
    val sshHost: String = "",
    val sshPort: Int = 22,
    val sshUsername: String = "",
    val sshPassword: String = "",
    // Incomplete profile saved as a draft; it cannot be connected until completed.
    val draft: Boolean = false,
    // ---- V2Ray (Xray) profiles; ignored when kind == SLOWDNS_SSH ----
    val kind: ProfileKind = ProfileKind.SLOWDNS_SSH,
    val v2Protocol: V2Protocol = V2Protocol.VLESS,
    val v2Network: V2Network = V2Network.TCP,
    val v2Host: String = "",
    val v2Port: Int = 443,
    val v2Uuid: String = "",
    val v2Tls: Boolean = true,
    val v2Sni: String = "",
    val v2WsPath: String = "/",
    val v2BypassLan: Boolean = true,
    /** Optional IPv4 DNS server used by the VPN. Blank = fast built-in fake DNS. V2Ray only. */
    val vpnDns: String = "",
    /** V2Ray carried through a SlowDNS (DNSTT) tunnel: uses nameserver / dnsPublicKey / tunnelDomain / dnsResolver. */
    val v2ViaDns: Boolean = false,
    /** Free-text note shown on the server card. */
    val note: String = "",
    /** Xray Mux: several connections share one stream (fewer handshakes over a slow DNS tunnel). */
    val v2Mux: Boolean = false,
    /** Extra DNS resolvers for SlowDNS + V2Ray (one per line, or comma separated). The main resolver is always used too. */
    val dnsResolvers: String = "",
    /** How many parallel DNSTT tunnels to run (1..16, default 2). SlowDNS + V2Ray only. */
    val dnsTunnels: Int = 2,
    /**
     * DNS record type for the tunnel's downstream data. AUTOMATIC (default) = stock dnstt-compatible
     * TXT; anything else needs a vaydns-server on the provider's side set to the same -record-type.
     */
    val dnsRecordType: DnsRecordType = DnsRecordType.AUTOMATIC,
    val v2HostHeader: String = "",
    val v2Flow: String = "",
    val payload: String = "",
    val blockAds: Boolean = false,
    val locked: Boolean = false,
    val expiresAt: Long = 0L,
    val deviceId: String = ""
) {
    fun putExtras(o: org.json.JSONObject) {
        o.put("hostHeader", v2HostHeader).put("flow", v2Flow).put("payload", payload).put("blockAds", blockAds)
            .put("locked", locked).put("expires", expiresAt).put("device", deviceId)
    }
    fun withExtras(o: org.json.JSONObject) = copy(
        v2HostHeader = o.optString("hostHeader"), v2Flow = o.optString("flow"), payload = o.optString("payload"),
        blockAds = o.optBoolean("blockAds"), locked = o.optBoolean("locked"),
        expiresAt = o.optLong("expires"), deviceId = o.optString("device"))
    /** Why this config may not connect on this phone, or null. */
    fun blocked(phone: String): String? = when {
        expiresAt > 0 && System.currentTimeMillis() > expiresAt -> "This config has expired"
        deviceId.isNotBlank() && !deviceId.equals(phone, true) -> "This config is locked to another device"
        else -> null
    }
    /** Main resolver plus the extra ones, de-duplicated, each as host:port (default port 53). */
    fun resolverList(): List<String> =
        (listOf(dnsResolver) + dnsResolvers.split('\n', ',', ';', ' ', '\t'))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { if (it.contains(":")) it else "$it:53" }
            .distinct()

    fun typeLabel(): String = when (kind) {
        ProfileKind.V2RAY ->
            (if (v2ViaDns) "SlowDNS + ${v2Protocol.name}" else "Direct V2Ray • ${v2Protocol.name}") +
                " • ${v2Network.name}" + if (v2Tls) " • TLS" else ""
        ProfileKind.SLOWDNS_SSH ->
            (if (protocol == SlowDnsProtocol.DNSTT) "SSH + SlowDNS (DNSTT)" else "SSH + SlowDNS (Standard)") +
                if (dnsRecordType.needsVayDnsServer()) " • ${dnsRecordType.name} (needs vaydns-server)" else ""
    }

    fun validate(): List<String> = buildList {
        if (profileName.isBlank()) add("Provider profile name is required")
        if (kind == ProfileKind.V2RAY) {
            if (v2ViaDns) {
                if (dnsResolver.isBlank()) add("DNS resolver is required")
                if (dnsTunnels !in 1..16) add("Tunnels must be between 1 and 16")
                if (nameserver.isBlank()) add("SlowDNS NS domain is required")
                if (!HEX64.matches(dnsPublicKey.filter { !it.isWhitespace() })) add("SlowDNS public key must be 64 hex characters")
                // The SNI comes from the SNI field, else from Server Host (when it is a name, not an IP).
                if (v2Tls && v2Sni.isBlank() && (v2Host.isBlank() || IPV4.matches(v2Host.trim()))) {
                    add("SNI / Host (or a Server Host name) is required when TLS is on")
                }
            } else {
                if (v2Host.isBlank()) add("Server host is required")
                if (v2Port !in 1..65535) add("Port must be between 1 and 65535")
            }
            if (v2Uuid.isBlank()) add("UUID / ID is required")
            if (v2Network == V2Network.WS && !v2WsPath.startsWith("/")) add("WebSocket path must start with /")
            if (vpnDns.isNotBlank() && !IPV4.matches(vpnDns.trim())) add("VPN DNS must be an IPv4 address, or leave it blank")
            return@buildList
        }
        if (dnsResolver.isBlank()) add("DNS resolver is required")
        if (nameserver.isBlank()) add("SlowDNS nameserver is required")
        if (sshHost.isBlank()) add("SSH host is required")
        if (sshPort !in 1..65535) add("SSH port must be between 1 and 65535")
        if (sshUsername.isBlank()) add("SSH username is required")
        if (sshPassword.isBlank()) add("SSH password is required")
        if (protocol == SlowDnsProtocol.DNSTT) {
            if (dnsPublicKey.isBlank()) add("DNSTT public key is required for DNSTT profiles")
            if (tunnelDomain.isBlank()) add("DNSTT tunnel domain is required for DNSTT profiles")
        }
    }
}


/** Non-secret template based on the user's HTTP Custom Standard / SlowDNS profile.
 * Credentials remain blank and are entered locally by the user.
 */
fun vpnJantitIndia10Template() = TunnelConfig(
    profileName = "VPNJantit India 10",
    protocol = SlowDnsProtocol.DNSTT,
    dnsResolver = "8.8.8.8",
    nameserver = "ns-in10.vpnjantit.com",
    dnsPublicKey = "9b7a609062c7739f67093921ae426b64652224fae94019d60df3a25a1025e775",
    tunnelDomain = "ns-in10.vpnjantit.com",
    sshHost = "in10.vpnjantit.com",
    sshPort = 22,
    sshUsername = "",
    sshPassword = ""
)
