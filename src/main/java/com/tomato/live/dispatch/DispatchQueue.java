package com.tomato.live.dispatch;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
final class DispatchQueue {
    private static final Logger log = LoggerFactory.getLogger(DispatchQueue.class);
    private static final String CLAIM = """
            WITH candidate AS (
                SELECT id FROM tomato.dispatch_jobs
                WHERE %s <= statement_timestamp()
                ORDER BY %s, id LIMIT 1 FOR UPDATE SKIP LOCKED
            )
            UPDATE tomato.dispatch_jobs j
            SET status='LEASED', attempts=attempts+1, worker_id=?, lease_token=gen_random_uuid(),
                lease_until=clock_timestamp()+make_interval(secs => ?), updated_at=clock_timestamp()
            FROM candidate c WHERE j.id=c.id
            RETURNING j.id, j.order_id, j.lease_token
            """;
    private static final String DUE = CLAIM.formatted("status='QUEUED' AND available_at", "available_at");
    private static final String EXPIRED = CLAIM.formatted("status='LEASED' AND lease_until", "lease_until");

    record Lease(UUID id, UUID orderId, UUID token) {}

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final int leaseSeconds;
    private final AtomicInteger turns = new AtomicInteger();

    DispatchQueue(JdbcClient jdbc, PlatformTransactionManager manager,
                  @Value("${tomato.dispatch.lease-seconds}") int leaseSeconds) {
        if (leaseSeconds <= 0) {
            throw new IllegalArgumentException("Dispatch lease must be positive");
        }
        this.jdbc = jdbc;
        this.leaseSeconds = leaseSeconds;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setTimeout(leaseSeconds);
    }

    Optional<Lease> claim(String worker) {
        // Alternate first choice, retaining both partial index scans and falling back when empty.
        boolean dueFirst = (turns.getAndIncrement() & 1) == 0;
        return transaction.execute(tx -> take(dueFirst ? DUE : EXPIRED, worker)
                .or(() -> take(dueFirst ? EXPIRED : DUE, worker)));
    }

    private Optional<Lease> take(String sql, String worker) {
        return jdbc.sql(sql).params(worker, leaseSeconds).query((rs, row) ->
                new Lease(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class))).optional();
    }

    void process(Lease lease, DispatchProcessor.Planner planner) {
        boolean unavailable;
        try {
            unavailable = transaction.execute(tx -> {
                DispatchProcessor processor = planner.prepare(lease.orderId());
                boolean ready = jdbc.sql("SELECT status='READY' FROM tomato.orders WHERE id=? FOR UPDATE")
                        .param(lease.orderId()).query(Boolean.class).single();
                lockCurrent(lease);
                if (!ready) {
                    finish(lease, "status='CANCELLED'");
                    return false;
                }
                switch (processor.process(lease.orderId())) {
                    case COMPLETED -> finish(lease, "status='DONE', last_error=NULL");
                    case UNAVAILABLE -> {
                        tx.setRollbackOnly();
                        return true;
                    }
                }
                return false;
            });
        } catch (LeaseLost ignored) {
            // The entire business transaction has rolled back.
            return;
        } catch (RuntimeException failure) {
            log.warn("Dispatch job {} rolled back ({})", lease.id(), failure.getClass().getSimpleName());
            fail(lease);
            return;
        }
        if (unavailable) {
            reschedule(lease);
        }
    }

    void reschedule(Lease lease) {
        retry(lease, "status='QUEUED', available_at=clock_timestamp()+interval '2 seconds'");
    }

    void fail(Lease lease) {
        retry(lease, """
                failures=failures+1, last_error='PROCESSING_FAILED',
                status=CASE WHEN failures+1 >= max_failures THEN 'FAILED' ELSE 'QUEUED' END,
                available_at=clock_timestamp() + interval '1 second' *
                    least(60.0, power(2.0, least(failures, 6)) * (1 + random() * 0.25))
                """);
    }

    private void retry(Lease lease, String changes) {
        try {
            transaction.executeWithoutResult(tx -> {
                lockCurrent(lease);
                finish(lease, changes);
            });
        } catch (LeaseLost ignored) {
            // Cancellation, expiry or another owner won during rollback.
        }
    }

    private void lockCurrent(Lease lease) {
        // Evaluate the deadline after any wait for the job lock.
        boolean current = jdbc.sql("""
                WITH locked AS MATERIALIZED (
                    SELECT status,lease_token,lease_until FROM tomato.dispatch_jobs
                    WHERE id=? AND order_id=? FOR UPDATE
                )
                SELECT 1 FROM locked WHERE status='LEASED' AND lease_token=? AND lease_until>clock_timestamp()
                """).params(lease.id(), lease.orderId(), lease.token()).query(Integer.class).optional().isPresent();
        if (!current) {
            throw new LeaseLost();
        }
    }

    private void finish(Lease lease, String changes) {
        int rows = jdbc.sql("""
                UPDATE tomato.dispatch_jobs SET %s,
                    worker_id=NULL,lease_token=NULL,lease_until=NULL,updated_at=clock_timestamp()
                WHERE id=? AND status='LEASED' AND lease_token=? AND lease_until>clock_timestamp()
                """.formatted(changes)).params(lease.id(), lease.token()).update();
        if (rows != 1) {
            throw new LeaseLost();
        }
    }

    private static final class LeaseLost extends RuntimeException {}
}
