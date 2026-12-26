package com.tomato.live.dispatch;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.tomato.live.database.DatabaseFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static com.tomato.live.dispatch.DispatchProcessor.Result.COMPLETED;
import static com.tomato.live.dispatch.DispatchProcessor.Result.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class DispatchQueueIntegrationTest extends DatabaseFixture {
    private DispatchQueue queue;

    @BeforeEach
    void setup() {
        queue = newQueue();
    }

    private DispatchQueue newQueue() {
        return new DispatchQueue(JdbcClient.create(sql), tx.getTransactionManager(), 30);
    }

    private UUID job() {
        UUID order = ready();
        enqueue(order);
        return order;
    }

    private DispatchQueue.Lease claim() {
        return queue.claim("test").orElseThrow();
    }

    private void expire() {
        sql.update("UPDATE dispatch_jobs SET lease_until=clock_timestamp() WHERE status='LEASED'");
    }

    private int jobs(String predicate) {
        return sql.queryForObject("SELECT count(*) FROM dispatch_jobs WHERE " + predicate, Integer.class);
    }

    private void write(UUID order) {
        sql.update("""
                INSERT INTO outbox(aggregate_type,aggregate_id,aggregate_version,event_type,payload)
                VALUES ('TEST',?,1,'TEST','{}')
                """, order);
    }

    private int effects() {
        return sql.queryForObject("SELECT count(*) FROM outbox", Integer.class);
    }

    @Test
    void independentWorkersClaimDistinctJobsOnceAndSkipFutureWork() throws Exception {
        UUID first = job();
        UUID second = job();
        sql.update("UPDATE dispatch_jobs SET available_at=now()+interval '1 day' WHERE order_id=?", job());
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return queue.claim("a").orElseThrow();
            });
            var b = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return newQueue().claim("b").orElseThrow();
            });
            assertThat(java.util.List.of(a.get().orderId(), b.get().orderId()))
                    .containsExactlyInAnyOrder(first, second);
        }
        assertThat(queue.claim("third")).isEmpty();
        assertThat(jobs("status='LEASED' AND attempts=1")).isEqualTo(2);
        assertThat(jobs("status='QUEUED' AND attempts=0")).isOne();
    }

    @Test
    void restartRecoversExpiredClaimAndFencesAllOldWrites() {
        job();
        var old = claim();
        expire();
        queue.fail(old);
        queue.reschedule(old);
        assertThat(jobs("status='LEASED' AND failures=0")).isOne();
        var restarted = newQueue();
        var current = restarted.claim("replacement").orElseThrow();
        assertThat(current.token()).isNotEqualTo(old.token());
        queue.process(old, ignored -> id -> { throw new AssertionError(); });
        queue.reschedule(old);
        queue.fail(old);
        assertThat(jobs("status='LEASED' AND failures=0 AND attempts=2")).isOne();
        restarted.process(current, ignored -> id -> {
            write(id);
            return COMPLETED;
        });
        assertThat(jobs("status='DONE' AND lease_token IS NULL")).isOne();
        assertThat(effects()).isOne();
    }

    @Test
    void rotatesBetweenAbandonedAndDueEvenWithBothBacklogged() {
        job();
        job();
        claim();
        claim();
        expire();
        job();
        job();
        assertThat(claim()).isNotNull();
        claim();
        assertThat(jobs("status='QUEUED'")).isOne();
        assertThat(jobs("attempts=2")).isOne();
    }

    @Test
    void cancellationRevokesOwnershipAndNonReadyWorkCannotRun() {
        UUID order = job();
        var lease = claim();
        sql.update("""
                UPDATE dispatch_jobs SET status='CANCELLED',worker_id=NULL,lease_token=NULL,lease_until=NULL
                """);
        queue.process(lease, ignored -> id -> { throw new AssertionError(); });
        queue.fail(lease);
        queue.reschedule(lease);
        assertThat(jobs("status='CANCELLED' AND failures=0")).isOne();
        sql.update("UPDATE orders SET status='DELIVERED' WHERE id=?", order);
        enqueue(order);
        queue.process(claim(), ignored -> id -> { throw new AssertionError(); });
        assertThat(jobs("status='CANCELLED'")).isEqualTo(2);
    }

    @Test
    void unavailableRollsBackAndReschedulesWithoutUsingFailureBudget() {
        job();
        queue.process(claim(), ignored -> id -> {
            write(id);
            return UNAVAILABLE;
        });
        assertThat(effects()).isZero();
        assertThat(jobs("status='QUEUED' AND failures=0 AND available_at>updated_at AND lease_token IS NULL")).isOne();
    }

    @Test
    void failureRollsBackBacksOffAndStopsAtLimit() {
        job();
        sql.update("UPDATE dispatch_jobs SET max_failures=2");
        DispatchProcessor broken = id -> {
            write(id);
            throw new IllegalStateException("private detail");
        };
        queue.process(claim(), ignored -> broken);
        assertThat(effects()).isZero();
        assertThat(jobs("""
                status='QUEUED' AND failures=1 AND last_error='PROCESSING_FAILED'
                AND extract(epoch FROM available_at-updated_at) BETWEEN 0.9 AND 1.3
                """)).isOne();
        sql.update("UPDATE dispatch_jobs SET available_at=now()");
        queue.process(claim(), ignored -> broken);
        assertThat(effects()).isZero();
        assertThat(jobs("status='FAILED' AND failures=2 AND attempts=2 AND worker_id IS NULL")).isOne();
        assertThat(queue.claim("again")).isEmpty();
    }

    @Test
    void repeatedFailuresCapRetryDelay() {
        job();
        sql.update("UPDATE dispatch_jobs SET attempts=6, failures=6");
        queue.fail(claim());
        assertThat(jobs("""
                status='QUEUED' AND failures=7
                AND extract(epoch FROM available_at-updated_at) BETWEEN 59.9 AND 60.1
                """)).isOne();
    }

    @Test
    void expiryDuringProcessingRollsBackBusinessWritesAndLeavesLeaseRecoverable() {
        job();
        var lease = new DispatchQueue(JdbcClient.create(sql), tx.getTransactionManager(), 1)
                .claim("short").orElseThrow();
        var invoked = new CountDownLatch(1);
        queue.process(lease, ignored -> id -> {
            write(id);
            invoked.countDown();
            sql.execute("SELECT pg_sleep(1.05)");
            return COMPLETED;
        });
        assertThat(invoked.getCount()).isZero();
        assertThat(effects()).isZero();
        assertThat(jobs("status='LEASED' AND failures=0")).isOne();
        assertThat(claim().token()).isNotEqualTo(lease.token());
    }

    @Test
    void defaultContextLeavesJobsUntouchedWithoutProcessor() {
        job();
        try (var context = new AnnotationConfigApplicationContext(DispatchWorker.class)) {
            assertThat(context.getBeansOfType(DispatchWorker.class)).isEmpty();
            assertThat(jobs("status='QUEUED' AND attempts=0")).isOne();
        }
    }

    @Test
    void schedulerClaimsOnlyInsideAvailableThreadsAndDrainsOnShutdown() throws Exception {
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        Map<UUID, String> threads = new ConcurrentHashMap<>();
        DispatchProcessor processor = id -> {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                threads.put(id, Thread.currentThread().getName());
            }
            started.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return COMPLETED;
        };
        try (var context = new AnnotationConfigApplicationContext()) {
            TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context, "tomato.dispatch.enabled=true",
                    "tomato.dispatch.poll-ms=30", "tomato.dispatch.workers=2");
            context.registerBean(DispatchQueue.class, () -> queue);
            context.registerBean(DispatchProcessor.Planner.class, () -> ignored -> processor);
            context.register(DispatchWorker.class);
            context.refresh();
            try {
                job();
                job();
                job();
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(threads).hasSize(2);
                assertThat(threads.values()).allMatch(name -> name.startsWith("dispatch-"));
                // A separate connection sees committed claims while processing is blocked.
                await().during(Duration.ofMillis(200)).atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
                    assertThat(jobs("status='LEASED' AND attempts=1")).isEqualTo(2);
                    assertThat(jobs("status='QUEUED' AND attempts=0")).isOne();
                });
            } finally {
                release.countDown();
            }
            await().atMost(Duration.ofSeconds(5)).until(() -> jobs("status='DONE'") == 3);
        }
        assertThat(threads).hasSize(3);
    }
}
