package com.tomato.live.configuration;

import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

final class TokenBuckets {
    private final LinkedHashMap<Object, Bucket> buckets = new LinkedHashMap<>(16, 0.75f, true);
    private final int burst;
    private final double tokensPerNano;
    private final int maximumKeys;
    private final long idleNanos;
    private final LongSupplier clock;

    TokenBuckets(int burst, int tokensPerMinute, int maximumKeys, LongSupplier clock) {
        if (burst <= 0 || burst > 1_000_000 || tokensPerMinute <= 0 || maximumKeys <= 0 || maximumKeys > 65_536) {
            throw new IllegalArgumentException("Invalid rate limit burst, refill or key bound");
        }
        this.burst = burst;
        tokensPerNano = tokensPerMinute / (double) TimeUnit.MINUTES.toNanos(1);
        this.maximumKeys = maximumKeys;
        idleNanos = Math.max(TimeUnit.MINUTES.toNanos(5), (long) Math.ceil(burst / tokensPerNano));
        this.clock = clock;
    }

    // Zero admits the request. A positive value is the Retry-After delay in seconds.
    synchronized long acquire(Object key) {
        long now = clock.getAsLong();
        while (!buckets.isEmpty() && now - buckets.firstEntry().getValue().lastAccess >= idleNanos) {
            // A bucket idle this long is necessarily full, so eviction cannot reset an active quota.
            buckets.pollFirstEntry();
        }
        Bucket bucket = buckets.get(key);
        if (bucket == null) {
            if (buckets.size() >= maximumKeys) {
                return retrySeconds(idleNanos - (now - buckets.firstEntry().getValue().lastAccess));
            }
            bucket = new Bucket(burst, now);
            buckets.put(key, bucket);
        }
        bucket.tokens = Math.min(burst, bucket.tokens + (now - bucket.lastAccess) * tokensPerNano);
        bucket.lastAccess = now;
        if (bucket.tokens < 1) {
            return retrySeconds((1 - bucket.tokens) / tokensPerNano);
        }
        bucket.tokens -= 1;
        return 0;
    }

    synchronized int size() {
        return buckets.size();
    }

    private static long retrySeconds(double nanos) {
        return Math.max(1, (long) Math.ceil(nanos / TimeUnit.SECONDS.toNanos(1)));
    }

    private static final class Bucket {
        private double tokens;
        private long lastAccess;

        private Bucket(double tokens, long lastAccess) {
            this.tokens = tokens;
            this.lastAccess = lastAccess;
        }
    }
}
