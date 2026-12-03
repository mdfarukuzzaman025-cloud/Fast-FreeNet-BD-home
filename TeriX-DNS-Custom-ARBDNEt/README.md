# ARBDNEt v1.3.6 — Android Studio project

This is a source project for the ARBDNEt server/profile manager. It is **not yet a working VPN client** and the Connect control intentionally reports that the tunnel engine is unavailable rather than pretending to connect.

## Included

- ARBDNEt Compose UI with Home, Servers and Logs pages
- Add / edit / delete / select provider profiles
- DNSTT and Standard SlowDNS profile labels kept separate
- VPNJantit India 10 profile prefilled from the settings supplied in chat:
  - DNS resolver: `8.8.8.8`
  - Nameserver: `ns-in10.vpnjantit.com`
  - SlowDNS public key: stored in the local profile template
  - SSH host: `in10.vpnjantit.com`
  - SSH port: `22`
  - SSH username and password: intentionally blank; enter on the device
- AES-GCM encrypted local profile storage using Android Keystore
- SSH password masking in the editor
- Logs with Copy Log and Clear controls
- No Payload, SNI, Proxy, TLS or unrelated tunnel options

## Important: why it cannot connect yet

The source does not contain a DNS tunnel transport, an SSH client chained over that transport, or a TUN-to-SOCKS/IP packet forwarder. Those three pieces must work together before this can provide system-wide VPN traffic.

The settings visible in the user's HTTP Custom profile say `Standard / SlowDNS`. A public key and Nameserver alone do not prove that the provider uses the DNSTT wire protocol. DNSTT itself requires the matching tunnel zone/domain and key; the zone has deliberately not been guessed from `ns-in10.vpnjantit.com`. A Standard SlowDNS implementation must match the actual provider protocol.

The older `.hc` file in the conversation is opaque/binary in this environment, so its internal encoding was not decoded. The profile values above come from the earlier configuration screenshots/details already shared, not from a successful HC-file parser.

## Build in Android Studio

1. Open the `ARBDNEt` project folder in Android Studio.
2. Allow Gradle sync (Android Gradle Plugin `8.7.3`, Kotlin `2.0.21`).
3. Use JDK 17 or newer and install Android SDK Platform 35.
4. Select **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
5. Android Studio will show the generated APK location when the build succeeds.

This execution environment does not have Android SDK / Gradle installed, so no APK is included in this archive. The project has been checked for source/manifest consistency and ZIP integrity, but it has not been compiled or device-tested here.

## Next engineering requirement

Before a real APK can be called complete, integrate and test:

`provider SlowDNS transport → local TCP stream → SSH client → local SOCKS5 → TUN packet forwarder → Android VpnService`

The transport must match the provider's documented protocol. Do not mark the UI Connected until packets are actually passing through the VPN. Keep the DNS/SSH transport sockets outside the VPN route using `VpnService.protect()` to prevent routing loops.
