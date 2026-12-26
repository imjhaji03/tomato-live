package com.tomato.live.dispatch;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.tomato.live.order.OrderStatus;
import com.tomato.live.order.Orders;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.support.TestPropertySourceUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@TestPropertySource(properties = "tomato.dispatch.offer-timeout-seconds=2")
class OfferExpirationIntegrationTest extends OfferFixture {
    @Autowired OfferExpiration expiration;
    @Autowired RiderOffers offers;
    @Autowired Orders orders;

    private AnnotationConfigApplicationContext workers() {
        var context = new AnnotationConfigApplicationContext();
        TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context, "tomato.dispatch.enabled=true",
                "tomato.dispatch.poll-ms=50", "tomato.dispatch.workers=2",
                "tomato.dispatch.expiry-poll-ms=50", "tomato.dispatch.expiry-batch-size=4");
        context.registerBean(DispatchQueue.class, () -> queue);
        context.registerBean(DispatchProcessor.Planner.class, () -> reservations);
        context.registerBean(OfferExpiration.class, () -> expiration);
        context.register(DispatchWorker.class, OfferExpirationWorker.class);
        context.refresh();
        return context;
    }

    private UUID pending(UUID order) {
        return jdbc.sql("SELECT id FROM tomato.delivery_offers WHERE order_id=? AND status='PENDING'")
                .param(order).query(UUID.class).single();
    }

    // Persist a due reservation without sleeping through every fixture's timeout.
    private OfferExpiration.Due overdue() {
        UUID order = ready();
        jdbc.sql("UPDATE tomato.dispatch_jobs SET status='DONE' WHERE order_id=?").param(order).update();
        jdbc.sql("""
                INSERT INTO tomato.delivery_offers(order_id,rider_id,slot_no,attempt,offered_at,expires_at)
                VALUES (?,?,1,1,now()-interval '3 seconds',now()-interval '1 second')
                """).params(order, rider.id()).update();
        return expiration.due(null, 1).getFirst();
    }

    private void runNext() {
        queue.process(queue.claim("retry").orElseThrow(), reservations);
    }

    @Test
    void workerRestartRecoversPersistedDeadlineAndReassignsToNextNearest() {
        var second = rider(77.002, 1);
        rider(77.003, 1);
        UUID order;
        UUID original;
        try (var ignored = workers()) {
            order = ready();
            await().atMost(Duration.ofSeconds(5)).until(() -> count("delivery_offers") == 1);
            original = pending(order);
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> !expiration.due(null, 1).isEmpty());
        assertThat(count("delivery_offers WHERE status='PENDING'")).isOne();
        try (var ignored = workers()) {
            await().atMost(Duration.ofSeconds(5)).until(() -> count("delivery_offers WHERE attempt=2") == 1);
        }
        assertThat(count("delivery_offers WHERE status='EXPIRED' AND release_reason='EXPIRED' "
                + "AND released_at>=expires_at AND active_slot IS NULL")).isOne();
        assertThat(count("outbox WHERE event_type='OfferExpired' AND aggregate_version=2")).isOne();
        assertThat(count("dispatch_jobs WHERE status='DONE' AND failures=0")).isEqualTo(2);
        assertThat(accept(original).join().statusCode()).isEqualTo(409);
        ok(send(second, path(second) + "/" + pending(order) + "/accept", ""));
        UUID otherOrder = ready();
        dispatch(otherOrder);
        assertThat(jdbc.sql("SELECT rider_id FROM tomato.delivery_offers WHERE order_id=?")
                .param(otherOrder).query(UUID.class).single()).isEqualTo(rider.id());
    }

    @Test
    void loneRiderHasCooldownThenReceivesNewOfferWithoutSpendingFailureBudget() {
        var due = overdue();
        assertThat(expiration.expire(due)).isTrue();
        runNext();
        assertThat(count("dispatch_jobs WHERE status='QUEUED' AND failures=0 AND attempts=1")).isOne();
        try (var ignored = workers()) {
            await().atMost(Duration.ofSeconds(6)).until(() -> count("delivery_offers WHERE attempt=2") == 1);
        }
        assertThat(pending(due.order())).isNotEqualTo(due.offer());
        assertThat(accept(due.offer()).join().statusCode()).isEqualTo(409);
        ok(accept(pending(due.order())));
        assertThat(count("dispatch_jobs WHERE failures>0")).isZero();
    }

    @Test
    void newlyArrivedUntriedRiderBeatsCloserRetryAfterCooldown() {
        var due = overdue();
        expiration.expire(due);
        runNext();
        var arrived = rider(77.004, 1);
        await().atMost(Duration.ofSeconds(5)).until(() ->
                count("dispatch_jobs WHERE status='QUEUED' AND available_at<=clock_timestamp()") == 1);
        runNext();
        assertThat(jdbc.sql("SELECT rider_id FROM tomato.delivery_offers WHERE attempt=2")
                .query(UUID.class).single()).isEqualTo(arrived.id());
    }

    @Test
    void acceptanceBeforeDeadlineWinsEvenWhenCommitIsDelayedPastExpiry() {
        UUID order = ready();
        UUID offer = dispatch(order);
        var stale = tx.execute(t -> {
            offers.accept(rider, rider.id(), offer);
            // Another connection can still discover the uncommitted acceptance as PENDING.
            return CompletableFuture.supplyAsync(() -> {
                await().atMost(Duration.ofSeconds(5)).until(() -> !expiration.due(null, 1).isEmpty());
                var due = expiration.due(null, 1).getFirst();
                assertThat(expiration.expire(due)).isFalse();
                return due;
            }).orTimeout(8, TimeUnit.SECONDS).join();
        });
        assertThat(expiration.expire(stale)).isFalse();
        assertThat(count("delivery_assignments WHERE released_at IS NULL")).isOne();
        assertThat(count("dispatch_jobs")).isOne();
        assertThat(count("outbox WHERE event_type='OfferExpired'")).isZero();
    }

    @Test
    void overdueAcceptanceLosesDuringExpiration() throws Exception {
        var due = overdue();
        var call = accept(due.offer());
        await().atMost(Duration.ofSeconds(5)).until(() -> expiration.expire(due));
        assertThat(call.get(8, TimeUnit.SECONDS).statusCode()).isEqualTo(409);
        assertThat(count("delivery_assignments")).isZero();
    }

    @Test
    void cancellationHoldingOrderLockPreventsRedispatch() {
        var due = overdue();
        tx.executeWithoutResult(t -> {
            orders.change(customer, due.order(), OrderStatus.CANCELLED, null);
            assertThat(CompletableFuture.supplyAsync(() -> expiration.expire(due))
                    .orTimeout(5, TimeUnit.SECONDS).join()).isFalse();
        });
        assertThat(expiration.expire(due)).isFalse();
        assertThat(count("delivery_offers WHERE status='CANCELLED'")).isOne();
        assertThat(count("dispatch_jobs WHERE status IN ('QUEUED','LEASED')")).isZero();
        assertThat(count("outbox WHERE event_type='OfferExpired'")).isZero();
    }

    @Test
    void cancellationAfterExpiryCancelsTheReplacementJob() {
        var due = overdue();
        assertThat(expiration.expire(due)).isTrue();
        ok(change(customer, due.order(), "CANCELLED"));
        assertThat(expiration.expire(due)).isFalse();
        assertThat(count("dispatch_jobs WHERE status='CANCELLED'")).isOne();
        assertThat(queue.claim("worker")).isEmpty();
    }

    @Test
    void competingExpirationsReleaseAndRequeueOnlyOnce() throws Exception {
        var due = overdue();
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var tasks = List.of(1, 2).stream().map(i -> pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return expiration.expire(due);
            })).toList();
            assertThat(List.of(tasks.getFirst().get(6, TimeUnit.SECONDS), tasks.getLast().get(6, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(count("dispatch_jobs WHERE status='QUEUED'")).isOne();
        assertThat(count("delivery_offers WHERE release_reason='EXPIRED'")).isOne();
        assertThat(count("outbox WHERE event_type='OfferExpired'")).isOne();
    }

    @Test
    void boundedPollMovesPastLockedOrderThenRetriesItWithoutDuplicatingQueuedWork() {
        var first = overdue();
        var other = rider(77.003, 1);
        UUID second = ready();
        jdbc.sql("""
                INSERT INTO tomato.delivery_offers(order_id,rider_id,slot_no,attempt,offered_at,expires_at)
                VALUES (?,?,1,1,now()-interval '2 seconds',now()-interval '100 milliseconds')
                """).params(second, other.id()).update();
        UUID queued = jdbc.sql("SELECT id FROM tomato.dispatch_jobs WHERE order_id=?")
                .param(second).query(UUID.class).single();
        var worker = new OfferExpirationWorker(expiration, 1, 50);
        tx.executeWithoutResult(t -> {
            jdbc.sql("SELECT id FROM tomato.orders WHERE id=? FOR UPDATE")
                    .param(first.order()).query(UUID.class).single();
            worker.poll();
            assertThat(count("delivery_offers WHERE status='EXPIRED'")).isZero();
            worker.poll();
            assertThat(count("delivery_offers WHERE status='EXPIRED'")).isOne();
            assertThat(jdbc.sql("SELECT id FROM tomato.dispatch_jobs WHERE order_id=? AND status='QUEUED'")
                    .param(second).query(UUID.class).single()).isEqualTo(queued);
        });
        worker.poll(); // End of the scan, wrap to the oldest deadline.
        worker.poll();
        assertThat(count("delivery_offers WHERE status='EXPIRED'")).isEqualTo(2);
        assertThat(count("dispatch_jobs WHERE status='QUEUED'")).isEqualTo(2);
        assertThat(count("outbox WHERE event_type='OfferExpired'")).isEqualTo(2);
    }

    @Test
    void existingLeaseSurvivesExpirationAndCanComplete() {
        var due = overdue();
        jdbc.sql("INSERT INTO tomato.dispatch_jobs(order_id) VALUES (?)").param(due.order()).update();
        var lease = queue.claim("owner").orElseThrow();
        assertThat(expiration.expire(due)).isTrue();
        assertThat(count("dispatch_jobs")).isEqualTo(2);
        assertThat(jdbc.sql("SELECT lease_token FROM tomato.dispatch_jobs WHERE status='LEASED'")
                .query(UUID.class).single()).isEqualTo(lease.token());
        rider(77.003, 1);
        queue.process(lease, reservations);
        assertThat(count("dispatch_jobs WHERE status='DONE'")).isEqualTo(2);
        assertThat(count("delivery_offers WHERE status='PENDING'")).isOne();
    }

    @Test
    void outboxFailureRollsBackReleaseAndRequeueThenScanCanRecover() {
        var due = overdue();
        jdbc.sql("""
                ALTER TABLE tomato.outbox ADD CONSTRAINT reject_expiry CHECK (event_type<>'OfferExpired') NOT VALID
                """).update();
        try {
            assertThatThrownBy(() -> expiration.expire(due)).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(count("delivery_offers WHERE status='PENDING' AND active_slot=1")).isOne();
            assertThat(count("dispatch_jobs")).isOne();
            assertThat(count("outbox WHERE event_type='OfferExpired'")).isZero();
        } finally {
            jdbc.sql("ALTER TABLE tomato.outbox DROP CONSTRAINT reject_expiry").update();
        }
        assertThat(expiration.expire(expiration.due(null, 1).getFirst())).isTrue();
    }
}
