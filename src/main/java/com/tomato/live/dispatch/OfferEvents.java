package com.tomato.live.dispatch;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
final class OfferEvents {
    private final JdbcClient jdbc;

    OfferEvents(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void created(UUID offer) {
        append(offer, 1, "OfferCreated");
    }

    void accepted(UUID offer) {
        append(offer, 2, "OfferAccepted");
    }

    void expired(UUID offer) {
        append(offer, 2, "OfferExpired");
    }

    private void append(UUID offer, int version, String type) {
        int inserted = jdbc.sql("""
                INSERT INTO tomato.outbox(aggregate_type,aggregate_id,aggregate_version,event_type,payload)
                SELECT 'OFFER',id,?,?,jsonb_build_object('offer_id',id,'order_id',order_id,'rider_id',rider_id,
                       'status',status,'expires_at',expires_at,'accepted_at',accepted_at,
                       'search_radius_meters',search_radius_meters,'reservation_distance_meters',reservation_distance_meters)
                FROM tomato.delivery_offers WHERE id=?
                """).params(version, type, offer).update();
        if (inserted != 1) {
            throw new IllegalStateException("Missing offer for outbox");
        }
    }
}
