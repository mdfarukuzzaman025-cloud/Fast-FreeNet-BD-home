package com.arbdnet.app.vpn;

import java.util.Arrays;

/** Deterministic PC-only tests for resolver weighting and pause/recovery logic. */
public final class RelayLogicTest {
    private static int checks = 0;
    private static int failures = 0;

    private static void check(boolean condition, String label) {
        checks++;
        if (!condition) failures++;
        System.out.println((condition ? "PASS " : "FAIL ") + label);
    }

    public static void main(String[] args) throws Exception {
        UdpRelay.LOSS_MS = 1000;
        UdpRelay.DOWN_AFTER = 2;
        UdpRelay.DOWN_SILENCE_MS = 10;
        UdpRelay.BACKOFF_MIN_MS = 1000;
        UdpRelay.BACKOFF_MAX_MS = 30000;

        UdpRelay.Resolver fast = UdpRelay.parse(Arrays.asList("127.0.0.1:45001")).get(0);
        UdpRelay.Resolver slow = UdpRelay.parse(Arrays.asList("127.0.0.1:45002")).get(0);
        for (int i = 0; i < 30; i++) {
            fast.onAnswer(20);
            slow.onAnswer(120);
        }
        check(fast.weight(System.nanoTime() / 1_000_000L) > slow.weight(System.nanoTime() / 1_000_000L),
                "lower-latency resolver receives a higher selection weight");

        UdpRelay.Resolver recovering = UdpRelay.parse(Arrays.asList("127.0.0.1:45003")).get(0);
        long sentAt = System.nanoTime() / 1_000_000L;
        recovering.onLost(sentAt);
        recovering.onLost(sentAt);
        Thread.sleep(20);
        recovering.onLost(System.nanoTime() / 1_000_000L);
        check(recovering.pausedForMs(System.nanoTime() / 1_000_000L) > 0,
                "repeated unanswered queries pause the resolver");
        check(recovering.onAnswer(35), "a valid answer marks the paused resolver as recovered");
        check(recovering.pausedForMs(System.nanoTime() / 1_000_000L) == 0,
                "recovered resolver is no longer paused");
        check(recovering.weight(System.nanoTime() / 1_000_000L) > 0.1,
                "recovered resolver regains a usable traffic share");

        System.out.println(checks - failures + "/" + checks + " checks passed");
        if (failures != 0) System.exit(1);
    }
}
