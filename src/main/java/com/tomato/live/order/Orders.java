package com.tomato.live.order;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.auth.AuthenticatedActor.Role;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Orders {
    private final JdbcClient jdbc;
    private final OrderAccess access;

    public Orders(JdbcClient jdbc, OrderAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    private record Identity(UUID id, Role role, boolean enabled) {}

    private record Stored(OrderResponse response, UUID customer, UUID restaurant) {}

    private record Replay(UUID id, BigDecimal total, byte[] hash) {
        OrderResponse original(byte[] fingerprint) {
            if (!MessageDigest.isEqual(hash, fingerprint)) {
                throw conflict();
            }
            return new OrderResponse(id, OrderStatus.PLACED, total);
        }
    }

    private record Allocation(UUID id, UUID rider, int slot, String status, boolean pickedUp) {}

    @Transactional
    public OrderResponse create(AuthenticatedActor actor, String key, CreateOrderRequest.Canonical request) {
        // Lock identities before order/profile rows. Sorting also covers shared customer/restaurant requests.
        List<Identity> identities = jdbc.sql("""
                SELECT id,role,enabled FROM tomato.actors WHERE id IN (?,?) ORDER BY id FOR SHARE
                """).params(actor.id(), request.restaurantId()).query((rs, row) ->
                new Identity(rs.getObject("id", UUID.class), Role.valueOf(rs.getString("role")),
                        rs.getBoolean("enabled"))).list();
        requireEnabled(actor, identities);
        if (actor.role() != Role.CUSTOMER) {
            throw forbidden();
        }
        byte[] hash = request.fingerprint();
        var previous = replay(actor.id(), key);
        if (previous.isPresent()) {
            return previous.get().original(hash);
        }

        if (identities.stream().noneMatch(i -> i.id().equals(request.restaurantId())
                && i.enabled() && i.role() == Role.RESTAURANT)
                || jdbc.sql("SELECT actor_id FROM tomato.restaurants WHERE actor_id=? FOR SHARE")
                        .param(request.restaurantId()).query(UUID.class).optional().isEmpty()) {
            throw CreateOrderRequest.invalid();
        }

        var pickup = request.pickup();
        var inserted = jdbc.sql("""
                INSERT INTO tomato.orders(customer_id, restaurant_id, pickup, destination, total,
                    idempotency_key, request_hash)
                SELECT ?, r.actor_id,
                    coalesce(tomato.geo_point(?::double precision, ?::double precision), r.location),
                    tomato.geo_point(?,?), ?, ?, ?
                FROM tomato.restaurants r WHERE r.actor_id=?
                ON CONFLICT ON CONSTRAINT order_customer_key DO NOTHING
                RETURNING id, total
                """).params(actor.id(), pickup == null ? null : pickup.lng().doubleValue(),
                        pickup == null ? null : pickup.lat().doubleValue(),
                        request.destination().lng().doubleValue(), request.destination().lat().doubleValue(),
                        request.total(), key, hash,
                        request.restaurantId()).query((rs, row) ->
                        new OrderResponse(rs.getObject("id", UUID.class), OrderStatus.PLACED,
                                rs.getBigDecimal("total"))).optional();
        if (inserted.isEmpty()) {
            // READ COMMITTED takes a fresh snapshot after the conflicting transaction commits.
            return replay(actor.id(), key).orElseThrow(Orders::conflict).original(hash);
        }
        OrderResponse response = inserted.get();
        recordChange(response, 1, null, actor.id(), null);
        return response;
    }

    private Optional<Replay> replay(UUID customer, String key) {
        return jdbc.sql("SELECT id,total,request_hash FROM tomato.orders WHERE customer_id=? AND idempotency_key=?")
                .params(customer, key).query((rs, row) -> new Replay(rs.getObject("id", UUID.class),
                        rs.getBigDecimal("total"), rs.getBytes("request_hash"))).optional();
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Details(UUID id, OrderStatus status, BigDecimal total,
                          @JsonProperty("rider_id") UUID riderId, @JsonProperty("offer_id") UUID offerId) {}

    @Transactional
    public Details get(AuthenticatedActor actor, UUID id) {
        lockIdentity(actor);
        Stored order = lockOrder(id, "FOR SHARE");
        if (actor.role() != Role.ADMIN && !access.participant(actor, id)) {
            throw forbidden();
        }
        var response = order.response();
        return jdbc.sql("""
                SELECT rider_id,offer_id FROM tomato.delivery_assignments WHERE order_id=? AND released_at IS NULL
                """).param(id).query((rs, row) -> new Details(id, response.status(), response.total(),
                        rs.getObject(1, UUID.class), rs.getObject(2, UUID.class))).optional()
                .orElseGet(() -> new Details(id, response.status(), response.total(), null, null));
    }

    @Transactional
    public OrderResponse change(AuthenticatedActor actor, UUID id, OrderStatus next, String reason) {
        lockIdentity(actor);
        Stored order = lockOrder(id, "FOR UPDATE");
        OrderStatus current = order.response().status();

        // Recheck ownership after waiting for the order lock.
        boolean participant = switch (actor.role()) {
            case ADMIN -> true;
            case CUSTOMER -> actor.owns(order.customer());
            case RESTAURANT -> actor.owns(order.restaurant());
            case RIDER -> access.participant(actor, id);
        };
        if (!participant) {
            throw forbidden();
        }
        if (!current.allows(next)) {
            throw conflict();
        }
        boolean allowed = switch (next) {
            case ACCEPTED, READY -> actor.role() == Role.RESTAURANT;
            case PICKED_UP, DELIVERED -> actor.role() == Role.RIDER;
            case CANCELLED -> actor.role() == Role.CUSTOMER || actor.role() == Role.RESTAURANT
                    || actor.role() == Role.ADMIN;
            case PLACED -> false;
        };
        if (!allowed) {
            throw forbidden();
        }
        if (next == OrderStatus.ACCEPTED && !jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM tomato.payment_events WHERE order_id=? AND outcome='APPLIED' AND amount=?)
                """).params(id, order.response().total()).query(Boolean.class).single()) {
            throw conflict();
        }

        if (next == OrderStatus.CANCELLED) {
            cancelWork(id);
            lockAllocation(id).ifPresent(allocation -> release(allocation, "CANCELLED"));
            if (reason == null) {
                reason = "Cancelled by " + actor.role().name();
            }
        } else if (next == OrderStatus.PICKED_UP || next == OrderStatus.DELIVERED) {
            Allocation allocation = lockAllocation(id).orElseThrow(Orders::forbidden);
            if (!actor.owns(allocation.rider()) || !allocation.status().equals("ACCEPTED")) {
                throw forbidden();
            }
            if (next == OrderStatus.PICKED_UP) {
                if (allocation.pickedUp()) {
                    throw conflict();
                }
                jdbc.sql("UPDATE tomato.delivery_offers SET picked_up_at=clock_timestamp() WHERE id=?")
                        .param(allocation.id()).update();
            } else {
                if (!allocation.pickedUp()) {
                    throw conflict();
                }
                release(allocation, "DELIVERED");
            }
        }

        // Release the allocation before changing the generated dispatchable key.
        long version = next == OrderStatus.CANCELLED
                ? jdbc.sql("""
                        UPDATE tomato.orders SET status='CANCELLED', cancelled_at=clock_timestamp(),
                            cancelled_by=?, cancellation_reason=? WHERE id=? RETURNING version
                        """).params(actor.id(), reason, id).query(Long.class).single()
                : jdbc.sql("UPDATE tomato.orders SET status=? WHERE id=? RETURNING version")
                        .params(next.name(), id).query(Long.class).single();

        if (next == OrderStatus.READY) {
            jdbc.sql("INSERT INTO tomato.dispatch_jobs(order_id) VALUES (?)").param(id).update();
        }
        OrderResponse response = new OrderResponse(id, next, order.response().total());
        recordChange(response, version, current, actor.id(), reason);
        return response;
    }

    private void lockIdentity(AuthenticatedActor actor) {
        var identities = jdbc.sql("SELECT id,role,enabled FROM tomato.actors WHERE id=? FOR SHARE")
                .param(actor.id()).query((rs, row) -> new Identity(rs.getObject("id", UUID.class),
                        Role.valueOf(rs.getString("role")), rs.getBoolean("enabled"))).list();
        requireEnabled(actor, identities);
    }

    private static void requireEnabled(AuthenticatedActor actor, List<Identity> identities) {
        if (identities.stream().noneMatch(i -> actor.owns(i.id()) && i.role() == actor.role() && i.enabled())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    private Stored lockOrder(UUID id, String lock) {
        return jdbc.sql("""
                SELECT id,status,total,customer_id,restaurant_id FROM tomato.orders WHERE id=?
                """ + lock).param(id).query((rs, row) -> new Stored(
                new OrderResponse(rs.getObject("id", UUID.class), OrderStatus.valueOf(rs.getString("status")),
                        rs.getBigDecimal("total")), rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class)))
                .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private void cancelWork(UUID id) {
        jdbc.sql("""
                UPDATE tomato.dispatch_jobs SET status='CANCELLED', worker_id=NULL, lease_token=NULL,
                    lease_until=NULL, updated_at=clock_timestamp()
                WHERE order_id=? AND status IN ('QUEUED','LEASED')
                """).param(id).update();
    }

    private Optional<Allocation> lockAllocation(UUID order) {
        // Order lock serializes allocation changes. Acquire rider and slot before locking the offer.
        var candidate = allocation(order, "");
        if (candidate.isEmpty()) {
            return Optional.empty();
        }
        var current = candidate.get();
        jdbc.sql("SELECT actor_id FROM tomato.riders WHERE actor_id=? FOR UPDATE")
                .param(current.rider()).query(UUID.class).single();
        jdbc.sql("SELECT slot_no FROM tomato.rider_slots WHERE rider_id=? AND slot_no=? FOR UPDATE")
                .params(current.rider(), current.slot()).query(Integer.class).single();
        var locked = allocation(order, "FOR UPDATE");
        if (locked.isEmpty() || !locked.get().id().equals(current.id())) {
            throw conflict();
        }
        return locked;
    }

    private Optional<Allocation> allocation(UUID order, String lock) {
        return jdbc.sql("""
                SELECT id,rider_id,slot_no,status,picked_up_at IS NOT NULL AS picked_up
                FROM tomato.delivery_offers WHERE order_id=? AND released_at IS NULL
                """ + lock).param(order).query((rs, row) -> new Allocation(rs.getObject("id", UUID.class),
                rs.getObject("rider_id", UUID.class), rs.getInt("slot_no"), rs.getString("status"),
                rs.getBoolean("picked_up"))).optional();
    }

    private void release(Allocation allocation, String reason) {
        jdbc.sql("""
                UPDATE tomato.delivery_offers SET status=CASE WHEN status='PENDING' THEN 'CANCELLED' ELSE status END,
                    released_at=clock_timestamp(), release_reason=? WHERE id=?
                """).params(reason, allocation.id()).update();
    }

    private void recordChange(OrderResponse response, long version, OrderStatus previous, UUID actor, String reason) {
        jdbc.sql("""
                INSERT INTO tomato.order_history(order_id,version,previous_status,new_status,actor_id,reason,correlation_id)
                VALUES (?,?,?,?,?,?,?)
                """).params(response.id(), version, previous == null ? null : previous.name(),
                        response.status().name(), actor, reason, MDC.get("correlationId")).update();
        jdbc.sql("""
                INSERT INTO tomato.outbox(aggregate_type,aggregate_id,aggregate_version,event_type,payload)
                VALUES ('ORDER',?,?,?,jsonb_build_object('id',?::uuid,'status',?::text,'total',?::numeric))
                """).params(response.id(), version, previous == null ? "OrderPlaced" : "OrderStatusChanged",
                        response.id(), response.status().name(), response.total()).update();
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT);
    }

    private static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
}
