package com.tomato.live.dispatch;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.context.support.TestPropertySourceUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class OfferIntegrationTest extends OfferFixture {
    @Test
    void surgeDisabledKeepsNormalRadiusUnderPressure() {
        jdbc.sql("UPDATE tomato.riders SET available=false").update();
        rider(77.06, 1);
        ready();
        ready();
        ready();
        queue.process(queue.claim("worker").orElseThrow(), reservations);
        assertThat(count("delivery_offers")).isZero();
    }

    @Test
    void realSchedulerOffersNearestEligibleAndOnlyListsForOwner() {
        var farther = rider(77.02, 1);
        var offline = rider(77, 1);
        var unavailable = rider(77, 1);
        var disabled = rider(77, 1);
        jdbc.sql("UPDATE tomato.rider_locations SET received_at=now()-interval '60 seconds' WHERE rider_id=?")
                .param(offline.id()).update();
        jdbc.sql("UPDATE tomato.riders SET available=false WHERE actor_id=?").param(unavailable.id()).update();
        jdbc.sql("UPDATE tomato.actors SET enabled=false WHERE id=?").param(disabled.id()).update();
        try (var context = new AnnotationConfigApplicationContext()) {
            TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context, "tomato.dispatch.enabled=true",
                    "tomato.dispatch.poll-ms=50", "tomato.dispatch.workers=2");
            context.registerBean(DispatchQueue.class, () -> queue);
            context.registerBean(DispatchProcessor.Planner.class, () -> reservations);
            context.register(DispatchWorker.class);
            context.refresh();
            UUID order = ready();
            await().atMost(Duration.ofSeconds(8)).until(() -> count("dispatch_jobs WHERE status='DONE'") == 1);
            var result = ok(send(rider, path(rider), null));
            assertThat(result.propertyNames()).containsExactly("offers");
            assertThat(result.get("offers").size()).isOne();
            assertThat(result.at("/offers/0").propertyNames()).containsExactlyInAnyOrder("offer_id", "order_id");
            assertThat(result.at("/offers/0/order_id").asString()).isEqualTo(order.toString());
            UUID offer = UUID.fromString(result.at("/offers/0/offer_id").asString());
            assertThat(count("delivery_offers WHERE expires_at-offered_at=interval '30 seconds'")).isOne();
            assertThat(count("outbox WHERE aggregate_type='OFFER' AND aggregate_version=1")).isOne();
            assertThat(ok(send(farther, path(farther), null)).get("offers").size()).isZero();
            assertThat(send(farther, path(rider), null).join().statusCode()).isEqualTo(403);
            assertThat(send(farther, path(rider) + "/" + offer + "/accept", "").join().statusCode()).isEqualTo(403);
            assertThat(send(farther, path(farther) + "/" + offer + "/accept", "").join().statusCode()).isEqualTo(404);
            ready();
            await().atMost(Duration.ofSeconds(5)).until(() -> count("delivery_offers") == 2);
            assertThat(ok(send(farther, path(farther), null)).get("offers").size()).isOne();
        }
    }

    @Test
    void acceptKeepsSlotAndReadyThenPickupAndDeliveryReleaseOnce() {
        UUID order = ready();
        UUID offer = dispatch(order);
        assertThat(ok(send(customer, "orders/" + order, null)).has("rider_id")).isFalse();
        var result = ok(accept(offer));
        assertThat(result.get("offer_id").asString()).isEqualTo(offer.toString());
        assertThat(ok(accept(offer))).isEqualTo(result);
        assertThat(ok(send(rider, path(rider), null)).get("offers").size()).isZero();
        var details = ok(send(customer, "orders/" + order, null));
        assertThat(details.get("status").asString()).isEqualTo("READY");
        assertThat(details.get("offer_id").asString()).isEqualTo(offer.toString());
        assertThat(details.get("rider_id").asString()).isEqualTo(rider.id().toString());
        assertThat(count("delivery_assignments WHERE slot_no=1 AND released_at IS NULL")).isOne();
        assertThat(count("outbox WHERE aggregate_type='OFFER' AND aggregate_version=2")).isOne();
        ok(change(rider, order, "PICKED_UP"));
        assertThat(count("delivery_assignments WHERE picked_up_at IS NOT NULL AND released_at IS NULL")).isOne();
        ok(change(rider, order, "DELIVERED"));
        assertThat(count("delivery_assignments WHERE release_reason='DELIVERED'")).isOne();
        assertThat(accept(offer).join().statusCode()).isEqualTo(409);
        dispatch(ready());
    }

    private void lockOrder(UUID order) {
        jdbc.sql("SELECT id FROM tomato.orders WHERE id=? FOR UPDATE").param(order).query(UUID.class).single();
    }

    private void waitForBlocked(int expected) {
        jdbc.sql("SET LOCAL stats_fetch_consistency='none'").update();
        int pid = jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single();
        await().pollInSameThread().atMost(Duration.ofSeconds(5)).until(() -> jdbc.sql("""
                SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock'
                AND pid<>? AND query LIKE '%tomato.orders%FOR UPDATE%'
                """).param(pid).query(Integer.class).single() >= expected);
    }

    @Test
    void concurrentAcceptsSerializeToOneAssignment() {
        UUID order = ready();
        UUID offer = dispatch(order);
        var calls = tx.execute(t -> {
            lockOrder(order);
            var both = List.of(accept(offer), accept(offer));
            waitForBlocked(2);
            return both;
        });
        assertThat(ok(calls.getFirst())).isEqualTo(ok(calls.getLast()));
        assertThat(count("delivery_assignments")).isOne();
        assertThat(count("outbox WHERE event_type='OfferAccepted'")).isOne();
    }

    @Test
    void deadlinePassesDuringOrderLockWaitAndExpiredOfferIsHidden() {
        UUID order = ready();
        UUID offer = jdbc.sql("""
                INSERT INTO tomato.delivery_offers(order_id,rider_id,slot_no,attempt,expires_at)
                VALUES (?,?,1,1,clock_timestamp()+interval '2 seconds') RETURNING id
                """).params(order, rider.id()).query(UUID.class).single();
        var call = tx.execute(t -> {
            lockOrder(order);
            var future = accept(offer);
            waitForBlocked(1);
            assertThat(count("delivery_offers WHERE expires_at>clock_timestamp()")).isOne();
            await().pollInSameThread().atMost(Duration.ofSeconds(4))
                    .until(() -> count("delivery_offers WHERE expires_at<=clock_timestamp()") == 1);
            return future;
        });
        assertThat(call.join().statusCode()).isEqualTo(409);
        assertThat(accept(offer).join().statusCode()).isEqualTo(409);
        assertThat(ok(send(rider, path(rider), null)).get("offers").size()).isZero();
        assertThat(count("delivery_offers WHERE status='PENDING' AND released_at IS NULL")).isOne();
        assertThat(count("delivery_assignments")).isZero();
    }

    @Test
    void disabledBatchingPreservesIndependentSlotDispatch() {
        jdbc.sql("UPDATE tomato.riders SET capacity=2").update();
        var first = ready();
        ok(accept(dispatch(first)));
        ok(change(rider, first, "PICKED_UP"));
        ok(accept(dispatch(ready(customer, 77.01, 79))));
        assertThat(count("delivery_assignments")).isEqualTo(2);
    }

    private void contend(int capacity) throws Exception {
        jdbc.sql("UPDATE tomato.riders SET capacity=?").param(capacity).update();
        var barrier = new CyclicBarrier(3);
        var sessions = java.util.concurrent.ConcurrentHashMap.<Integer>newKeySet();
        DispatchProcessor.Planner synchronizedPlan = order -> {
            var planned = reservations.prepare(order);
            sessions.add(jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single());
            try {
                barrier.await(6, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            return planned;
        };
        for (int i = 0; i < 3; i++) {
            ready();
        }
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(3)) {
            var workers = List.of("a","b","c").stream().map(name -> pool.submit(() ->
                    queue.process(queue.claim(name).orElseThrow(), synchronizedPlan))).toList();
            for (var worker : workers) {
                worker.get(10, TimeUnit.SECONDS);
            }
        }
        assertThat(sessions).hasSize(3);
        assertThat(count("delivery_offers")).isEqualTo(capacity);
        assertThat(count("dispatch_jobs WHERE status='DONE'")).isEqualTo(capacity);
        assertThat(count("dispatch_jobs WHERE status='QUEUED' AND failures=0")).isEqualTo(3 - capacity);
        assertThat(count("outbox WHERE event_type='OfferCreated'")).isEqualTo(capacity);
    }

    @Test
    void threeWorkersCompeteForLastSlot() throws Exception {
        contend(1);
    }

    @Test
    void threeWorkersRespectTwoSlotCapacity() throws Exception {
        contend(2);
    }

    @Test
    void duplicateJobsObserveExistingOfferAndAssignment() {
        UUID order = ready();
        UUID offer = dispatch(order);
        for (int i = 0; i < 2; i++) {
            jdbc.sql("INSERT INTO tomato.dispatch_jobs(order_id) VALUES (?)").param(order).update();
            assertThat(dispatch(order)).isEqualTo(offer);
            ok(accept(offer));
        }
        assertThat(count("delivery_assignments")).isOne();
        assertThat(count("outbox WHERE aggregate_type='OFFER'")).isEqualTo(2);
        assertThat(count("dispatch_jobs WHERE status='DONE'")).isEqualTo(3);
    }

    @Test
    void staleCompletionRollsBackRealOfferAndOutbox() {
        ready();
        var lease = queue.claim("old").orElseThrow();
        queue.process(lease, order -> {
            var planned = reservations.prepare(order);
            return locked -> {
                var result = planned.process(locked);
                assertThat(count("delivery_offers")).isOne();
                assertThat(count("outbox WHERE aggregate_type='OFFER'")).isOne();
                jdbc.sql("UPDATE tomato.dispatch_jobs SET lease_until=clock_timestamp()").update();
                return result;
            };
        });
        assertThat(count("delivery_offers")).isZero();
        assertThat(count("outbox WHERE aggregate_type='OFFER'")).isZero();
        assertThat(count("dispatch_jobs WHERE status='LEASED' AND failures=0")).isOne();
    }

    @Test
    void cancellationCompetesWithAcceptanceAndReleasesTheSlot() {
        UUID order = ready();
        UUID offer = dispatch(order);
        var calls = tx.execute(t -> {
            lockOrder(order);
            var both = List.of(accept(offer), change(customer, order, "CANCELLED"));
            waitForBlocked(2);
            return both;
        });
        assertThat(calls.getFirst().join().statusCode()).isIn(200, 409);
        ok(calls.getLast());
        assertThat(count("delivery_offers WHERE release_reason='CANCELLED'")).isOne();
        assertThat(count("delivery_assignments WHERE released_at IS NULL")).isZero();
        assertThat(accept(offer).join().statusCode()).isEqualTo(409);
    }

    @Test
    void cancellationDuringCandidateDiscoveryFencesWorker() {
        UUID order = ready();
        var lease = queue.claim("worker").orElseThrow();
        queue.process(lease, id -> {
            var planned = reservations.prepare(id);
            ok(change(customer, order, "CANCELLED"));
            return planned;
        });
        assertThat(count("delivery_offers")).isZero();
        assertThat(count("dispatch_jobs WHERE status='CANCELLED'")).isOne();
        assertThat(count("outbox WHERE aggregate_type='OFFER'")).isZero();
    }

    @Test
    void noCandidateReschedulesAndFreshDiscoveryRechecksMovement() {
        UUID order = ready();
        jdbc.sql("UPDATE tomato.riders SET available=false").update();
        queue.process(queue.claim("worker").orElseThrow(), reservations);
        assertThat(count("dispatch_jobs WHERE status='QUEUED' AND failures=0 AND available_at>updated_at")).isOne();
        jdbc.sql("UPDATE tomato.riders SET available=true").update();
        jdbc.sql("UPDATE tomato.dispatch_jobs SET available_at=now()").update();
        queue.process(queue.claim("worker").orElseThrow(), id -> {
            var planned = reservations.prepare(id);
            ok(send(rider, "riders/" + rider.id() + "/location", "{\"lng\":78,\"lat\":23}"));
            return planned;
        });
        assertThat(count("dispatch_jobs WHERE status='QUEUED' AND attempts=2 AND failures=0")).isOne();
        assertThat(count("delivery_offers")).isZero();
        assertThat(ok(send(customer, "orders/" + order, null)).get("status").asString()).isEqualTo("READY");
    }

    @Test
    void previouslyAttemptedRiderIsSkippedAndAttemptIncreases() {
        var next = rider(77.01, 1);
        UUID order = ready();
        jdbc.sql("""
                INSERT INTO tomato.delivery_offers(order_id,rider_id,slot_no,attempt,offered_at,expires_at)
                VALUES (?,?,1,1,now()-interval '40 seconds',now()-interval '10 seconds')
                """).params(order, rider.id()).update();
        jdbc.sql("""
                UPDATE tomato.delivery_offers SET status='EXPIRED',released_at=now(),release_reason='EXPIRED'
                """).update();
        queue.process(queue.claim("worker").orElseThrow(), reservations);
        assertThat(jdbc.sql("SELECT rider_id FROM tomato.delivery_offers WHERE attempt=2 AND status='PENDING'")
                .query(UUID.class).single()).isEqualTo(next.id());
    }

    @Test
    void inconsistentUnpaidReadyFixtureCannotReserve() {
        UUID order = jdbc.sql("""
                INSERT INTO tomato.orders(customer_id,restaurant_id,pickup,destination,total,status,idempotency_key,request_hash)
                VALUES (?,?,tomato.geo_point(77,23),tomato.geo_point(78,23),500,'READY','unpaid',sha256('test'))
                RETURNING id
                """).params(customer.id(), restaurant.id()).query(UUID.class).single();
        jdbc.sql("INSERT INTO tomato.dispatch_jobs(order_id) VALUES (?)").param(order).update();
        queue.process(queue.claim("worker").orElseThrow(), reservations);
        assertThat(count("delivery_offers")).isZero();
        assertThat(count("outbox")).isZero();
        assertThat(count("dispatch_jobs WHERE failures=1 AND status='QUEUED'")).isOne();
    }

    @Test
    void acceptanceAndEventRollbackTogether() {
        UUID order = ready();
        UUID offer = dispatch(order);
        jdbc.sql("""
                ALTER TABLE tomato.outbox ADD CONSTRAINT reject_accept CHECK (event_type<>'OfferAccepted') NOT VALID
                """).update();
        try {
            assertThat(accept(offer).join().statusCode()).isEqualTo(500);
            assertThat(count("delivery_offers WHERE status='PENDING' AND accepted_at IS NULL")).isOne();
        } finally {
            jdbc.sql("ALTER TABLE tomato.outbox DROP CONSTRAINT reject_accept").update();
        }
        ok(accept(offer));
    }
}
