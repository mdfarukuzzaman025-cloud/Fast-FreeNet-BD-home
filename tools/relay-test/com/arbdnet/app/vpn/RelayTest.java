package com.arbdnet.app.vpn;

import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class RelayTest {
    static class Fake {
        final int port; final DatagramSocket s;
        volatile int delayMs; volatile double drop; volatile boolean dead;
        final AtomicInteger got = new AtomicInteger();
        Fake(int port, int delayMs, double drop, boolean dead, ScheduledExecutorService ex) throws Exception {
            this.port = port; this.delayMs = delayMs; this.drop = drop; this.dead = dead;
            s = new DatagramSocket(new InetSocketAddress("127.0.0.1", port));
            Thread t = new Thread(() -> {
                byte[] b = new byte[4096];
                DatagramPacket p = new DatagramPacket(b, b.length);
                while (true) {
                    try { p.setLength(b.length); s.receive(p); } catch (Exception e) { return; }
                    got.incrementAndGet();
                    if (this.dead || ThreadLocalRandom.current().nextDouble() < this.drop) continue;
                    byte[] copy = Arrays.copyOf(b, p.getLength());
                    copy[2] |= (byte) 0x80; // QR = response
                    SocketAddress to = p.getSocketAddress();
                    ex.schedule(() -> { try { s.send(new DatagramPacket(copy, copy.length, to)); } catch (Exception ignored) { } },
                            this.delayMs, TimeUnit.MILLISECONDS);
                }
            });
            t.setDaemon(true); t.start();
        }
    }

    static int check = 0, fail = 0;
    static void ok(boolean c, String msg) { check++; if (!c) fail++; System.out.println((c ? "  PASS " : "  FAIL ") + msg); }

    public static void main(String[] a) throws Exception {
        // shorten the timers so the test takes seconds, not minutes
        UdpRelay.LOSS_MS = 1000; UdpRelay.DOWN_SILENCE_MS = 800; UdpRelay.BACKOFF_MIN_MS = 3000; UdpRelay.BACKOFF_MAX_MS = 8000;
        ScheduledExecutorService ex = Executors.newScheduledThreadPool(4);
        Fake A = new Fake(45001, 20, 0, false, ex), B = new Fake(45002, 120, 0, false, ex),
             C = new Fake(45003, 20, 0, true, ex), D = new Fake(45004, 20, 0.5, false, ex);
        Fake[] all = { A, B, C, D };
        List<UdpRelay.Resolver> rs = UdpRelay.parse(Arrays.asList("127.0.0.1:45001", "127.0.0.1:45002", "127.0.0.1:45003", "127.0.0.1:45004", "nonsense host!!"));
        ok(rs.size() == 4, "parse skips the bad entry (" + rs.size() + " resolvers)");
        ok(UdpRelay.parseResolver("[::1]:5353") != null && UdpRelay.parseResolver("8.8.8.8").label.equals("8.8.8.8"), "parse IPv6 / default port");

        List<String> events = Collections.synchronizedList(new ArrayList<>());
        UdpRelay relay = new UdpRelay(45100, rs, s -> { events.add(s); System.out.println("    [relay] " + s); });
        relay.start();

        DatagramSocket cl = new DatagramSocket();
        cl.setSoTimeout(50);
        AtomicInteger recv = new AtomicInteger();
        Thread rt = new Thread(() -> {
            byte[] b = new byte[4096]; DatagramPacket p = new DatagramPacket(b, b.length);
            while (!cl.isClosed()) { try { p.setLength(b.length); cl.receive(p); recv.incrementAndGet(); } catch (SocketTimeoutException e) { } catch (Exception e) { return; } }
        });
        rt.setDaemon(true); rt.start();

        // phase 1: C dead, D 50% loss, B slow
        System.out.println("Phase 1 (7 s): A fast, B slow, C dead, D 50% loss");
        int[] base = new int[4];
        run(cl, 45100, 7000, 100);
        int[] p1 = snap(all, base);
        System.out.println("  queries received per resolver: A=" + p1[0] + " B=" + p1[1] + " C=" + p1[2] + " D=" + p1[3] + "   " + UdpRelay.summary(rs));
        // measure the steady part only: another 4 s
        int[] b2 = abs(all);
        run(cl, 45100, 4000, 100);
        int[] p1b = snap(all, b2);
        System.out.println("  steady share (last 4 s): A=" + p1b[0] + " B=" + p1b[1] + " C=" + p1b[2] + " D=" + p1b[3]);
        ok(p1b[2] <= 6, "dead resolver C gets only a trickle of probes (" + p1b[2] + " of ~400)");
        ok(p1b[0] > p1b[1] && p1b[0] > p1b[3], "fast resolver A carries the most");
        ok(events.stream().anyMatch(e -> e.contains("127.0.0.1:45003") && e.contains("paused")), "C was reported paused");

        // phase 2: C comes back
        System.out.println("Phase 2 (9 s): C comes back");
        C.dead = false;
        int[] b3 = abs(all);
        run(cl, 45100, 9000, 100);
        int[] p2 = snap(all, b3);
        System.out.println("  queries: A=" + p2[0] + " B=" + p2[1] + " C=" + p2[2] + " D=" + p2[3] + "   " + UdpRelay.summary(rs));
        ok(p2[2] > 40, "C gets traffic again after it recovers (" + p2[2] + ")");
        ok(events.stream().anyMatch(e -> e.contains("127.0.0.1:45003") && e.contains("answering again")), "C was reported answering again");

        // answer ratio overall in the last phase
        int[] b4 = abs(all);
        int r0 = recv.get();
        run(cl, 45100, 3000, 100);
        int sentLast = 300;
        double ratio = (recv.get() - r0) / (double) sentLast;
        System.out.println("  answers back to client in last 3 s: " + (recv.get() - r0) + " of ~" + sentLast);
        ok(ratio > 0.70, "client gets most answers back (" + Math.round(ratio * 100) + "%)");

        // phase 3: everything dead for 3 s: traffic must keep flowing to someone (no stall), then recovery
        System.out.println("Phase 3: all resolvers dead for 4 s, then back");
        for (Fake f : all) f.dead = true;
        int[] b5 = abs(all);
        run(cl, 45100, 4000, 100);
        int[] p3 = snap(all, b5);
        int total3 = p3[0] + p3[1] + p3[2] + p3[3];
        System.out.println("  queries still forwarded while all dead: " + total3);
        ok(total3 > 200, "relay keeps forwarding when every resolver is paused");
        for (Fake f : all) f.dead = false;
        D.drop = 0;
        int r1 = recv.get();
        run(cl, 45100, 9000, 100);
        int back = recv.get() - r1;
        System.out.println("  answers in 9 s after revival: " + back + " of ~900");
        ok(back > 500, "service recovers by itself after a full outage");

        // close and rebind the same port
        relay.close();
        pauseMs(200);
        UdpRelay relay2 = new UdpRelay(45100, rs, null);
        boolean rebound = true;
        try { relay2.start(); } catch (Exception e) { rebound = false; System.out.println(e); }
        ok(rebound, "port can be reused right after close()");
        UdpRelay.closeAll();
        pauseMs(200);
        UdpRelay relay3 = new UdpRelay(45100, rs, null);
        try { relay3.start(); ok(true, "closeAll() released the port"); } catch (Exception e) { ok(false, "closeAll() released the port " + e); }
        UdpRelay.closeAll();

        System.out.println("\n" + (check - fail) + "/" + check + " checks passed");
        System.exit(fail == 0 ? 0 : 1);
    }

    static int[] abs(Fake[] f) { int[] o = new int[f.length]; for (int i = 0; i < f.length; i++) o[i] = f[i].got.get(); return o; }
    static int[] snap(Fake[] f, int[] base) { int[] o = new int[f.length]; for (int i = 0; i < f.length; i++) o[i] = f[i].got.get() - base[i] ; return o; }
    static void pauseMs(long ms) { try { Thread.sleep(ms); } catch (Exception ignored) { } }

    /** Sends queries (random ID, 60 bytes) at ratePerSec for durMs. */
    static void run(DatagramSocket cl, int port, int durMs, int ratePerSec) throws Exception {
        long end = System.currentTimeMillis() + durMs;
        long gap = 1_000_000_000L / ratePerSec, next = System.nanoTime();
        InetSocketAddress to = new InetSocketAddress("127.0.0.1", port);
        byte[] q = new byte[60];
        while (System.currentTimeMillis() < end) {
            int id = ThreadLocalRandom.current().nextInt(65536);
            q[0] = (byte) (id >> 8); q[1] = (byte) id; q[2] = 0x01; q[3] = 0;
            cl.send(new DatagramPacket(q, q.length, to));
            next += gap;
            long sl = (next - System.nanoTime()) / 1_000_000L;
            if (sl > 0) Thread.sleep(sl);
        }
    }
}
