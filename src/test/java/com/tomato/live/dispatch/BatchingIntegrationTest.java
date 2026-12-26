package com.tomato.live.dispatch;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.tomato.live.auth.AuthenticatedActor.Role;
import com.tomato.live.tracking.EtaService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "tomato.location.batching-enabled=true")
class BatchingIntegrationTest extends OfferFixture {
    @Autowired EtaService eta;

    private String routePath() {
        return "riders/" + rider.id() + "/route";
    }

    private JsonNode stops() {
        return ok(send(rider, routePath(), null)).get("stops");
    }

    private void capacity(int size) {
        jdbc.sql("UPDATE tomato.riders SET capacity=?").param(size).update();
    }

    @Test
    void sharedRouteTracksOnlyOwnDeliveryAndReplansAfterEachStop() {
        capacity(2);
        var other = actor(Role.CUSTOMER);
        UUID first = ready();
        UUID pending = dispatch(first);
        UUID second = ready(other, 77.0005, 77.997);
        ok(accept(dispatch(second)));
        assertThat(stops().size()).isEqualTo(2);
        long direct = eta.forCustomer(other, second).orElseThrow().etaSeconds();
        ok(accept(pending));
        var snapshot = eta.forCustomer(other, second).orElseThrow();
        assertThat(snapshot.etaSeconds()).isGreaterThan(direct);
        assertThat(json.writeValueAsString(snapshot)).doesNotContain(first.toString(), customer.id().toString());
        assertThat(eta.forCustomer(customer, second)).isEmpty();
        assertThat(send(customer, routePath(), null).join().statusCode()).isEqualTo(403);
        assertThat(send(rider(77.03, 1), routePath(), null).join().statusCode()).isEqualTo(403);
        var route = stops();
        assertThat(route.size()).isEqualTo(4);
        assertThat(route.at("/0/order_id").asString()).isEqualTo(second.toString());
        assertThat(route.at("/1/order_id").asString()).isEqualTo(first.toString());
        assertThat(route.at("/2/order_id").asString()).isEqualTo(second.toString());
        assertThat(route.at("/3/order_id").asString()).isEqualTo(first.toString());
        for (int i = 0; i < 4; i++) {
            assertThat(route.get(i).get("type").asString()).isEqualTo(i < 2 ? "PICKUP" : "DELIVERY");
        }
        ok(change(rider, second, "PICKED_UP"));
        assertThat(stops().size()).isEqualTo(3);
        ok(change(rider, first, "PICKED_UP"));
        assertThat(stops().size()).isEqualTo(2);
        ok(change(rider, second, "DELIVERED"));
        assertThat(stops().size()).isOne();
        assertThat(stops().at("/0/order_id").asString()).isEqualTo(first.toString());
        ok(change(rider, first, "DELIVERED"));
        assertThat(stops().size()).isZero();
    }

    @Test
    void cancellationDropsOnlyOneOrder() {
        capacity(2);
        var first = ready();
        ok(accept(dispatch(first)));
        ok(accept(dispatch(ready())));
        ok(change(customer, first, "CANCELLED"));
        assertThat(stops().size()).isEqualTo(2);
        assertThat(stops().toString()).doesNotContain(first.toString());
        assertThat(count("delivery_offers WHERE released_at IS NULL")).isOne();
    }

    @Test
    void incompatiblePickupDestinationAndDetourSkipNearestLoadedRider() {
        capacity(3);
        dispatch(ready());
        var farther = rider(77.02, 1);
        var offer = dispatch(ready(customer, 77.002, 78));
        assertThat(ok(send(farther, path(farther), null)).at("/offers/0/offer_id").asString())
                .isEqualTo(offer.toString());
        for (double destination : List.of(78.02, 78.008)) {
            ready(customer, 77, destination);
            queue.process(queue.claim("worker").orElseThrow(), reservations);
        }
        assertThat(count("delivery_offers")).isEqualTo(2);
        assertThat(count("dispatch_jobs WHERE status='QUEUED' AND failures=0")).isEqualTo(2);
    }

    @Test
    void capacityOneStillExcludesSecondOrder() {
        dispatch(ready());
        ready();
        queue.process(queue.claim("worker").orElseThrow(), reservations);
        assertThat(count("delivery_offers")).isOne();
    }

    @Test
    void pickupBetweenPlanningAndLockPreventsJoining() {
        capacity(2);
        var first = ready();
        ok(accept(dispatch(first)));
        ready();
        queue.process(queue.claim("worker").orElseThrow(), id -> {
            var planned = reservations.prepare(id);
            ok(change(rider, first, "PICKED_UP"));
            return planned;
        });
        assertThat(count("dispatch_jobs WHERE status='QUEUED' AND failures=0")).isOne();
        assertThat(count("delivery_offers")).isOne();
    }

    @Test
    void simultaneousJoinersCannotCreateTripleEvenWithThreeSlots() throws Exception {
        capacity(3);
        dispatch(ready());
        ready();
        ready();
        race();
        assertThat(count("delivery_offers")).isEqualTo(2);
    }

    @Test
    void simultaneousIncompatibleReservationsRecheckUnderLock() throws Exception {
        capacity(2);
        ready();
        ready(customer, 77.01, 78);
        race();
        assertThat(count("delivery_offers")).isOne();
    }

    private void race() throws Exception {
        var barrier = new CyclicBarrier(2);
        DispatchProcessor.Planner planner = id -> {
            var planned = reservations.prepare(id);
            try {
                barrier.await(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            return planned;
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var workers = List.of("a","b").stream().map(name -> pool.submit(() ->
                    queue.process(queue.claim(name).orElseThrow(), planner))).toList();
            for (var worker : workers) {
                worker.get(10, TimeUnit.SECONDS);
            }
        }
        assertThat(count("dispatch_jobs WHERE status='QUEUED' AND failures=0")).isOne();
    }
}
