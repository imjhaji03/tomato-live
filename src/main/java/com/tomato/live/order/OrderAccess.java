package com.tomato.live.order;

import java.util.UUID;

import com.tomato.live.auth.AuthenticatedActor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Preflight ownership. Future mutations must recheck policy under their transaction locks. */
@Component
public class OrderAccess {
    private final JdbcClient jdbc;

    public OrderAccess(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean participant(AuthenticatedActor actor, UUID orderId) {
        String query = switch (actor.role()) {
            case CUSTOMER -> "SELECT 1 FROM tomato.orders WHERE id=? AND customer_id=?";
            case RESTAURANT -> "SELECT 1 FROM tomato.orders WHERE id=? AND restaurant_id=?";
            case RIDER -> """
                    SELECT 1 FROM tomato.delivery_assignments
                    WHERE order_id=? AND rider_id=? AND released_at IS NULL
                    """;
            case ADMIN -> null;
        };
        return query != null && jdbc.sql(query).params(orderId, actor.id()).query(Integer.class).optional().isPresent();
    }
}
