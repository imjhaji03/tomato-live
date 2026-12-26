package com.tomato.live.operations;

import java.time.OffsetDateTime;
import java.util.UUID;

import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.tracking.EtaService;
import com.tomato.live.tracking.TrackingSnapshot;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DelayClassifier {
    public enum Reason {
        AWAITING_PAYMENT, AWAITING_RESTAURANT_ACCEPTANCE, RESTAURANT_PREPARING,
        AWAITING_RIDER, OFFER_TIMEOUT, DISPATCH_FAILED, AWAITING_PICKUP,
        RIDER_LOCATION_STALE, RIDER_LOCATION_MISSING, DELIVERY_IN_PROGRESS,
        CANCELLED, DELIVERED, UNKNOWN
    }

    public record Observation(TrackingSnapshot tracking, Reason reason, Boolean late, String promisedAt) {}

    private record Evidence(boolean paid, String job, String offer, boolean overdueOffer,
                            OffsetDateTime promised, OffsetDateTime now, OffsetDateTime delivered) {}

    private final JdbcClient jdbc;
    private final EtaService eta;

    public DelayClassifier(JdbcClient jdbc, EtaService eta) {
        this.jdbc = jdbc;
        this.eta = eta;
    }

    /** Preflight must finish before any provider request. */
    public void requireOwner(AuthenticatedActor actor, UUID order) {
        if (actor.role() != AuthenticatedActor.Role.CUSTOMER || !jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM tomato.orders o JOIN tomato.actors a ON a.id=o.customer_id
                WHERE o.id=? AND o.customer_id=? AND a.enabled AND a.role='CUSTOMER')
                """).params(order, actor.id()).query(Boolean.class).single()) {
            throw forbidden();
        }
    }

    /** Serialize observations on the order row to deduplicate consecutive classifications. */
    @Transactional
    public Observation observe(AuthenticatedActor actor, UUID order) {
        if (actor.role() != AuthenticatedActor.Role.CUSTOMER || jdbc.sql("""
                SELECT id FROM tomato.actors WHERE id=? AND enabled AND role='CUSTOMER' FOR SHARE
                """).param(actor.id()).query(UUID.class).optional().isEmpty()) {
            throw forbidden();
        }
        if (jdbc.sql("SELECT id FROM tomato.orders WHERE id=? AND customer_id=? FOR UPDATE")
                .params(order, actor.id()).query(UUID.class).optional().isEmpty()) {
            throw forbidden();
        }
        TrackingSnapshot tracking = eta.forCustomer(actor, order).orElseThrow(DelayClassifier::forbidden);
        Evidence evidence = jdbc.sql("""
                SELECT o.promised_at,clock_timestamp() AS observed,
                       EXISTS(SELECT 1 FROM tomato.payment_events p WHERE p.order_id=o.id
                              AND p.outcome='APPLIED' AND p.amount=o.total) AS paid,
                       (SELECT status FROM tomato.dispatch_jobs WHERE order_id=o.id
                        ORDER BY (status IN ('QUEUED','LEASED')) DESC,created_at DESC,id DESC LIMIT 1) AS job,
                       f.status AS offer, coalesce(f.status='PENDING' AND f.expires_at<=clock_timestamp(),false) AS overdue,
                       (SELECT changed_at FROM tomato.order_history WHERE order_id=o.id AND new_status='DELIVERED'
                        ORDER BY version DESC LIMIT 1) AS delivered
                FROM tomato.orders o
                LEFT JOIN LATERAL (SELECT status,expires_at FROM tomato.delivery_offers
                                   WHERE order_id=o.id ORDER BY attempt DESC,id DESC LIMIT 1) f ON true
                WHERE o.id=?
                """).param(order).query((rs, row) -> new Evidence(rs.getBoolean("paid"),
                rs.getString("job"), rs.getString("offer"), rs.getBoolean("overdue"),
                rs.getObject("promised_at", OffsetDateTime.class), rs.getObject("observed", OffsetDateTime.class),
                rs.getObject("delivered", OffsetDateTime.class))).single();
        Reason reason = classify(tracking, evidence);
        jdbc.sql("""
                INSERT INTO tomato.delay_classifications(order_id,reason_code)
                SELECT ?,? WHERE ? IS DISTINCT FROM (
                    SELECT reason_code FROM tomato.delay_classifications WHERE order_id=?
                    ORDER BY observed_at DESC,id DESC LIMIT 1)
                """).params(order, reason.name(), reason.name(), order).update();
        return new Observation(tracking, reason, lateness(tracking, evidence),
                evidence.promised() == null ? null : evidence.promised().toInstant().toString());
    }

    private static Reason classify(TrackingSnapshot tracking, Evidence evidence) {
        return switch (tracking.status()) {
            case PLACED -> evidence.paid() ? Reason.AWAITING_RESTAURANT_ACCEPTANCE : Reason.AWAITING_PAYMENT;
            case ACCEPTED -> Reason.RESTAURANT_PREPARING;
            case READY -> {
                if (tracking.riderId() != null) {
                    yield riderCondition(tracking, Reason.AWAITING_PICKUP);
                }
                if ("FAILED".equals(evidence.job())) {
                    yield Reason.DISPATCH_FAILED;
                }
                yield "EXPIRED".equals(evidence.offer()) || evidence.overdueOffer()
                        ? Reason.OFFER_TIMEOUT : Reason.AWAITING_RIDER;
            }
            case PICKED_UP -> tracking.riderId() == null ? Reason.UNKNOWN
                    : riderCondition(tracking, Reason.DELIVERY_IN_PROGRESS);
            case CANCELLED -> Reason.CANCELLED;
            case DELIVERED -> Reason.DELIVERED;
        };
    }

    private static Reason riderCondition(TrackingSnapshot tracking, Reason otherwise) {
        return switch (tracking.locationFreshness()) {
            case "STALE" -> Reason.RIDER_LOCATION_STALE;
            case "MISSING" -> Reason.RIDER_LOCATION_MISSING;
            case "FRESH" -> otherwise;
            default -> Reason.UNKNOWN;
        };
    }

    private static Boolean lateness(TrackingSnapshot tracking, Evidence evidence) {
        if (evidence.promised() == null || tracking.status() == OrderStatus.CANCELLED) {
            return null;
        }
        var compare = tracking.status() == OrderStatus.DELIVERED
                ? evidence.delivered() : evidence.now();
        return compare == null ? null : compare.isAfter(evidence.promised());
    }

    private static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
}
