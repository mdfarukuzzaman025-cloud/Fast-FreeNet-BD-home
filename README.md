# ARBDNEt VPN v1.7.14 - Android Studio project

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
- Auto Server Boost (default ON): watches the real traffic counters (no test download, no extra data). When apps send but almost nothing comes back for ~8 s (down < 0.15 Mbps, up >= 0.15 Mbps), the resolver relay gets new UDP source ports, first try at once, then at most every 45 s; the log says when the speed is back. 10 minutes without recovery (V2Ray, Auto reconnect on) trigger one full reconnect, at most every 30 minutes. Field-tested: new UDP ports bring the speed back; restarting DNSTT sessions and capping the query rate did not help. It recovers from a slow spell; it cannot exceed server or carrier capacity.
  Test of the relay logic without a phone: `tools/relay-test/README.txt`

## DNS record type (v1.9.0)
`libdnstt.so` is now built from [VayDNS](https://github.com/net2share/vaydns) (a fork of dnstt by David
Fifield) instead of stock dnstt. By default the app runs it with `-dnstt-compat`, which restores the
original dnstt wire format (TXT records only) — **every existing profile and every stock `dnstt-server`
keeps working with no changes needed.**

A DNSTT profile's editor now has a "DNS record type" picker (AUTOMATIC, TXT, NULL, CNAME, A, AAAA, MX, NS,
SRV, CAA). Choosing anything other than AUTOMATIC/TXT drops `-dnstt-compat` and adds `-record-type <type>`
instead: this is VayDNS's **native** mode, and it is only useful if the provider's server is also running
`vaydns-server` with the matching `-record-type` (see the VayDNS README's "Record types" section). A stock
`dnstt-server` only understands TXT and will silently not answer any other type — the app warns about this
in the editor, it does not hide it.

Not yet field-tested: whether VayDNS's log line that marks a ready session (used to know when to start SSH
login) matches what `DnsttSshEngine.kt` looks for (`"begin session"`, taken from stock dnstt's log wording).
If VayDNS logs something different, the 4-second wait in `start()` will just time out and SSH will start on
schedule anyway (the existing fallback), but the "ready" fast-path may never fire. Check the Logs screen
after an update to confirm.

## Build
Use the GitHub Actions workflow (`.github/workflows/build.yml`). It builds dnstt, Xray-core (pinned tag) and
hev-socks5-tunnel from source, validates the V2Ray config schema with `xray run -test`, then builds the debug APK.
Local Android Studio builds need `app/src/main/jniLibs/<abi>/libdnstt.so` and `libxray.so` plus the hev sources
in `app/src/main/cpp/hev-socks5-tunnel` to be present first.

See `BUILD_STATUS.txt` for per-version notes and what is still untested.

- v1.7.12: the "Speed last" log line now ends with "per tunnel t0=<queries/s>q/<answer kbit/s>kb ..." (resolver relay on), to see which DNSTT tunnel carries the traffic and whether one is stuck while the others work.

- v1.7.13: CI builds dnstt with pollLimit 32 (was 16). Set DNSTT_POLL_LIMIT back to "16" in .github/workflows/build.yml for stock.

- v1.7.14: relay picks faster resolvers more often (weight ~ 1/delay instead of ~flat), stuck-tunnel detector fixed (it had upload/download swapped), SSH relay buffers 16 KB. See BUILD_STATUS.txt.
