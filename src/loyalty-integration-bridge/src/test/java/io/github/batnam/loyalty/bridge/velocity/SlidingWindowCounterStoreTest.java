package io.github.batnam.loyalty.bridge.velocity;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class SlidingWindowCounterStoreTest {

    private final SlidingWindowCounterStore store = new SlidingWindowCounterStore();
    private static final Duration WINDOW = Duration.ofDays(30);
    private static final Instant NOW = Instant.parse("2026-05-29T00:00:00Z");

    @Test
    void countsDistinctEventsPerCustomer() {
        assertThat(store.recordAndCount(1, "a", NOW, WINDOW, NOW)).isEqualTo(1);
        assertThat(store.recordAndCount(1, "a", NOW, WINDOW, NOW)).isZero();
        assertThat(store.recordAndCount(1, "b", NOW, WINDOW, NOW)).isEqualTo(2);
        assertThat(store.recordAndCount(2, "a", NOW, WINDOW, NOW)).isEqualTo(1);
    }

    @Test
    void evictsByEventTimeInsteadOfArrivalOrder() {
        assertThat(store.recordAndCount(1, "today", NOW, WINDOW, NOW)).isEqualTo(1);
        assertThat(store.recordAndCount(1, "old", NOW.minus(Duration.ofDays(40)), WINDOW, NOW)).isZero();
        assertThat(store.recordAndCount(1, "future", NOW.plusSeconds(1), WINDOW, NOW)).isZero();
        assertThat(store.recordAndCount(1, "edge", NOW.minus(WINDOW), WINDOW, NOW)).isEqualTo(2);
        assertThat(store.recordAndCount(1, "later", NOW, WINDOW, NOW.plusSeconds(1))).isEqualTo(2);
    }
}
