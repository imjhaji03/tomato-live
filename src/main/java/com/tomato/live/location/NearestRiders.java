package com.tomato.live.location;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Advisory spatial candidates. Reservation transactions must recheck eligibility under locks. */
@Service
public class NearestRiders {
    private final JdbcClient jdbc;
    private final double radiusMeters;
    private final int offlineTimeoutSeconds;
    private final boolean surgeEnabled;
    private final double pressureThreshold;
    private final int minWaiting;
    private final double maxSurgeRadius;

    private final String compatible;

    public NearestRiders(JdbcClient jdbc, double radiusMeters, int offlineTimeoutSeconds) {
        this(jdbc, radiusMeters, offlineTimeoutSeconds, false, 100, 1000, 1500,
                false, 2.0, 3, 8000);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public NearestRiders(JdbcClient jdbc,
                         @Value("${tomato.location.dispatch-radius-meters}") double radiusMeters,
                         @Value("${tomato.location.offline-timeout-seconds}") int offlineTimeoutSeconds,
                         @Value("${tomato.location.batching-enabled}") boolean enabled,
                         @Value("${tomato.location.batching-pickup-meters}") int pickup,
                         @Value("${tomato.location.batching-destination-meters}") int destination,
                         @Value("${tomato.location.batching-detour-meters}") int detour,
                         @Value("${tomato.location.surge-enabled}") boolean surgeEnabled,
                         @Value("${tomato.location.surge-pressure-threshold}") double pressureThreshold,
                         @Value("${tomato.location.surge-min-waiting-orders}") int minWaiting,
                         @Value("${tomato.location.surge-max-radius-meters}") double maxSurgeRadius) {
        if (pickup <= 0 || destination <= 0 || detour <= 0) {
            throw new IllegalArgumentException("Batch distances must be positive");
        }
        // Only validated integer configuration enters this static predicate. Both reads use it.
        compatible = enabled ? COMPATIBLE.formatted(pickup, destination, detour) : "true";
        if (!Double.isFinite(radiusMeters) || radiusMeters <= 0 || offlineTimeoutSeconds <= 0) {
            throw new IllegalArgumentException("Dispatch radius and rider offline timeout must be positive and finite");
        }
        if (!Double.isFinite(pressureThreshold) || pressureThreshold <= 0 || minWaiting <= 0
                || !Double.isFinite(maxSurgeRadius) || maxSurgeRadius <= 0
                || (surgeEnabled && maxSurgeRadius < radiusMeters)) {
            throw new IllegalArgumentException("Invalid surge configuration");
        }
        this.jdbc = jdbc;
        this.radiusMeters = radiusMeters;
        this.offlineTimeoutSeconds = offlineTimeoutSeconds;
        this.surgeEnabled = surgeEnabled;
        this.pressureThreshold = pressureThreshold;
        this.minWaiting = minWaiting;
        this.maxSurgeRadius = maxSurgeRadius;
    }

    public record Candidate(UUID riderId, double distanceMeters) {}
    public record DispatchCandidate(UUID riderId, double radiusMeters) {}

    /** Call after locking the rider profile FOR UPDATE, which also serializes location ingestion. */
    public Optional<Double> reachableDistance(UUID rider, UUID order, Double recordedRadius) {
        double radius = recordedRadius == null ? radiusMeters : recordedRadius;
        return jdbc.sql("""
                    SELECT public.ST_Distance(l.position,o.pickup)
                    FROM tomato.rider_locations l CROSS JOIN tomato.orders o
                    WHERE l.rider_id=? AND o.id=?
                      AND l.received_at > clock_timestamp() - make_interval(secs => ?)
                      AND public.ST_DWithin(l.position,o.pickup,?)
                """).params(rider, order, offlineTimeoutSeconds, radius).query(Double.class).optional();
    }

    /** Pressure is an advisory committed snapshot in the normal radius, sampled once per attempt. */
    private double effectiveRadius(UUID order) {
        if (!surgeEnabled) {
            return radiusMeters;
        }
        return jdbc.sql("""
                WITH pickup AS (SELECT pickup AS point FROM tomato.orders WHERE id=:orderId),
                demand AS (
                    SELECT count(*) AS waiting FROM tomato.orders o CROSS JOIN pickup p
                    WHERE o.status='READY' AND public.ST_DWithin(o.pickup,p.point,:radius)
                        AND NOT EXISTS (SELECT 1 FROM tomato.delivery_offers f
                            WHERE f.order_id=o.id AND f.released_at IS NULL)
                ), supply AS (
                    SELECT count(*) AS free_slots FROM tomato.rider_locations l
                    JOIN tomato.riders r ON r.actor_id=l.rider_id
                    JOIN tomato.actors a ON a.id=r.actor_id
                    JOIN tomato.rider_slots s ON s.rider_id=l.rider_id
                    CROSS JOIN pickup p
                    WHERE a.enabled AND a.role='RIDER' AND r.available
                        AND l.received_at > statement_timestamp()-make_interval(secs => :timeout)
                        AND public.ST_DWithin(l.position,p.point,:radius)
                        AND NOT EXISTS (SELECT 1 FROM tomato.delivery_offers f
                            WHERE f.rider_id=s.rider_id AND f.slot_no=s.slot_no AND f.released_at IS NULL)
                )
                SELECT CASE WHEN waiting>=:minimum AND waiting::double precision/greatest(1,free_slots)>=:threshold
                    THEN :expanded ELSE :radius END FROM demand CROSS JOIN supply
                """).param("orderId", order).param("radius", radiusMeters).param("timeout", offlineTimeoutSeconds)
                .param("minimum", minWaiting).param("threshold", pressureThreshold)
                .param("expanded", maxSurgeRadius).query(Double.class).single();
    }

    private static final String ELIGIBLE = """
                SELECT l.rider_id, public.ST_Distance(l.position,p.point) AS meters
                FROM tomato.rider_locations l
                JOIN tomato.riders r ON r.actor_id=l.rider_id
                JOIN tomato.actors a ON a.id=r.actor_id
                CROSS JOIN pickup p
                WHERE a.enabled AND a.role='RIDER' AND r.available
                    AND l.received_at > statement_timestamp() - make_interval(secs => :timeout)
                    AND public.ST_DWithin(l.position,p.point,:radius)
                    AND EXISTS (
                        SELECT 1 FROM tomato.rider_slots s
                        WHERE s.rider_id=l.rider_id AND NOT EXISTS (
                            SELECT 1 FROM tomato.delivery_offers o
                            WHERE o.rider_id=s.rider_id AND o.slot_no=s.slot_no AND o.released_at IS NULL))
                """;

    // A route through both pickups and both drops adds at most twice the sum of
    // the two gaps over either direct trip (triangle inequality).
    private static final String COMPATIBLE = """
            (SELECT count(*) < 2 AND coalesce(bool_and(
                f.status IN ('PENDING','ACCEPTED') AND f.picked_up_at IS NULL AND b.status='READY'
                AND public.ST_DWithin(b.pickup,n.pickup,%d)
                AND public.ST_DWithin(b.destination,n.destination,%d)
                AND 2*(public.ST_Distance(b.pickup,n.pickup)
                      +public.ST_Distance(b.destination,n.destination)) <= %d),true)
             FROM tomato.delivery_offers f JOIN tomato.orders b ON b.id=f.order_id
             WHERE f.rider_id=e.rider_id AND f.released_at IS NULL)
            """;

    /** Called only for a new reservation under the rider and free slot locks. */
    public boolean compatible(UUID rider, UUID order) {
        return compatible.equals("true") || jdbc.sql("SELECT " + compatible + """
                FROM tomato.orders n CROSS JOIN (SELECT ?::uuid AS rider_id) e WHERE n.id=?
                """).params(rider, order).query(Boolean.class).single();
    }

    /** Rank untried riders first in the same spatial snapshot as cooled-down retries. */
    public Optional<DispatchCandidate> forDispatch(UUID order, int cooldownSeconds) {
        double radius = effectiveRadius(order);
        return jdbc.sql("""
                WITH pickup AS (SELECT pickup AS point FROM tomato.orders WHERE id=:orderId AND status='READY'),
                attempts AS (
                    SELECT rider_id, bool_and(status='EXPIRED') AS expired, max(released_at) AS last_release
                    FROM tomato.delivery_offers WHERE order_id=:orderId GROUP BY rider_id
                ), eligible AS (
                """ + ELIGIBLE + """
                )
                SELECT e.rider_id FROM eligible e LEFT JOIN attempts a ON a.rider_id=e.rider_id
                JOIN tomato.orders n ON n.id=:orderId
                WHERE (a.rider_id IS NULL OR (a.expired AND
                      a.last_release<=statement_timestamp()-make_interval(secs => :cooldown)))
                AND
                """ + compatible + """

                ORDER BY a.rider_id IS NOT NULL, e.meters, e.rider_id LIMIT 1
                """).param("orderId", order).param("cooldown", cooldownSeconds)
                .param("timeout", offlineTimeoutSeconds).param("radius", radius)
                .query((rs, row) -> new DispatchCandidate(rs.getObject(1, UUID.class), radius)).optional();
    }

    public List<Candidate> findNearest(double lat, double lng, Collection<UUID> attemptedRiders, int limit) {
        if (!Double.isFinite(lat) || !Double.isFinite(lng) || Math.abs(lat) > 90 || Math.abs(lng) > 180
                || limit <= 0) {
            throw new IllegalArgumentException("Invalid pickup coordinates or candidate limit");
        }
        var excluded = Set.copyOf(attemptedRiders);
        var statement = jdbc.sql("WITH pickup AS (SELECT tomato.geo_point(:lng,:lat) AS point) "
                + ELIGIBLE + (excluded.isEmpty() ? "" : " AND l.rider_id NOT IN (:excluded)")
                + " ORDER BY meters, l.rider_id LIMIT :limit")
                .param("lng", lng).param("lat", lat).param("timeout", offlineTimeoutSeconds)
                .param("radius", radiusMeters).param("limit", limit);
        if (!excluded.isEmpty()) {
            statement.param("excluded", excluded);
        }
        return statement.query((rs, row) -> new Candidate(rs.getObject("rider_id", UUID.class),
                rs.getDouble("meters"))).list();
    }
}
