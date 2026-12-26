package com.tomato.live.database;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

import static org.assertj.core.api.Assertions.assertThat;

class DatabaseConcurrencyTest extends DatabaseFixture {
    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("Racers did not reach the barrier", e);
        }
    }

    private <T> List<T> race(IntFunction<T> operation, String expectedConflict) throws Exception {
        var start = new CyclicBarrier(2);
        Set<Integer> sessions = ConcurrentHashMap.newKeySet();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var futures = List.of(0, 1).stream().map(i -> pool.submit(() -> {
                try {
                    return tx.execute(t -> {
                        sessions.add(sql.queryForObject("SELECT pg_backend_pid()", Integer.class));
                        await(start);
                        return operation.apply(i);
                    });
                } catch (DataAccessException failure) {
                    if (expectedConflict == null) {
                        throw failure;
                    }
                    checkViolation(failure, "23505", expectedConflict);
                    return null;
                }
            })).toList();
            var first = futures.get(0).get(30, TimeUnit.SECONDS);
            var second = futures.get(1).get(30, TimeUnit.SECONDS);
            assertThat(sessions).hasSize(2);
            return java.util.Arrays.asList(first, second);
        } finally {
            pool.shutdownNow();
        }
    }

    private void contend(String constraint, IntFunction<UUID> insert) throws Exception {
        var results = race(insert, constraint);
        assertThat(results).filteredOn(java.util.Objects::nonNull).hasSize(1);
    }

    @Test
    void lastSlotHasOnlyOneWinner() throws Exception {
        var rider = rider(1);
        var orders = List.of(ready(), ready());
        contend("one_occupant_per_slot", i -> offer(orders.get(i), rider, 1));
        assertThat(count("delivery_offers")).isOne();
    }

    @Test
    void competingOffersCannotAssignDifferentRiders() throws Exception {
        var order = ready();
        var riders = List.of(rider(1), rider(1));
        contend("one_offer_or_assignment", i -> offer(order, riders.get(i), 1));
        accept(id("SELECT id FROM delivery_offers WHERE order_id=?", order));
        assertThat(count("delivery_assignments")).isOne();
    }

    @Test
    void identicalOrderCreationCommitsOnce() throws Exception {
        contend("order_customer_key", i -> order(customer, "race", "PLACED", "10"));
        assertThat(count("orders")).isOne();
    }

    @Test
    void differentEventIdsCannotDoublePay() throws Exception {
        var order = ready();
        contend("one_payment_per_order", i -> {
            payment("event-" + i, order, "500", "APPLIED");
            return order;
        });
        assertThat(count("payment_events")).isOne();
    }

    @Test
    void competingClaimsSkipLockedWorkBeforeEitherCommits() throws Exception {
        UUID first = ready();
        UUID second = ready();
        enqueue(first);
        enqueue(second);
        enqueue(ready());
        sql.update("UPDATE dispatch_jobs SET available_at=now()+interval '1 day' WHERE order_id NOT IN (?,?)",
                first, second);
        var claimed = new CyclicBarrier(2);
        String claim = query("claim");
        var orders = race(i -> {
            var row = sql.queryForMap(claim, "worker-" + i);
            await(claimed);
            return (UUID) row.get("order_id");
        }, null);
        assertThat(orders).containsExactlyInAnyOrder(first, second);
        assertThat(sql.queryForList(claim, "third")).isEmpty();
        assertThat(sql.queryForObject("SELECT count(*) FROM dispatch_jobs WHERE status='LEASED'", Integer.class))
                .isEqualTo(2);
    }
}
