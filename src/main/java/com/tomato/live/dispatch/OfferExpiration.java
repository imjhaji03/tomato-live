package com.tomato.live.dispatch;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
class OfferExpiration {
    record Due(UUID offer, UUID order, UUID rider, int slot, OffsetDateTime deadline) {}

    private final JdbcClient jdbc;
    private final OfferEvents events;

    OfferExpiration(JdbcClient jdbc, OfferEvents events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    // Scan offers_due without locking children. All identities and the deadline are immutable.
    List<Due> due(Due after, int limit) {
        var query = jdbc.sql("""
                SELECT id,order_id,rider_id,slot_no,expires_at FROM tomato.delivery_offers
                WHERE status='PENDING' AND expires_at<=statement_timestamp()
                """ + (after == null ? "" : " AND (expires_at,id)>(:deadline,:id)")
                + " ORDER BY expires_at,id LIMIT :limit").param("limit", limit);
        if (after != null) {
            query.param("deadline", after.deadline()).param("id", after.offer());
        }
        return query.query((rs, row) -> new Due(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getInt(4), rs.getObject(5, OffsetDateTime.class))).list();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 3)
    public boolean expire(Due due) {
        var state = jdbc.sql("SELECT status FROM tomato.orders WHERE id=? FOR UPDATE SKIP LOCKED")
                .param(due.order()).query(String.class).optional();
        if (state.isEmpty()) {
            return false;
        }
        // Preserve both queued jobs and current leases. A claim can change QUEUED to LEASED.
        var job = jdbc.sql("""
                SELECT id FROM tomato.dispatch_jobs WHERE order_id=? AND status IN ('QUEUED','LEASED') FOR UPDATE
                """).param(due.order()).query(UUID.class).optional();
        if (jdbc.sql("SELECT actor_id FROM tomato.riders WHERE actor_id=? FOR UPDATE SKIP LOCKED")
                .param(due.rider()).query(UUID.class).optional().isEmpty()
                || jdbc.sql("SELECT slot_no FROM tomato.rider_slots WHERE rider_id=? AND slot_no=? FOR UPDATE SKIP LOCKED")
                .params(due.rider(), due.slot()).query(Integer.class).optional().isEmpty()) {
            return false;
        }
        var pending = jdbc.sql("""
                SELECT id FROM tomato.delivery_offers
                WHERE id=? AND order_id=? AND rider_id=? AND slot_no=? AND status='PENDING'
                FOR UPDATE SKIP LOCKED
                """).params(due.offer(), due.order(), due.rider(), due.slot()).query(UUID.class).optional();
        if (pending.isEmpty()) {
            return false;
        }
        int updated = jdbc.sql("""
                WITH instant AS MATERIALIZED (SELECT clock_timestamp() AS t)
                UPDATE tomato.delivery_offers SET status='EXPIRED', released_at=t, release_reason='EXPIRED'
                FROM instant WHERE id=? AND status='PENDING' AND expires_at<=t
                """).param(due.offer()).update();
        if (updated == 0) {
            return false;
        }
        // Order lock and one_offer_or_assignment exclude any competing live allocation.
        if (state.get().equals("READY") && job.isEmpty()) {
            jdbc.sql("""
                    INSERT INTO tomato.dispatch_jobs(order_id) VALUES (?)
                    ON CONFLICT (order_id) WHERE status IN ('QUEUED','LEASED') DO NOTHING
                    """).param(due.order()).update();
        }
        events.expired(due.offer());
        return true;
    }
}
