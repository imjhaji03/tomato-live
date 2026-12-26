package com.tomato.live.dispatch;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.tomato.live.auth.AuthenticatedActor;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestPropertySource(properties = {
        "tomato.location.surge-enabled=true", "tomato.location.batching-enabled=true"
})
class SurgeIntegrationTest extends OfferFixture {
    private void unavailable() {
        jdbc.sql("UPDATE tomato.riders SET available=false WHERE actor_id=?").param(rider.id()).update();
    }

    private void process() {
        queue.process(queue.claim("worker").orElseThrow(), reservations);
    }

    private double radius(UUID offer) {
        return jdbc.sql("SELECT search_radius_meters FROM tomato.delivery_offers WHERE id=?")
                .param(offer).query(Double.class).single();
    }

    private UUID allocatedRider(UUID offer) {
        return jdbc.sql("SELECT rider_id FROM tomato.delivery_offers WHERE id=?")
                .param(offer).query(UUID.class).single();
    }

    private void acceptAs(AuthenticatedActor owner, UUID offer) {
        ok(send(owner, path(owner) + "/" + offer + "/accept", ""));
    }

    @Test
    void normalPressureUsesNormalRadiusAndCountsSlotsNotRiders() {
        jdbc.sql("UPDATE tomato.riders SET capacity=3 WHERE actor_id=?").param(rider.id()).update();
        rider(77.06, 1);
        UUID first = ready();
        ready();
        ready();
        UUID offer = dispatch(first);
        assertThat(radius(offer)).isEqualTo(5000);
        assertThat(allocatedRider(offer)).isEqualTo(rider.id());
    }

    @Test
    void lowDemandDoesNotReachDistantRider() {
        unavailable();
        rider(77.06, 1);
        ready();
        ready();
        process();
        assertThat(count("delivery_offers")).isZero();
        assertThat(count("dispatch_jobs WHERE status='QUEUED' AND failures=0")).isEqualTo(2);
    }

    @Test
    void pressureExpandsAndAcceptanceHonorsImmutableRecordedRadiusAfterDemandDrops() {
        unavailable();
        var distant = rider(77.06, 1);
        UUID first = ready();
        UUID second = ready();
        UUID third = ready();
        UUID offer = dispatch(first);
        assertThat(allocatedRider(offer)).isEqualTo(distant.id());
        assertThat(radius(offer)).isEqualTo(8000);
        assertThat(jdbc.sql("SELECT reservation_distance_meters FROM tomato.delivery_offers WHERE id=?")
                .param(offer).query(Double.class).single()).isBetween(5000.0, 8000.0);
        assertThatThrownBy(() -> jdbc.sql("UPDATE tomato.delivery_offers SET search_radius_meters=9000 WHERE id=?")
                .param(offer).update()).isInstanceOf(DataIntegrityViolationException.class);
        ok(change(customer, second, "CANCELLED"));
        ok(change(customer, third, "CANCELLED"));
        acceptAs(distant, offer);
        assertThat(count("delivery_assignments")).isOne();
    }

    @Test
    void outsideMaximumAndOfflineRidersAreExcluded() {
        unavailable();
        var offline = rider(77.055, 1);
        jdbc.sql("UPDATE tomato.rider_locations SET received_at=now()-interval '60 seconds' WHERE rider_id=?")
                .param(offline.id()).update();
        rider(77.09, 1);
        var disabled = rider(77.06, 1);
        jdbc.sql("UPDATE tomato.actors SET enabled=false WHERE id=?").param(disabled.id()).update();
        ready();
        ready();
        ready();
        process();
        assertThat(count("delivery_offers")).isZero();
    }

    @Test
    void occupiedLocalSlotsCreatePressureAndIncompatibleDistantRiderIsSkipped() {
        UUID local = dispatch(ready());
        assertThat(radius(local)).isEqualTo(5000);
        var loaded = rider(77.055, 2);
        // Three orders need assignment. The nearer local rider has no remaining slot.
        UUID first = ready(customer, 77, 78.02);
        UUID second = ready();
        UUID third = ready();
        UUID offer = dispatch(first);
        assertThat(allocatedRider(offer)).isEqualTo(loaded.id());
        assertThat(radius(offer)).isEqualTo(8000);
        // Restore the pressure while the distant rider is loaded with incompatible cargo.
        ready();
        var farther = rider(77.065, 1);
        UUID next = dispatch(second);
        assertThat(allocatedRider(next)).isEqualTo(farther.id());
        assertThat(radius(next)).isEqualTo(8000);
        assertThat(count("delivery_offers WHERE rider_id='" + loaded.id() + "'")).isOne();
    }

    @Test
    void parallelSurgeAttemptsCannotOverbook() throws Exception {
        unavailable();
        rider(77.06, 1);
        ready();
        ready();
        ready();
        var barrier = new CyclicBarrier(2);
        DispatchProcessor.Planner planner = order -> {
            var prepared = reservations.prepare(order);
            try {
                barrier.await(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            return prepared;
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var workers = List.of("a", "b").stream().map(name -> pool.submit(() ->
                    queue.process(queue.claim(name).orElseThrow(), planner))).toList();
            for (var worker : workers) {
                worker.get(10, TimeUnit.SECONDS);
            }
        }
        assertThat(count("delivery_offers WHERE search_radius_meters=8000")).isOne();
        assertThat(count("dispatch_jobs WHERE status='QUEUED' AND failures=0")).isEqualTo(2);
    }

    @Test
    void legacyPendingOfferRetainsNormalRadiusFallback() {
        var order = ready();
        UUID legacy = jdbc.sql("""
                INSERT INTO tomato.delivery_offers(order_id,rider_id,slot_no,attempt)
                VALUES (?,?,1,1) RETURNING id
                """).params(order, rider.id()).query(UUID.class).single();
        jdbc.sql("UPDATE tomato.rider_locations SET position=tomato.geo_point(77.06,23) WHERE rider_id=?")
                .param(rider.id()).update();
        assertThat(accept(legacy).join().statusCode()).isEqualTo(409);
        jdbc.sql("UPDATE tomato.rider_locations SET position=tomato.geo_point(77.01,23) WHERE rider_id=?")
                .param(rider.id()).update();
        ok(accept(legacy));
    }
}
