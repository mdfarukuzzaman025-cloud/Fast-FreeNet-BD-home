Tests the relay logic (UdpRelay.java) on a PC with fake resolvers: fast, slow, dead, 50% loss, full outage, recovery, port reuse.
Needs Java 17+ with the compiler (a JDK). From the project root:

  mkdir -p /tmp/relay-out
  javac -d /tmp/relay-out app/src/main/java/com/arbdnet/app/vpn/UdpRelay.java tools/relay-test/com/arbdnet/app/vpn/RelayTest.java
  java -cp /tmp/relay-out com.arbdnet.app.vpn.RelayTest

Takes about 45 seconds. Expected last line: "12/12 checks passed". Uses local ports 45001-45004 and 45100.

sim_weights.py (v1.7.14): closed-loop model of one DNSTT tunnel (python3 sim_weights.py). Compares resolver weight functions:
current vs 1/delay^k, with and without a per-resolver rate limit. It is what the v1.7.14 weight change is based on.
Compile note: no javac binary needed on a JRE with jdk.compiler: java -m jdk.compiler/com.sun.tools.javac.Main -d /tmp/relay-out <files>
