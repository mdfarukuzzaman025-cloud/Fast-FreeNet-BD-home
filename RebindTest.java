package com.arbdnet.app.vpn;
import java.net.*; import java.util.*;
public class RebindTest {
    public static void main(String[] a) throws Exception {
        DatagramSocket fake = new DatagramSocket(new InetSocketAddress("127.0.0.1", 45301));
        Set<Integer> srcPorts = Collections.synchronizedSet(new HashSet<>());
        Thread t = new Thread(() -> { byte[] b = new byte[512]; while (true) { try {
            DatagramPacket p = new DatagramPacket(b, b.length); fake.receive(p);
            srcPorts.add(p.getPort()); b[2] |= (byte)0x80; fake.send(new DatagramPacket(b, p.getLength(), p.getSocketAddress()));
        } catch (Exception e) { return; } } }); t.setDaemon(true); t.start();
        List<UdpRelay.Resolver> rs = UdpRelay.parse(Arrays.asList("127.0.0.1:45301", "127.0.0.1:45301"));
        UdpRelay r = new UdpRelay(45300, rs, s -> System.out.println("log: " + s)); r.start();
        DatagramSocket c = new DatagramSocket(); c.setSoTimeout(1500);
        int ok1 = send(c, 20); Set<Integer> before = new HashSet<>(srcPorts);
        int n = UdpRelay.rotateAll(); srcPorts.clear();
        int ok2 = send(c, 20); Set<Integer> after = new HashSet<>(srcPorts);
        Set<Integer> overlap = new HashSet<>(before); overlap.retainAll(after);
        System.out.println("rotated=" + n + " answers before=" + ok1 + "/20 after=" + ok2 + "/20 portsBefore=" + before + " portsAfter=" + after);
        System.out.println(ok1 == 20 && ok2 == 20 && n == 1 && overlap.isEmpty() ? "REBIND OK" : "REBIND FAILED");
        r.close(); System.exit(0);
    }
    static int send(DatagramSocket c, int n) throws Exception { int ok = 0; byte[] q = new byte[40];
        for (int i = 0; i < n; i++) { q[0] = (byte)(i + 1); q[1] = (byte)7;
            c.send(new DatagramPacket(q, q.length, InetAddress.getByName("127.0.0.1"), 45300));
            try { c.receive(new DatagramPacket(new byte[512], 512)); ok++; } catch (SocketTimeoutException e) { } }
        return ok; }
}
