package com.tomato.live.dispatch;

import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "tomato.dispatch.enabled", havingValue = "true")
final class DispatchWorker {
    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);
    private final String instance = UUID.randomUUID().toString();
    private final DispatchQueue queue;
    private final DispatchProcessor.Planner planner;
    private final ThreadPoolExecutor executor;

    DispatchWorker(DispatchQueue queue, DispatchProcessor.Planner planner,
                   @Value("${tomato.dispatch.workers}") int workers,
                   @Value("${tomato.dispatch.poll-ms}") long pollMillis) {
        if (workers < 1 || pollMillis < 1) {
            throw new IllegalArgumentException("Dispatch workers and polling interval must be positive");
        }
        this.queue = queue;
        this.planner = planner;
        executor = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.SECONDS,
                new SynchronousQueue<>(), Thread.ofPlatform().name("dispatch-", 1).factory());
    }

    @Scheduled(fixedDelayString = "${tomato.dispatch.poll-ms}")
    void poll() {
        int free = executor.getMaximumPoolSize() - executor.getActiveCount();
        for (int i = 0; i < free; i++) {
            try {
                executor.execute(this::runOne);
            } catch (RejectedExecutionException busyOrStopped) {
                return;
            }
        }
    }

    private void runOne() {
        try {
            String worker = instance + "/" + Thread.currentThread().getName();
            queue.claim(worker).ifPresent(lease -> queue.process(lease, planner));
        } catch (RuntimeException failure) {
            log.warn("Dispatch queue operation failed ({})", failure.getClass().getSimpleName());
        }
    }

    @PreDestroy
    void stop() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(25, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
