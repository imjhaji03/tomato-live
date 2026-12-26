package com.tomato.live.tracking;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.dispatch.RoutePlanner;
import com.tomato.live.order.OrderStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Authoritative tracking data and remaining-travel estimates from one committed SQL snapshot. */
@Service
public class EtaService {
    private final JdbcClient jdbc;
    private final boolean batching;
    private final int offlineSeconds;
    private final double metersPerSecond;
    private final double roadFactor;

    public EtaService(JdbcClient jdbc,
                      @Value("${tomato.location.batching-enabled}") boolean batching,
                      @Value("${tomato.location.offline-timeout-seconds}") int offlineSeconds,
                      @Value("${tomato.tracking.rider-speed-kmh}") double speedKmh,
                      @Value("${tomato.tracking.road-factor}") double roadFactor) {
        if (offlineSeconds <= 0 || !Double.isFinite(speedKmh) || speedKmh < 1 || speedKmh > 120
                || !Double.isFinite(roadFactor) || roadFactor < 1 || roadFactor > 5) {
            throw new IllegalArgumentException("Invalid tracking ETA configuration");
        }
        this.jdbc = jdbc;
        this.batching = batching;
        this.offlineSeconds = offlineSeconds;
        this.metersPerSecond = speedKmh / 3.6;
        this.roadFactor = roadFactor;
    }

    record OwnedSnapshot(UUID customerId, TrackingSnapshot snapshot) {}

    public Optional<TrackingSnapshot> forCustomer(AuthenticatedActor actor, UUID order) {
        if (actor.role() != AuthenticatedActor.Role.CUSTOMER) {
            return Optional.empty();
        }
        return query(List.of(order), actor.id()).values().stream()
                .map(OwnedSnapshot::snapshot).findFirst();
    }

    Map<UUID, OwnedSnapshot> batch(Collection<UUID> orders) {
        return orders.isEmpty() ? Map.of() : query(orders, null);
    }

    private Map<UUID, OwnedSnapshot> query(Collection<UUID> orders, UUID customer) {
        var statement = jdbc.sql("""
                SELECT o.id,o.customer_id,o.status,a.rider_id,
                       public.ST_Y(l.position::public.geometry) AS lat,
                       public.ST_X(l.position::public.geometry) AS lng,
                       l.received_at,
                       l.received_at > statement_timestamp()-make_interval(secs => :offline) AS fresh,
                       greatest(o.updated_at,a.assigned_at,l.received_at,
                           CASE WHEN l.received_at<=statement_timestamp()-make_interval(secs => :offline)
                                THEN l.received_at+make_interval(secs => :offline) END) AS updated_at,
                """ + RoutePlanner.MATRIX + """
                FROM tomato.orders o
                JOIN tomato.actors c ON c.id=o.customer_id AND c.enabled AND c.role='CUSTOMER'
                LEFT JOIN tomato.delivery_assignments a ON a.order_id=o.id AND a.released_at IS NULL
                     AND o.status IN ('READY','PICKED_UP')
                LEFT JOIN tomato.rider_locations l ON l.rider_id=a.rider_id
                """ + RoutePlanner.PEER + """
                WHERE o.id IN (:orders)
                """ + (customer == null ? "" : " AND o.customer_id=:customer"))
                .param("batching", batching).param("orders", orders).param("offline", offlineSeconds);
        if (customer != null) {
            statement.param("customer", customer);
        }
        return statement.query((rs, row) -> {
            UUID rider = rs.getObject("rider_id", UUID.class);
            var status = OrderStatus.valueOf(rs.getString("status"));
            var received = rs.getObject("received_at", OffsetDateTime.class);
            boolean fresh = rs.getBoolean("fresh");
            String freshness = rider == null ? null : received == null ? "MISSING" : fresh ? "FRESH" : "STALE";
            TrackingSnapshot.Position position = received == null ? null :
                    new TrackingSnapshot.Position(rs.getDouble("lat"), rs.getDouble("lng"));
            Long seconds = null;
            String reason = null;
            if (status == OrderStatus.DELIVERED) {
                seconds = 0L;
            } else if (status == OrderStatus.CANCELLED) {
                reason = "ORDER_CANCELLED";
            } else if (rider == null) {
                reason = "UNASSIGNED";
            } else if (received == null) {
                reason = "LOCATION_MISSING";
            } else if (!fresh) {
                reason = "LOCATION_STALE";
            } else {
                seconds = Math.max(0L, (long) Math.ceil(RoutePlanner.remainingMeters(rs) * roadFactor / metersPerSecond));
            }
            var snapshot = new TrackingSnapshot(rs.getObject("id", UUID.class), status, rider, position,
                    seconds, seconds == null ? null : Math.ceilDiv(seconds, 60), reason, freshness,
                    received == null ? null : received.toInstant().toString(),
                    rs.getObject("updated_at", OffsetDateTime.class).toInstant().toString());
            return new OwnedSnapshot(rs.getObject("customer_id", UUID.class), snapshot);
        }).list().stream().collect(Collectors.toMap(row -> row.snapshot().orderId(), Function.identity()));
    }
}
