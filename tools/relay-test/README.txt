Tests the relay logic (UdpRelay.java) on a PC with fake resolvers: fast, slow, dead, 50% loss, full outage, recovery, port reuse.
Needs Java 17+ with the compiler (a JDK). From the project root:

  mkdir -p /tmp/relay-out
  javac -d /tmp/relay-out app/src/main/java/com/arbdnet/app/vpn/UdpRelay.java tools/relay-test/com/arbdnet/app/vpn/RelayTest.java
  java -cp /tmp/relay-out com.arbdnet.app.vpn.RelayTest

Takes about 45 seconds. Expected last line: "12/12 checks passed". Uses local ports 45001-45004 and 45100.
