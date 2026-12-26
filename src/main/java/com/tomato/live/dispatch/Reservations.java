package com.tomato.live.dispatch;

import java.util.Optional;
import java.util.UUID;

import com.tomato.live.location.NearestRiders;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import static com.tomato.live.dispatch.DispatchProcessor.Result.*;

@Service
final class Reservations implements DispatchProcessor.Planner {
    private final JdbcClient jdbc;
    private final NearestRiders nearest;
    private final OfferEvents events;
    private final int timeout;

    Reservations(JdbcClient jdbc, NearestRiders nearest, OfferEvents events,
                 @Value("${tomato.dispatch.offer-timeout-seconds}") int timeout) {
        if (timeout <= 0) {
            throw new IllegalArgumentException("Offer timeout must be positive");
        }
        this.jdbc = jdbc;
        this.nearest = nearest;
        this.events = events;
        this.timeout = timeout;
    }

    @Override
    public DispatchProcessor prepare(UUID order) {
        // Never acquire a second rider in distance order. A lost race triggers fresh discovery.
        int cooldown = Math.min(10, Math.ceilDiv(timeout, 3));
        var rider = nearest.forDispatch(order, cooldown)
                .flatMap(candidate -> jdbc.sql("""
                        SELECT id FROM tomato.actors WHERE id=? AND role='RIDER' AND enabled FOR SHARE SKIP LOCKED
                        """).param(candidate.riderId()).query(UUID.class).optional().map(id -> candidate));
        return lockedOrder -> reserve(lockedOrder, rider);
    }

    private DispatchProcessor.Result reserve(UUID order, Optional<NearestRiders.DispatchCandidate> candidate) {
        if (jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM tomato.delivery_offers
                              WHERE order_id=? AND status IN ('PENDING','ACCEPTED'))
                """).param(order).query(Boolean.class).single()) {
            return COMPLETED;
        }
        if (!jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM tomato.payment_events p JOIN tomato.orders o ON o.id=p.order_id
                              WHERE o.id=? AND p.outcome='APPLIED' AND p.amount=o.total)
                """).param(order).query(Boolean.class).single()) {
            throw new IllegalStateException("READY order lacks applied payment");
        }
        if (candidate.isEmpty()) {
            return UNAVAILABLE;
        }
        UUID rider = candidate.get().riderId();
        double radius = candidate.get().radiusMeters();
        if (jdbc.sql("SELECT actor_id FROM tomato.riders WHERE actor_id=? AND available FOR UPDATE")
                .param(rider).query(UUID.class).optional().isEmpty()) {
            return UNAVAILABLE;
        }
        var slot = jdbc.sql("""
                SELECT s.slot_no FROM tomato.rider_slots s WHERE s.rider_id=?
                  AND NOT EXISTS (SELECT 1 FROM tomato.delivery_offers d WHERE d.rider_id=s.rider_id
                                  AND d.slot_no=s.slot_no AND d.released_at IS NULL)
                ORDER BY s.slot_no LIMIT 1 FOR UPDATE OF s SKIP LOCKED
                """).param(rider).query(Integer.class).optional();
        if (slot.isEmpty() || !nearest.compatible(rider, order)) {
            return UNAVAILABLE;
        }
        var distance = nearest.reachableDistance(rider, order, radius);
        if (distance.isEmpty() || distance.get() > radius) {
            return UNAVAILABLE;
        }
        var offer = jdbc.sql("""
                WITH instant AS MATERIALIZED (SELECT clock_timestamp() AS t)
                INSERT INTO tomato.delivery_offers(order_id,rider_id,slot_no,attempt,offered_at,expires_at,
                                                   search_radius_meters,reservation_distance_meters)
                SELECT ?,?,?, (SELECT coalesce(max(attempt),0)+1 FROM tomato.delivery_offers WHERE order_id=?),
                       t, t+make_interval(secs => ?), ?, ? FROM instant
                ON CONFLICT DO NOTHING RETURNING id
                """).params(order, rider, slot.get(), order, timeout, radius, distance.get()).query(UUID.class).optional();
        if (offer.isEmpty()) {
            return UNAVAILABLE;
        }
        events.created(offer.get());
        return COMPLETED;
    }
}
