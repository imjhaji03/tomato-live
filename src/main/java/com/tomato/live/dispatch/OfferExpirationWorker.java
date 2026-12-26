package com.tomato.live.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "tomato.dispatch.enabled", havingValue = "true")
final class OfferExpirationWorker {
    private static final Logger log = LoggerFactory.getLogger(OfferExpirationWorker.class);
    private final OfferExpiration expiration;
    private final int batchSize;
    private volatile boolean stopping;
    private OfferExpiration.Due cursor;

    OfferExpirationWorker(OfferExpiration expiration,
                          @Value("${tomato.dispatch.expiry-batch-size}") int batchSize,
                          @Value("${tomato.dispatch.expiry-poll-ms}") long pollMillis) {
        if (batchSize < 1 || batchSize > 500 || pollMillis < 1) {
            throw new IllegalArgumentException("Expiry requires a batch of 1–500 and a positive polling interval");
        }
        this.expiration = expiration;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${tomato.dispatch.expiry-poll-ms}")
    void poll() {
        if (stopping) {
            return;
        }
        var batch = expiration.due(cursor, batchSize);
        // Advance past busy or failing rows, then wrap to retry them. Restart always scans from the beginning.
        cursor = batch.size() == batchSize ? batch.getLast() : null;
        for (var due : batch) {
            if (stopping || Thread.currentThread().isInterrupted()) {
                return;
            }
            try {
                expiration.expire(due);
            } catch (RuntimeException failure) {
                log.warn("Offer expiration {} rolled back ({})", due.offer(), failure.getClass().getSimpleName());
            }
        }
    }

    @EventListener(ContextClosedEvent.class)
    void stop() {
        stopping = true;
    }
}
