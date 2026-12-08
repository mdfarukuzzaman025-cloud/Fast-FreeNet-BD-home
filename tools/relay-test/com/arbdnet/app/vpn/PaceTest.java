package com.arbdnet.app.vpn;
import java.net.*; import java.util.*; import java.util.concurrent.atomic.*;
public class PaceTest {
    public static void main(String[] a) throws Exception {
        DatagramSocket fake = new DatagramSocket(new InetSocketAddress("127.0.0.1", 45311));
        AtomicInteger got = new AtomicInteger();
        Thread t = new Thread(() -> { byte[] b = new byte[512]; while (true) { try {
            DatagramPacket p = new DatagramPacket(b, b.length); fake.receive(p); got.incrementAndGet();
            b[2] |= (byte)0x80; fake.send(new DatagramPacket(b, p.getLength(), p.getSocketAddress()));
        } catch (Exception e) { return; } } }); t.setDaemon(true); t.start();
        List<UdpRelay.Resolver> rs = UdpRelay.parse(Arrays.asList("127.0.0.1:45311", "127.0.0.1:45311"));
        UdpRelay.maxQps = 100;
        UdpRelay r = new UdpRelay(45310, rs, s -> {}); r.start();
        DatagramSocket c = new DatagramSocket(); InetAddress lo = InetAddress.getByName("127.0.0.1");
        byte[] q = new byte[40]; long end = System.nanoTime() + 4_000_000_000L; int sent = 0;
        while (System.nanoTime() < end) { q[0] = (byte)(sent >> 8); q[1] = (byte)sent; c.send(new DatagramPacket(q, q.length, lo, 45310)); sent++; Thread.sleep(0, 500_000); }
        Thread.sleep(300);
        double perSec = got.get() / 4.0;
        System.out.println("blasted " + sent + " queries in 4 s, resolver got " + got.get() + " = " + perSec + "/s with cap 100");
        UdpRelay.maxQps = 0; int before = got.get(); long e2 = System.nanoTime() + 1_000_000_000L; int s2 = 0;
        while (System.nanoTime() < e2) { q[0] = (byte)(s2 >> 8); q[1] = (byte)s2; c.send(new DatagramPacket(q, q.length, lo, 45310)); s2++; Thread.sleep(0, 500_000); }
        Thread.sleep(300);
        System.out.println("cap off: resolver got " + (got.get() - before) + " of " + s2 + " in 1 s");
        System.out.println(perSec > 80 && perSec < 125 ? "PACE OK" : "PACE FAILED");
        r.close(); System.exit(0);
    }
}
