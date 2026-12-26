package com.tomato.live.payment;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Payments {
    private final JdbcClient jdbc;

    public Payments(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    enum Result { APPLIED, DUPLICATE, AMOUNT_MISMATCH, CANCELLED }

    private record Order(BigDecimal total, String status) {}

    private record Recorded(byte[] hash, String outcome, String reason) {
        Result replay(byte[] supplied) {
            if (!MessageDigest.isEqual(hash, supplied)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            }
            if ("REJECTED".equals(outcome)) {
                return "AMOUNT_MISMATCH".equals(reason) ? Result.AMOUNT_MISMATCH : Result.CANCELLED;
            }
            return Result.DUPLICATE;
        }
    }

    @Transactional
    public Result process(PaymentEvent event, UUID orderId, byte[] hash) {
        // Existing event identities are global, even if a replay now references another order.
        var existing = recorded(event.id());
        if (existing.isPresent()) {
            return existing.get().replay(hash);
        }

        Order order = jdbc.sql("SELECT total,status FROM tomato.orders WHERE id=? FOR UPDATE")
                .param(orderId).query((rs, row) -> new Order(rs.getBigDecimal("total"), rs.getString("status")))
                .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        // An earlier delivery may have committed while this transaction waited for the order.
        existing = recorded(event.id());
        if (existing.isPresent()) {
            return existing.get().replay(hash);
        }

        String outcome;
        String reason;
        Result result;
        if (order.total().compareTo(event.data().amount()) != 0) {
            outcome = "REJECTED";
            reason = "AMOUNT_MISMATCH";
            result = Result.AMOUNT_MISMATCH;
        } else if ("CANCELLED".equals(order.status())) {
            outcome = "REJECTED";
            reason = "CANCELLED";
            result = Result.CANCELLED;
        } else if (jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM tomato.payment_events WHERE order_id=? AND outcome='APPLIED')
                """).param(orderId).query(Boolean.class).single()) {
            outcome = "IGNORED";
            reason = "ALREADY_PAID";
            result = Result.DUPLICATE;
        } else {
            outcome = "APPLIED";
            reason = null;
            result = Result.APPLIED;
        }

        // The order lock serializes payment effects; the PK handles races across different orders.
        int inserted = jdbc.sql("""
                INSERT INTO tomato.payment_events(provider_event_id,event_type,order_id,amount,payload_hash,
                                                 outcome,reason_code)
                VALUES (?,?,?,?,?,?,?)
                ON CONFLICT (provider_event_id) DO NOTHING
                """).params(event.id(), event.type(), orderId, event.data().amount(), hash, outcome, reason).update();
        if (inserted == 0) {
            return recorded(event.id()).orElseThrow().replay(hash);
        }

        if (result == Result.APPLIED) {
            // A payment is a separate aggregate keyed by the order. Its only applied effect is version 1.
            jdbc.sql("""
                    INSERT INTO tomato.outbox(aggregate_type,aggregate_id,aggregate_version,event_type,payload)
                    VALUES ('PAYMENT',?,1,'PaymentApplied',
                        jsonb_build_object('order_id',?::uuid,'provider_event_id',?::text,'amount',?::numeric))
                    """).params(orderId, orderId, event.id(), event.data().amount()).update();
        }
        return result;
    }

    private Optional<Recorded> recorded(String id) {
        return jdbc.sql("SELECT payload_hash,outcome,reason_code FROM tomato.payment_events WHERE provider_event_id=?")
                .param(id).query((rs, row) -> new Recorded(rs.getBytes("payload_hash"),
                        rs.getString("outcome"), rs.getString("reason_code"))).optional();
    }
}
