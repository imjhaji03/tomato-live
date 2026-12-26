package com.tomato.live.configuration;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TokenBucketsTest {
    @Test
    void fractionalRefillSurvivesRejectedRequests() {
        var time = new AtomicLong();
        var buckets = new TokenBuckets(1, 30, 2, time::get);
        assertThat(buckets.acquire("a")).isZero();
        assertThat(buckets.acquire("a")).isEqualTo(2);
        time.addAndGet(Duration.ofSeconds(1).toNanos());
        assertThat(buckets.acquire("a")).isOne();
        time.addAndGet(Duration.ofSeconds(1).toNanos());
        assertThat(buckets.acquire("a")).isZero();
    }

    @Test
    void concurrentRequestsCannotSpendTheSameToken() throws Exception {
        var buckets = new TokenBuckets(8, 1, 2, () -> 0L);
        try (var pool = Executors.newFixedThreadPool(12)) {
            var requests = new ArrayList<java.util.concurrent.Future<Long>>();
            for (int i = 0; i < 48; i++) {
                requests.add(pool.submit(() -> buckets.acquire("same")));
            }
            int admitted = 0;
            for (var request : requests) {
                if (request.get() == 0) {
                    admitted++;
                }
            }
            assertThat(admitted).isEqualTo(8);
        }
    }

    @Test
    void fullTableRejectsNewKeysAndOnlyDropsFullyRefilledIdleBuckets() {
        var time = new AtomicLong();
        var buckets = new TokenBuckets(8, 1, 2, time::get);
        for (int i = 0; i < 8; i++) {
            assertThat(buckets.acquire("a")).isZero();
        }
        assertThat(buckets.acquire("b")).isZero();
        for (int i = 0; i < 100; i++) {
            assertThat(buckets.acquire(i)).isPositive();
        }
        assertThat(buckets.size()).isEqualTo(2);
        time.set(Duration.ofMinutes(6).toNanos());
        assertThat(buckets.acquire("c")).isPositive();
        time.set(Duration.ofMinutes(8).toNanos());
        assertThat(buckets.acquire("c")).isZero();
        assertThat(buckets.size()).isOne();
    }
}
