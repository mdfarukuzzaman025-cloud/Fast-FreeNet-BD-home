package com.arbdnet.app.vpn;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.PortUnreachableException;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Local UDP relay for the STOCK dnstt-client.
 *
 * dnstt-client is started with "-udp 127.0.0.1:PORT" (this relay) instead of one resolver. Every DNS query it
 * sends is forwarded to ONE of several real resolvers, chosen by weight (answer rate and delay), and every
 * answer is passed back to the client. So a single DNSTT session (and therefore a single download) uses the
 * combined capacity of all resolvers, and a slow or dead resolver is dropped within seconds without
 * restarting anything.
 *
 * Why this works with any dnstt server: the server identifies a client by the client ID inside the query,
 * not by which resolver delivered it, and the client ignores who an answer came from. Neither side is changed.
 *
 * Resolver health ({@link Resolver}) is shared by all relays of one connection, so what one tunnel learns
 * helps the others.
 */
public final class UdpRelay {
    /** First local port used by relays (relay i of a connection listens on BASE_PORT + i). */
    public static final int BASE_PORT = 41200;

    public interface Sink { void line(String s); }

    // Tunables (package-private and non-final so the local test can shorten them).
    static volatile long LOSS_MS = 4000;          // no answer after this long = lost (dnstt servers hold polls up to ~1 s)
    static volatile int DOWN_AFTER = 6;           // this many lost in a row ...
    static volatile long DOWN_SILENCE_MS = 3000;  // ... and nothing answered for this long = resolver is paused
    static volatile long BACKOFF_MIN_MS = 10_000; // paused for 10 s first, doubling up to the maximum
    static volatile long BACKOFF_MAX_MS = 120_000;

    private static long now() { return System.nanoTime() / 1_000_000L; }

    // ---------------------------------------------------------------------------------------------------
    /** One real DNS resolver and how well it is doing. All state is guarded by the object's own lock. */
    public static final class Resolver {
        public final String label;
        final InetSocketAddress addr;
        private double okRate = 0.8;     // moving share of queries that were answered
        private double rttMs = 400;      // moving answer delay (includes the server's deliberate poll hold)
        private int consecLost = 0;
        private boolean down = false;
        private long downUntil = 0;
        private long backoffMs = BACKOFF_MIN_MS;
        private long lastAnswer = now();
        private long ignoreLossBefore = 0;
        private long sent = 0, answered = 0, lost = 0;

        Resolver(String label, InetSocketAddress addr) {
            this.label = label;
            this.addr = addr;
        }

        synchronized void onSent() { sent++; }

        /** @return true if the resolver was paused and is answering again. */
        synchronized boolean onAnswer(long rtt) {
            long t = now();
            answered++;
            boolean was = down;
            // Coming back from a pause or a long silence: queries sent during the outage will still time out
            // after this answer; they must not count against the resolver again.
            if (was || t - lastAnswer > LOSS_MS) ignoreLossBefore = t;
            okRate += (1.0 - okRate) * 0.10;
            if (was) {
                okRate = Math.max(okRate, 0.6); // it just proved it works: give it a real share quickly
                rttMs = Math.min(rttMs, 200);   // v1.7.14: delay now counts 1/delay; forget the stale delay from before the outage
            }
            rttMs += (rtt - rttMs) * 0.15;
            consecLost = 0;
            lastAnswer = t;
            down = false;
            backoffMs = BACKOFF_MIN_MS;
            return was;
        }

        /**
         * [sentAt]: when the lost query was sent.
         * @return true if the resolver has just been paused (so the caller can log it once).
         */
        synchronized boolean onLost(long sentAt) {
            lost++;
            if (sentAt < ignoreLossBefore) return false; // dropped during an outage that is already over
            okRate *= 0.90;
            consecLost++;
            long t = now();
            if (consecLost >= DOWN_AFTER && t - lastAnswer >= DOWN_SILENCE_MS && (!down || t >= downUntil)) {
                boolean first = !down;
                down = true;
                downUntil = t + backoffMs;
                backoffMs = Math.min(backoffMs * 2, BACKOFF_MAX_MS);
                return first;
            }
            return false;
        }

        /** Selection weight: 0 while paused, small while probing again, otherwise better = bigger. */
        synchronized double weight(long t) {
            if (down && t < downUntil) return 0.0;
            double ok = Math.max(okRate, 0.02);
            // v1.7.14: weight ~ 1 / delay. One DNSTT session sends its next query when an answer arrives, so its
            // query rate is (queries in flight) / (average delay of the resolvers it uses). The old divisor
            // (1 + rtt/1500) made a 60 ms resolver and a 250 ms one almost equal, so the slow ones set the pace.
            // A closed-loop model (see tools/relay-test/README.txt) gives about +30..60% queries/s per tunnel with
            // 1/delay and still stays safe when a fast resolver rate-limits (ok^3 pulls its share down).
            // Stronger skew (1/delay^2 or ^3) was faster without limits but collapsed when one resolver limited.
            double w = ok * ok * ok * 250.0 / (Math.max(rttMs, 20.0) + 40.0); // 250: a 210 ms resolver weighs about 1, like before, so the pause/probe caps below keep their meaning
            if (down) w = Math.min(w, 0.30); // pause is over: send a small share until it answers (v1.7.14: x3 with the new weight scale)
            return Math.max(w, 0.05);          // probe floor (was 0.01 on the old scale): a dead resolver must still get a trickle so it can come back
        }

        synchronized long pausedForMs(long t) { return down && t < downUntil ? downUntil - t : 0; }

        synchronized String describe() {
            long t = now();
            if (down && t < downUntil) return label + " paused " + ((downUntil - t) / 1000) + "s";
            return label + " " + Math.round(okRate * 100) + "%/" + Math.round(rttMs) + "ms";
        }

        synchronized long[] totals() { return new long[] { sent, answered, lost }; }
    }

    /** "host", "host:port", "ip:port" or "[v6]:port" (default port 53). Returns null if it cannot be resolved. */
    public static Resolver parseResolver(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        String host = t;
        int port = 53;
        try {
            if (t.startsWith("[")) {
                int end = t.indexOf(']');
                if (end < 0) return null;
                host = t.substring(1, end);
                if (end + 1 < t.length() && t.charAt(end + 1) == ':') port = Integer.parseInt(t.substring(end + 2));
            } else {
                int first = t.indexOf(':');
                if (first >= 0 && first == t.lastIndexOf(':')) { // exactly one colon = host:port; more = bare IPv6
                    host = t.substring(0, first);
                    port = Integer.parseInt(t.substring(first + 1));
                }
            }
            if (port < 1 || port > 65535) return null;
            InetSocketAddress a = new InetSocketAddress(host, port);
            if (a.isUnresolved()) return null;
            return new Resolver(port == 53 ? host : host + ":" + port, a);
        } catch (Exception e) {
            return null;
        }
    }

    /** Parses a list; entries that cannot be resolved are skipped. */
    public static List<Resolver> parse(List<String> list) {
        List<Resolver> out = new ArrayList<>();
        for (String s : list) {
            Resolver r = parseResolver(s);
            if (r != null) out.add(r);
        }
        return out;
    }

    /** One-line status, e.g. "8.8.8.8 97%/210ms | 1.1.1.1 paused 40s". */
    public static String summary(List<Resolver> list) {
        StringBuilder sb = new StringBuilder();
        for (Resolver r : list) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(r.describe());
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------------------------------------------
    private static final Set<UdpRelay> OPEN = ConcurrentHashMap.newKeySet();

    /** Closes every relay (called when a tunnel engine stops or restarts). */
    public static void closeAll() {
        for (UdpRelay r : new ArrayList<>(OPEN)) r.close();
    }

    private final int listenPort;
    private final List<Resolver> resolvers;
    private final Sink log;
    private final ConcurrentHashMap<Integer, Long> pending = new ConcurrentHashMap<>();
    private final AtomicInteger rr = new AtomicInteger();
    private volatile boolean running = false;
    private volatile SocketAddress client;
    private DatagramSocket listen;
    private volatile DatagramSocket[] up;

    public UdpRelay(int listenPort, List<Resolver> resolvers, Sink log) {
        this.listenPort = listenPort;
        this.resolvers = resolvers;
        this.log = log;
    }

    public int port() { return listenPort; }

    public void start() throws IOException {
        if (resolvers.isEmpty()) throw new IOException("no resolvers");
        // After a reconnect the previous session's port can still be held for a moment (EADDRINUSE in the v1.7.10 log):
        // wait for it instead of silently dropping to "one resolver per tunnel".
        DatagramSocket l = null;
        IOException bindError = null;
        for (int attempt = 0; attempt < 15 && l == null; attempt++) {
            try {
                l = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), listenPort));
            } catch (java.net.BindException e) {
                bindError = e;
                try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
        }
        if (l == null) throw (bindError != null ? bindError : new IOException("bind failed"));
        try { l.setReceiveBufferSize(1 << 20); l.setSendBufferSize(1 << 20); } catch (Exception ignored) { }
        l.setSoTimeout(1000);
        DatagramSocket[] u = new DatagramSocket[resolvers.size()];
        try {
            for (int i = 0; i < u.length; i++) {
                DatagramSocket s = new DatagramSocket();
                u[i] = s;
                s.connect(resolvers.get(i).addr); // only this resolver's packets are accepted
                try { s.setReceiveBufferSize(512 * 1024); } catch (Exception ignored) { }
                s.setSoTimeout(1000);
            }
        } catch (IOException e) {
            l.close();
            for (DatagramSocket s : u) if (s != null) s.close();
            throw e;
        }
        listen = l;
        up = u;
        running = true;
        OPEN.add(this);

        daemon("relay-in-" + listenPort, this::clientLoop);
        for (int i = 0; i < u.length; i++) {
            final int idx = i;
            daemon("relay-up-" + listenPort + "-" + i, () -> upstreamLoop(idx));
        }
        daemon("relay-sweep-" + listenPort, this::sweepLoop);
    }

    /**
     * Opens NEW upstream sockets (new local UDP source ports) towards every resolver and closes the old ones.
     * Test for an operator that slows down one UDP flow (same source port) after a while: a new port is a new flow.
     * Queries in flight on the old sockets are dropped (dnstt resends them); they are not counted against the resolvers.
     */
    public void rebind() {
        if (!running) return;
        DatagramSocket[] old = up;
        DatagramSocket[] nu = new DatagramSocket[old.length];
        try {
            for (int i = 0; i < nu.length; i++) {
                DatagramSocket s = new DatagramSocket();
                nu[i] = s;
                s.connect(resolvers.get(i).addr);
                try { s.setReceiveBufferSize(512 * 1024); } catch (Exception ignored) { }
                s.setSoTimeout(1000);
            }
        } catch (IOException e) {
            for (DatagramSocket s : nu) if (s != null) s.close();
            return; // keep the old sockets
        }
        pending.clear();
        up = nu;
        for (DatagramSocket s : old) if (s != null) s.close();
    }

    /** Rebinds every open relay. @return how many relays were rebound. */
    public static int rotateAll() {
        int n = 0;
        for (UdpRelay r : new ArrayList<>(OPEN)) { r.rebind(); n++; }
        return n;
    }

    /** Most DNS queries per second all relays together may send (0 = no limit). Set before connecting. */
    public static volatile int maxQps = 0;
    /** Queries forwarded to resolvers since the app started (for the queries/s figure in the log). */
    public static final java.util.concurrent.atomic.AtomicLong QUERIES = new java.util.concurrent.atomic.AtomicLong();

    // v1.7.12 diagnostics: per relay (= per DNSTT tunnel) queries sent and answer bytes received.
    private final java.util.concurrent.atomic.AtomicLong qOut = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong bytesIn = new java.util.concurrent.atomic.AtomicLong();
    private long lastQ, lastB;

    /** "t0=120q/310kb t1=..." since the previous call: queries/s and answer kbit/s of every tunnel's relay. */
    public static synchronized String tunnelStatsText(double secs) {
        java.util.List<UdpRelay> l = new ArrayList<>(OPEN);
        l.sort((a, b) -> Integer.compare(a.listenPort, b.listenPort));
        StringBuilder sb = new StringBuilder();
        for (UdpRelay r : l) {
            long q = r.qOut.get(), b = r.bytesIn.get();
            double qps = (q - r.lastQ) / secs;
            double kbps = (b - r.lastB) * 8 / secs / 1000.0;
            r.lastQ = q; r.lastB = b;
            if (sb.length() > 0) sb.append(' ');
            sb.append('t').append(r.listenPort - BASE_PORT)
              .append(String.format(java.util.Locale.US, "=%.0fq/%.0fkb", qps, kbps));
        }
        return sb.toString();
    }
    private static final Object SLOT = new Object();
    private static long nextSlot = 0;

    /**
     * Shared pacing: every query takes the next free time slot (1/maxQps s apart, all relays together). A query that would
     * have to wait more than 150 ms is dropped (dnstt resends it), so a limit cannot add a long delay.
     * @return true = send now (after a short sleep if needed), false = drop.
     */
    private static boolean pace() {
        int q = maxQps;
        if (q <= 0) return true;
        long gap = 1_000_000_000L / q;
        long wait;
        synchronized (SLOT) {
            long n = System.nanoTime();
            if (nextSlot < n) nextSlot = n;
            wait = nextSlot - n;
            if (wait > 150_000_000L) return false;
            nextSlot += gap;
        }
        if (wait > 1_000_000L) {
            try { Thread.sleep(wait / 1_000_000L, (int) (wait % 1_000_000L)); } catch (InterruptedException ignored) { }
        }
        return true;
    }

    public void close() {
        running = false;
        OPEN.remove(this);
        DatagramSocket l = listen;
        if (l != null) l.close();
        DatagramSocket[] u = up;
        if (u != null) for (DatagramSocket s : u) if (s != null) s.close();
    }

    private static void daemon(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    private static void pause(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    /** dnstt-client -> relay: pick a resolver and forward. */
    private void clientLoop() {
        byte[] buf = new byte[4096];
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        double[] w = new double[resolvers.size()];
        while (running) {
            try {
                p.setLength(buf.length);
                listen.receive(p);
            } catch (SocketTimeoutException e) {
                continue;
            } catch (IOException e) {
                if (!running) break;
                pause(50);
                continue;
            }
            int len = p.getLength();
            if (len < 12) continue;
            client = p.getSocketAddress();
            if (!pace()) continue;
            int idx = pick(w);
            Resolver r = resolvers.get(idx);
            int id = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
            try {
                up[idx].send(new DatagramPacket(buf, len));
                pending.put((idx << 16) | id, now());
                r.onSent();
                QUERIES.incrementAndGet();
                qOut.incrementAndGet();
            } catch (IOException e) {
                if (!running) break;
                noteLost(r, r.onLost(now()));
            }
        }
    }

    private int pick(double[] w) {
        long t = now();
        double sum = 0;
        for (int i = 0; i < w.length; i++) { w[i] = resolvers.get(i).weight(t); sum += w[i]; }
        if (sum <= 0) return Math.floorMod(rr.getAndIncrement(), w.length); // all paused: keep traffic flowing
        double x = ThreadLocalRandom.current().nextDouble() * sum;
        for (int i = 0; i < w.length; i++) { x -= w[i]; if (x <= 0) return i; }
        return w.length - 1;
    }

    /** resolver -> relay -> dnstt-client. */
    private void upstreamLoop(int idx) {
        byte[] buf = new byte[4096];
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        Resolver r = resolvers.get(idx);
        while (running) {
            DatagramSocket s = up[idx]; // read again every round: rebind() swaps the sockets
            try {
                p.setLength(buf.length);
                s.receive(p);
            } catch (SocketTimeoutException e) {
                continue;
            } catch (PortUnreachableException e) {
                continue; // ICMP error from that resolver; the sweeper counts the missing answer
            } catch (IOException e) {
                if (!running) break;
                pause(50);
                continue;
            }
            int len = p.getLength();
            if (len < 12) continue;
            bytesIn.addAndGet(len);
            int id = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
            Long t0 = pending.remove((idx << 16) | id);
            if (t0 != null) {
                int rcode = buf[3] & 0x0F;
                if (rcode == 2 || rcode == 5) { // SERVFAIL / REFUSED: the resolver is not carrying the tunnel
                    noteLost(r, r.onLost(now()));
                } else if (r.onAnswer(now() - t0)) {
                    say("Resolver " + r.label + " is answering again.");
                }
            }
            SocketAddress c = client;
            if (c == null) continue;
            try {
                listen.send(new DatagramPacket(buf, len, c));
            } catch (IOException ignored) {
                // client gone for a moment (tunnel restarting)
            }
        }
    }

    /** Queries that never got an answer count as lost for their resolver. */
    private void sweepLoop() {
        while (running) {
            pause(500);
            long t = now();
            for (java.util.Map.Entry<Integer, Long> e : pending.entrySet()) {
                if (t - e.getValue() < LOSS_MS) continue;
                if (pending.remove(e.getKey(), e.getValue())) {
                    int idx = e.getKey() >>> 16;
                    if (idx < resolvers.size()) {
                        Resolver r = resolvers.get(idx);
                        noteLost(r, r.onLost(e.getValue()));
                    }
                }
            }
        }
    }

    private void noteLost(Resolver r, boolean newlyPaused) {
        if (newlyPaused) {
            say("Resolver " + r.label + " is not answering; paused for " + (r.pausedForMs(now()) / 1000) + " s, traffic moves to the others.");
        }
    }

    private void say(String s) {
        try { if (log != null) log.line(s); } catch (Throwable ignored) { }
    }
}
