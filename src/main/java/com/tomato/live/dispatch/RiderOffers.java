package com.tomato.live.dispatch;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.auth.AuthenticatedActor.Role;
import com.tomato.live.location.NearestRiders;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class RiderOffers {
    private final JdbcClient jdbc;
    private final OfferEvents events;
    private final NearestRiders nearest;

    private final boolean batching;

    RiderOffers(JdbcClient jdbc, OfferEvents events, NearestRiders nearest,
                @Value("${tomato.location.batching-enabled}") boolean batching) {
        this.batching = batching;
        this.jdbc = jdbc;
        this.events = events;
        this.nearest = nearest;
    }

    public record Offer(@JsonProperty("offer_id") UUID offerId, @JsonProperty("order_id") UUID orderId) {}
    public record Pending(List<Offer> offers) {}
    private record Reservation(UUID order, int slot, Double radiusMeters) {}

    @Transactional
    public Pending pending(AuthenticatedActor actor, UUID rider) {
        authorize(actor, rider);
        return new Pending(jdbc.sql("""
                SELECT id,order_id FROM tomato.delivery_offers
                WHERE rider_id=? AND status='PENDING' AND expires_at>clock_timestamp()
                ORDER BY expires_at,id
                """).param(rider).query((rs, row) ->
                new Offer(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class))).list());
    }

    @Transactional
    public Offer accept(AuthenticatedActor actor, UUID rider, UUID offer) {
        authorize(actor, rider);
        // Immutable identifiers only. Recheck the allocation after locking its parents.
        var reservation = jdbc.sql("SELECT order_id,slot_no,search_radius_meters FROM tomato.delivery_offers WHERE id=? AND rider_id=?")
                .params(offer, rider).query((rs, row) -> new Reservation(rs.getObject(1, UUID.class),
                        rs.getInt(2), rs.getObject(3, Double.class))).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        UUID order = reservation.order();
        String state = jdbc.sql("SELECT status FROM tomato.orders WHERE id=? FOR UPDATE")
                .param(order).query(String.class).single();
        if (!state.equals("READY") && !state.equals("PICKED_UP")) {
            throw conflict();
        }
        boolean available = jdbc.sql("SELECT available FROM tomato.riders WHERE actor_id=? FOR UPDATE")
                .param(rider).query(Boolean.class).single();
        jdbc.sql("SELECT slot_no FROM tomato.rider_slots WHERE rider_id=? AND slot_no=? FOR UPDATE")
                .params(rider, reservation.slot()).query(Integer.class).optional().orElseThrow(RiderOffers::conflict);
        String status = jdbc.sql("""
                SELECT status FROM tomato.delivery_offers
                WHERE id=? AND order_id=? AND rider_id=? AND slot_no=? AND released_at IS NULL FOR UPDATE
                """).params(offer, order, rider, reservation.slot()).query(String.class).optional()
                .orElseThrow(RiderOffers::conflict);
        if (status.equals("ACCEPTED")) {
            return new Offer(offer, order);
        }
        if (!state.equals("READY") || !status.equals("PENDING") || !available
                || nearest.reachableDistance(rider, order, reservation.radiusMeters()).isEmpty()) {
            throw conflict();
        }
        int changed = jdbc.sql("""
                WITH instant AS MATERIALIZED (SELECT clock_timestamp() AS t)
                UPDATE tomato.delivery_offers SET status='ACCEPTED',accepted_at=t FROM instant
                WHERE id=? AND status='PENDING' AND offered_at<=t AND t<expires_at
                """).param(offer).update();
        if (changed != 1) {
            throw conflict();
        }
        events.accepted(offer);
        return new Offer(offer, order);
    }

    @Transactional
    public RoutePlanner.Route route(AuthenticatedActor actor, UUID rider) {
        authorize(actor, rider);
        return jdbc.sql("""
                SELECT o.id,o.status,
                    public.ST_Y(o.pickup::public.geometry) lat0, public.ST_X(o.pickup::public.geometry) lng0,
                    public.ST_Y(o.destination::public.geometry) lat1, public.ST_X(o.destination::public.geometry) lng1,
                    public.ST_Y(b.pickup::public.geometry) lat2, public.ST_X(b.pickup::public.geometry) lng2,
                    public.ST_Y(b.destination::public.geometry) lat3, public.ST_X(b.destination::public.geometry) lng3,
                """ + RoutePlanner.MATRIX + """
                FROM tomato.delivery_assignments a JOIN tomato.orders o ON o.id=a.order_id
                LEFT JOIN tomato.rider_locations l ON l.rider_id=a.rider_id
                """ + RoutePlanner.PEER + """
                WHERE a.rider_id=:rider AND a.released_at IS NULL
                ORDER BY a.assigned_at,a.order_id LIMIT 1
                """).param("rider", rider).param("batching", batching)
                .query((rs, row) -> RoutePlanner.route(rs)).optional().orElse(new RoutePlanner.Route(List.of()));
    }

    private void authorize(AuthenticatedActor actor, UUID rider) {
        if (actor.role() != Role.RIDER || !actor.owns(rider)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        if (jdbc.sql("SELECT id FROM tomato.actors WHERE id=? AND role='RIDER' AND enabled FOR SHARE")
                .param(rider).query(UUID.class).optional().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT);
    }
}
