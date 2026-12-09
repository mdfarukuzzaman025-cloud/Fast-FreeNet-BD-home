# ARBDNEt VPN v1.7.7 - Android Studio project

Android VPN client with two engines, chosen by the selected server's type:

| Type | Engine | Path |
|---|---|---|
| SSH + SlowDNS (DNSTT) | `libdnstt.so` + JSch | DNSTT -> local port -> SSH -> local SOCKS5 -> TUN |
| V2Ray (VLESS / VMess; TCP or WS; TLS on/off) | `libxray.so` (Xray-core) | Xray local SOCKS5 (UDP enabled) -> TUN |

Both feed `hev-socks5-tunnel` through `127.0.0.1:41080`, which reads the Android TUN.

## Features
- Home: green START / blue loading ring / red STOP, live speed, timer
- Servers: create, edit, delete, drafts, import/export `.arbdnet`; SSH + SlowDNS and V2Ray are labeled separately
- Encrypted profile storage (Android Keystore AES-GCM)
- Logs with copy/clear, crash diagnostics
- Settings: auto reconnect, timeout, keep alive, notifications, resolver relay
- Resolver relay (default ON): stock dnstt talks to a local UDP relay that spreads its queries over all resolvers (SSH and V2Ray), adapting shares from answer rate and latency; see `UdpRelay.java`
- Auto Server Boost (default ON, SlowDNS + V2Ray): observes active traffic in 30-second windows; after four consecutive windows below 1 Mbps it refreshes DNSTT sessions one at a time while leaving the VPN/TUN connected. A three-minute cooldown and active-traffic guard avoid idle or repeated refreshes. It improves selection/recovery, not upstream server capacity.
  Test of the relay logic without a phone: `tools/relay-test/README.txt`

## Build
Use the GitHub Actions workflow (`.github/workflows/build.yml`). It builds dnstt, Xray-core (pinned tag) and
hev-socks5-tunnel from source, validates the V2Ray config schema with `xray run -test`, then builds the debug APK.
Local Android Studio builds need `app/src/main/jniLibs/<abi>/libdnstt.so` and `libxray.so` plus the hev sources
in `app/src/main/cpp/hev-socks5-tunnel` to be present first.

See `BUILD_STATUS.txt` for per-version notes and what is still untested.
