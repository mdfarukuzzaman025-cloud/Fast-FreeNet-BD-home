package com.arbdnet.app.data

/**
 * Provider profile model for ARBDNEt.
 * IMPORTANT: selecting a profile type does not imply protocol compatibility.
 * STANDARD_SLOWDNS needs a provider-specific transport adapter; DNSTT needs
 * the provider's matching public key and tunnel domain.
 */
enum class SlowDnsProtocol {
    DNSTT,
    STANDARD_SLOWDNS
}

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
    val draft: Boolean = false
) {
    fun validate(): List<String> = buildList {
        if (profileName.isBlank()) add("Provider profile name is required")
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
