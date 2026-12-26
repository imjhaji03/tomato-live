package com.tomato.live.database;

import java.io.IOException;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DatabaseQueryPlanTest extends DatabaseFixture {
    @Test
    void inspectRepresentativePlansOnDisposableRows() throws IOException {
        sql.update("INSERT INTO actors(role) SELECT 'RIDER' FROM generate_series(1,5000)");
        sql.update("INSERT INTO riders(actor_id,capacity,available) SELECT id, 2, true FROM actors WHERE role='RIDER'");
        sql.update("""
                INSERT INTO rider_locations(rider_id,position)
                SELECT actor_id, geo_point(77 + (n % 100) * 0.001, 23 + (n / 100) * 0.001)
                FROM (SELECT actor_id, row_number() OVER (ORDER BY actor_id) - 1 n FROM riders) r
                """);
        sql.update("""
                INSERT INTO orders(customer_id,restaurant_id,pickup,destination,total,status,idempotency_key,request_hash)
                SELECT ?, ?, geo_point(77,23), geo_point(77,24), 500, 'READY', n::text, sha256('request')
                FROM generate_series(1,5000) n
                """, customer, restaurant);
        sql.update("""
                INSERT INTO delivery_offers(order_id,rider_id,slot_no,attempt)
                SELECT o.id, r.actor_id, 1, 1
                FROM orders o
                JOIN (SELECT actor_id, row_number() OVER (ORDER BY actor_id) n FROM riders) r
                  ON o.idempotency_key::integer = r.n
                WHERE r.n > 2500
                """);
        sql.update("""
                INSERT INTO dispatch_jobs(order_id,available_at)
                SELECT id, now() + (idempotency_key::integer - 100) * interval '1 minute' FROM orders
                WHERE idempotency_key::integer <= 2500
                """);
        sql.update("""
                INSERT INTO outbox(aggregate_type,aggregate_id,aggregate_version,event_type,payload,status,published_at)
                SELECT 'ORDER', id, 1, 'Ready', '{}',
                    CASE WHEN idempotency_key::integer <= 100 THEN 'PENDING' ELSE 'PUBLISHED' END,
                    CASE WHEN idempotency_key::integer > 100 THEN now() END FROM orders
                """);
        for (var table : new String[]{"actors", "riders", "rider_locations", "rider_slots",
                "orders", "dispatch_jobs", "outbox", "delivery_offers"}) {
            sql.execute("ANALYZE tomato." + table);
        }

        String nearest = query("nearest");
        String claim = query("claim");
        tx.executeWithoutResult(t -> {
            explain("radius", nearest, 77.05, 23.025, 250);
            explain("customer key", "SELECT id FROM orders WHERE customer_id=? AND idempotency_key=?", customer, "50");
            explain("claim", claim, "plan");
            explain("expiry", """
                    SELECT id FROM delivery_offers WHERE status='PENDING' AND expires_at <= now()+interval '1 minute'
                    ORDER BY expires_at, id LIMIT 10
                    """);
            explain("outbox", """
                    SELECT id FROM outbox WHERE status='PENDING' AND next_attempt_at <= statement_timestamp()
                    ORDER BY next_attempt_at, id LIMIT 10 FOR UPDATE SKIP LOCKED
                    """);
            t.setRollbackOnly(); // EXPLAIN ANALYZE executes the claim.
        });
        assertThat(count("dispatch_jobs WHERE status='LEASED'")).isZero();
    }

    private void explain(String label, String query, Object... arguments) {
        var plan = sql.queryForList("EXPLAIN (ANALYZE, BUFFERS) " + query, String.class, arguments);
        assertThat(plan).anyMatch(line -> line.contains("actual time"));
        System.out.println("Plan for " + label + "\n" + String.join("\n", plan));
    }
}
