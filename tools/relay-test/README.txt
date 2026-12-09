PC-only resolver logic test (no Android SDK required)

From the project root, with JDK 17+:

  mkdir -p /tmp/relay-out
  javac -d /tmp/relay-out app/src/main/java/com/arbdnet/app/vpn/UdpRelay.java tools/relay-test/com/arbdnet/app/vpn/RelayLogicTest.java
  java -cp /tmp/relay-out com.arbdnet.app.vpn.RelayLogicTest

Expected result: 5/5 checks passed.
The test verifies latency-based selection weighting and resolver pause/recovery.
It does not measure real Airtel throughput or the third-party server's capacity.
