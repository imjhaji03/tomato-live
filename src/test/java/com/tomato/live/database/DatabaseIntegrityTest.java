package com.tomato.live.database;

import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class DatabaseIntegrityTest extends DatabaseFixture {
    @Test
    void upgradeUsesRestrictedSchemaOwner() {
        assertThat(upgraded).isEqualTo(7);
        assertThat(sql.queryForObject("SELECT rolsuper FROM pg_roles WHERE rolname=current_user", Boolean.class))
                .isFalse();
        assertThat(sql.queryForList("""
                SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL
                ORDER BY installed_rank
                """, String.class)).containsExactly("1","2","3","4","5","6","7","8");
    }

    @Test
    void rolesConstrainProfilesAndOwners() {
        rejected("23514", "actor_role", () -> actor("VISITOR"));
        rejected("23503", null, () -> sql.update("INSERT INTO riders(actor_id,capacity) VALUES (?,1)", customer));
        rejected("23503", null, () -> sql.update(
                "INSERT INTO restaurants(actor_id,location) VALUES (?,geo_point(0,0))", customer));
        rejected("23503", null, () -> order(restaurant, "key", "PLACED", "1"));
        rejected("23503", null, () -> order(UUID.randomUUID(), "missing", "PLACED", "1"));
    }

    @Test
    void capacityAndSlotsCannotBeInvented() {
        rejected("23514", "rider_capacity", () -> rider(0));
        var r = rider(2);
        assertThat(count("rider_slots")).isEqualTo(2);
        rejected("23505", "rider_slots_pkey", () -> sql.update("INSERT INTO rider_slots VALUES (?,1,2)", r));
        rejected("23514", "slot_in_capacity", () -> sql.update("INSERT INTO rider_slots VALUES (?,3,2)", r));
        rejected("23503", null, () -> sql.update("INSERT INTO rider_slots VALUES (?,3,3)", r));
        sql.update("UPDATE riders SET capacity=3 WHERE actor_id=?", r);
        assertThat(count("rider_slots")).isEqualTo(3);
    }

    @Test
    void cannotRetireOccupiedSlotButCanRetireItAfterRelease() {
        UUID r = rider(2);
        UUID offer = offer(ready(), r, 2);
        rejected("23503", "offer_slot", () -> sql.update("UPDATE riders SET capacity=1 WHERE actor_id=?", r));
        accept(offer);
        rejected("23503", "offer_slot", () -> sql.update("UPDATE riders SET capacity=1 WHERE actor_id=?", r));
        sql.update("UPDATE delivery_offers SET released_at=clock_timestamp(), release_reason='CANCELLED' WHERE id=?", offer);
        sql.update("UPDATE riders SET capacity=1 WHERE actor_id=?", r);
        assertThat(count("rider_slots")).isOne();
        assertThat(count("delivery_assignments")).isOne();
        rejected("23503", "offer_slot", () -> offer(ready(), r, 2));
    }

    @Test
    void latestPositionRejectsStaleDuplicatesAndAcceptsUnsequencedInput() throws IOException {
        UUID r = rider(1);
        String upsert = query("location");
        Timestamp first = Timestamp.from(Instant.parse("2026-01-01T00:00:00Z"));
        Timestamp second = Timestamp.from(first.toInstant().plusSeconds(1));
        assertThat(sql.queryForList(upsert, r, 75, 23, first)).hasSize(1);
        rejected("23505", "rider_locations_pkey", () -> sql.update(
                "INSERT INTO rider_locations(rider_id, position) VALUES (?,geo_point(77,23))", r));
        assertThat(sql.queryForList(upsert, r, 76, 23, second)).hasSize(1);
        var saved = sql.queryForMap("SELECT received_at, ST_X(position::geometry) AS lon FROM rider_locations");
        assertThat(saved.get("lon")).isEqualTo(76.0);
        assertThat(sql.queryForList(upsert, r, 77, 23, first)).isEmpty();
        assertThat(sql.queryForList(upsert, r, 77, 23, second)).isEmpty();
        assertThat(sql.queryForMap("SELECT received_at, ST_X(position::geometry) AS lon FROM rider_locations"))
                .isEqualTo(saved);
        assertThat(sql.queryForList(upsert, r, 77, 23, null)).hasSize(1);
        var unsequenced = sql.queryForMap("SELECT received_at, ST_X(position::geometry) AS lon FROM rider_locations");
        assertThat(unsequenced.get("lon")).isEqualTo(77.0);
        assertThat(sql.queryForList(upsert, r, 78, 23, second)).isEmpty();
        assertThat(sql.queryForMap("SELECT received_at, ST_X(position::geometry) AS lon FROM rider_locations"))
                .isEqualTo(unsequenced);
    }

    @Test
    void invalidCoordinatesFailBeforeSpatialConversion() throws IOException {
        String upsert = query("location");
        var r = rider(1);
        rejected("22023", null, () -> sql.queryForList(upsert, r, 181, 23, null));
        rejected("22023", null, () -> sql.queryForList(upsert, r, 77, -91, null));
        rejected("22023", null, () -> sql.queryForList(upsert, r, Double.NaN, 0, null));
        assertThat(count("rider_locations")).isZero();
    }

    private UUID located(double lon) throws IOException {
        UUID r = rider(1);
        sql.queryForList(query("location"), r, lon, 23, null);
        return r;
    }

    @Test
    void distanceIsInMetersWithDeterministicTiesAndEligibilityFiltering() throws IOException {
        UUID farther = located(77.005);
        UUID near = located(77.001);
        UUID tied = located(77.001);
        located(78);
        sql.update("UPDATE rider_locations SET received_at=clock_timestamp()-interval '60 seconds' WHERE rider_id=?",
                located(77));
        sql.update("UPDATE riders SET available=false WHERE actor_id=?", located(77));
        sql.update("UPDATE actors SET enabled=false WHERE id=?", located(77));
        offer(ready(), located(77), 1);
        var rows = sql.queryForList(query("nearest"), 77, 23, 1000);
        UUID first = near.toString().compareTo(tied.toString()) < 0 ? near : tied;
        assertThat(rows).extracting(row -> row.get("rider_id"))
                .containsExactly(first, near.equals(first) ? tied : near, farther);
        assertThat((Double) rows.getFirst().get("meters")).isBetween(102.0, 103.0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "NaN", "Infinity", "1.0000001", "1000000000000000000"})
    void rejectsInvalidMoneyWithoutRounding(String amount) {
        rejected("23514", "positive_finite_amount", () -> order(customer, "invalid", "PLACED", amount));
    }

    @Test
    void creationIdentityIsCustomerScopedAndStable() {
        rejected("23514", "known_order_state", () -> order(customer, "x", "LOST", "5"));
        UUID original = order(customer, "x", "PLACED", "500.012345");
        rejected("23505", "order_customer_key", () -> order(customer, "x", "PLACED", "7"));
        order(actor("CUSTOMER"), "x", "PLACED", "7");
        rejected("23514", null, () -> sql.update("UPDATE orders SET request_hash=sha256('new') WHERE id=?", original));
        assertThat(sql.queryForObject("SELECT total::text FROM orders WHERE id=?", String.class, original))
                .isEqualTo("500.012345");
        assertThat(count("orders")).isEqualTo(2);
    }

    @Test
    void cancellationRequiresMetadataAndHistoryIsAppendOnly() {
        var order = order(customer, "cancel", "PLACED", "2");
        rejected("23514", "order_cancellation", () -> sql.update("UPDATE orders SET status='CANCELLED'"));
        sql.update("INSERT INTO order_history(order_id,version,new_status) VALUES (?,1,'PLACED')", order);
        rejected("55000", null, () -> sql.update("DELETE FROM order_history"));
        rejected("55000", null, () -> sql.update("UPDATE order_history SET reason='other'"));
        sql.update("UPDATE orders SET status='CANCELLED', cancellation_reason='request', cancelled_at=clock_timestamp()");
        assertThat(sql.queryForObject("SELECT version FROM orders", Long.class)).isEqualTo(2);
    }

    @Test
    void authenticatedPaymentLedgerHasOneMatchingEffect() {
        UUID order = ready();
        rejected("23503", "payment_matches_total", () -> payment("missing", order, "5", "APPLIED"));
        payment("rejected", order, "5", "REJECTED");
        payment("a", order, "500.00", "APPLIED");
        rejected("23505", "payment_events_pkey", () -> payment("a", order, "5", "REJECTED"));
        rejected("23505", "one_payment_per_order", () -> payment("b", order, "500", "APPLIED"));
        rejected("55000", null, () -> sql.update("DELETE FROM payment_events"));
        assertThat(count("payment_events")).isEqualTo(2);
    }

    @Test
    void rollbackLeavesNoPaymentOrOutboxEffect() {
        UUID order = ready();
        tx.executeWithoutResult(t -> {
            payment("a", order, "500", "APPLIED");
            emit(order);
            assertThat(count("payment_events")).isOne();
            assertThat(count("outbox")).isOne();
            t.setRollbackOnly();
        });
        assertThat(count("payment_events")).isZero();
        assertThat(count("outbox")).isZero();
    }

    private void emit(UUID order) {
        sql.update("""
                INSERT INTO outbox(aggregate_type,aggregate_id,aggregate_version,event_type,payload)
                VALUES ('ORDER',?,1,'PaymentConfirmed','{}')
                """, order);
    }

    @Test
    void committedPaymentAndOutboxPersistTogether() {
        UUID order = ready();
        tx.executeWithoutResult(t -> {
            payment("a", order, "500", "APPLIED");
            emit(order);
        });
        assertThat(count("payment_events")).isOne();
        assertThat(count("outbox")).isOne();
        rejected("23505", null, () -> emit(order));
        rejected("23514", "outbox_lease", () -> sql.update("UPDATE outbox SET status='LEASED'"));
    }

    @Test
    void reservationAndAssignmentShareBothUniqueConstraints() {
        UUID order = ready();
        UUID r = rider(1);
        UUID other = rider(1);
        UUID offer = offer(order, r, 1);
        rejected("23505", "one_offer_or_assignment", () -> offer(order, other, 1));
        rejected("23505", "one_occupant_per_slot", () -> offer(ready(), r, 1));
        accept(offer);
        rejected("23505", "one_offer_or_assignment", () -> offer(order, other, 1));
        rejected("23505", "one_occupant_per_slot", () -> offer(ready(), r, 1));
        rejected("23503", "offer_open_order", () -> sql.update("UPDATE orders SET status='DELIVERED' WHERE id=?", order));
        rejected("23514", null, () -> sql.update("UPDATE delivery_assignments SET rider_id=?", other));
        rejected("23514", null, () -> sql.update("UPDATE delivery_assignments SET order_id=?", ready()));
        rejected("23514", null, () -> sql.update("UPDATE delivery_assignments SET offer_id=gen_random_uuid()"));
        assertThat(id("SELECT offer_id FROM delivery_assignments WHERE order_id=?", order)).isEqualTo(offer);
    }

    @Test
    void expiryPreservesHistoryAndReleasesSlot() {
        UUID order = ready();
        UUID r = rider(1);
        UUID old = id("""
                INSERT INTO delivery_offers(order_id,rider_id,slot_no,attempt,offered_at,expires_at)
                VALUES (?,?,1,1,now()-interval '40 seconds',now()-interval '10 seconds') RETURNING id
                """, order, r);
        rejected("23514", "offer_acceptance", () -> accept(old));
        rejected("23514", "offer_acceptance", () -> sql.update(
                "UPDATE delivery_offers SET status='ACCEPTED', accepted_at=expires_at"));
        sql.update("UPDATE delivery_offers SET status='EXPIRED', released_at=clock_timestamp(), release_reason='EXPIRED'");
        offer(order, r, 1);
        assertThat(count("delivery_offers")).isEqualTo(2);
        rejected("23514", null, () -> sql.update("DELETE FROM delivery_offers WHERE id=?", old));
    }

    @Test
    void deliveryFreesSlotWithoutAllowingReassignment() {
        UUID r = rider(1);
        UUID order = ready();
        accept(offer(order, r, 1));
        sql.update("UPDATE delivery_offers SET picked_up_at=clock_timestamp()");
        sql.update("UPDATE delivery_offers SET released_at=clock_timestamp(), release_reason='DELIVERED'");
        rejected("23505", "one_offer_or_assignment", () -> offer(order, rider(1), 1));
        sql.update("UPDATE orders SET status='DELIVERED' WHERE id=?", order);
        offer(ready(), r, 1);
        assertThat(count("delivery_assignments")).isOne();
    }

    @Test
    void pendingCancellationAndInvalidTimes() {
        UUID order = ready();
        UUID r = rider(1);
        rejected("23514", "offer_deadline", () -> sql.update("""
                INSERT INTO delivery_offers(order_id,rider_id,slot_no,attempt,expires_at)
                VALUES (?,?,1,1,statement_timestamp())
                """, order, r));
        offer(order, r, 1);
        assertThat(sql.queryForObject("SELECT expires_at-offered_at=interval '30 seconds' FROM delivery_offers",
                Boolean.class)).isTrue();
        rejected("23514", "offer_lifecycle", () -> sql.update(
                "UPDATE delivery_offers SET status='EXPIRED', released_at=offered_at, release_reason='EXPIRED'"));
        sql.update("UPDATE delivery_offers SET status='CANCELLED', released_at=clock_timestamp(), release_reason='CANCELLED'");
        offer(ready(), r, 1);
    }

    @Test
    void leaseRecoveryFencesThePreviousOwner() throws IOException {
        UUID order = ready();
        enqueue(order);
        rejected("23505", "one_dispatch_per_order", () -> enqueue(order));
        rejected("23514", "dispatch_lease", () -> sql.update("UPDATE dispatch_jobs SET status='LEASED'"));
        var claim = sql.queryForMap(query("claim"), "one");
        rejected("23505", "one_dispatch_per_order", () -> enqueue(order));
        assertThat(sql.queryForList(query("reclaim"), "two")).isEmpty();
        sql.update("UPDATE dispatch_jobs SET lease_until=clock_timestamp()-interval '1 second'");
        assertThat(sql.queryForList(query("complete"), claim.get("id"), claim.get("lease_token"))).isEmpty();
        var recovered = sql.queryForMap(query("reclaim"), "two");
        assertThat(recovered.get("lease_token")).isNotEqualTo(claim.get("lease_token"));
        assertThat(sql.queryForList(query("complete"), claim.get("id"), claim.get("lease_token"))).isEmpty();
        assertThat(id(query("complete"), recovered.get("id"), recovered.get("lease_token")))
                .isEqualTo(claim.get("id"));
        assertThat(count("dispatch_jobs")).isOne();
    }
}
