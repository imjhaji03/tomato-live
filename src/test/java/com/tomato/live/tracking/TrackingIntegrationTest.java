package com.tomato.live.tracking;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import com.tomato.live.auth.ActorTokens;
import com.tomato.live.auth.AuthenticatedActor.Role;
import com.tomato.live.dispatch.OfferFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@TestPropertySource(properties = {
        "tomato.tracking.refresh-ms=100", "tomato.tracking.heartbeat-ms=300",
        "tomato.tracking.max-subscribers=3", "tomato.tracking.stream-timeout-seconds=20"
})
class TrackingIntegrationTest extends OfferFixture {
    @Autowired TrackingStreams streams;
    @Autowired EtaService eta;
    @Autowired TransactionTemplate transaction;
    @Value("${tomato.jwt.signing-key}") String key;
    private final HttpClient client = HttpClient.newHttpClient();

    private HttpResponse<InputStream> request(UUID order, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/orders/" + order + "/track"))
                .timeout(Duration.ofSeconds(6)).header("Accept", "text/event-stream");
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    private void expectStatus(UUID order, String token, int status) throws Exception {
        var response = request(order, token);
        try (var body = response.body()) {
            assertThat(response.statusCode()).isEqualTo(status);
        }
    }

    private Stream connect(UUID order) throws Exception {
        return connect(order, tokens.issue(customer));
    }

    private Stream connect(UUID order, String token) throws Exception {
        var response = request(order, token);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/event-stream");
        assertThat(response.headers().firstValue("X-Accel-Buffering")).contains("no");
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        return new Stream(response.body());
    }

    @AfterEach
    void cleanup() {
        await().atMost(Duration.ofSeconds(6)).until(() -> streams.subscriberCount() == 0);
    }

    @Test
    void ownersOnlyAndInitialSnapshotHidesPendingReservation() throws Exception {
        UUID order = ready();
        dispatch(order);
        expectStatus(order, null, 401);
        expectStatus(order, tokens.issue(actor(Role.CUSTOMER)), 403);
        expectStatus(order, tokens.issue(rider), 403);
        expectStatus(order, tokens.issue(restaurant), 403);
        try (var stream = connect(order)) {
            var snapshot = stream.next();
            assertThat(snapshot.get("order_id").asString()).isEqualTo(order.toString());
            assertThat(snapshot.get("status").asString()).isEqualTo("READY");
            assertThat(snapshot.get("rider_id").isNull()).isTrue();
            assertThat(snapshot.get("rider_location").isNull()).isTrue();
            assertThat(snapshot.get("eta_seconds").isNull()).isTrue();
            assertThat(snapshot.get("eta_reason").asString()).isEqualTo("UNASSIGNED");
            assertThat(stream.line()).startsWith(":");
        }
    }

    @Test
    void liveAssignmentMovementPickupDeliveryAndReconnect() throws Exception {
        UUID order = ready();
        UUID offer = dispatch(order);
        try (var stream = connect(order)) {
            stream.next();
            ok(accept(offer));
            var assigned = stream.until(n -> !n.get("rider_id").isNull());
            assertThat(assigned.get("rider_id").asString()).isEqualTo(rider.id().toString());
            assertThat(assigned.get("location_freshness").asString()).isEqualTo("FRESH");
            long initialEta = assigned.get("eta_seconds").asLong();
            ok(send(rider, "riders/" + rider.id() + "/location", "{\"lat\":23,\"lng\":77.020}"));
            var moved = stream.until(n -> n.at("/rider_location/lng").asDouble() > 77.01);
            assertThat(moved.get("eta_seconds").asLong()).isGreaterThan(initialEta);
            long beforePickup = moved.get("eta_seconds").asLong();
            ok(change(rider, order, "PICKED_UP"));
            var picked = stream.until(n -> n.get("status").asString().equals("PICKED_UP"));
            assertThat(picked.get("eta_seconds").asLong()).isLessThan(beforePickup);
            assertThat(picked.get("eta_minutes").asLong()).isEqualTo(Math.ceilDiv(picked.get("eta_seconds").asLong(), 60));
            try (var reconnect = connect(order)) {
                assertThat(reconnect.next()).isEqualTo(picked);
            }
            ok(change(rider, order, "DELIVERED"));
            var delivered = stream.until(n -> n.get("status").asString().equals("DELIVERED"));
            assertThat(delivered.get("rider_location").isNull()).isTrue();
            assertThat(delivered.get("rider_id").isNull()).isTrue();
            assertThat(delivered.get("eta_seconds").asLong()).isZero();
            stream.end();
        }
        try (var terminal = connect(order)) {
            assertThat(terminal.next().get("status").asString()).isEqualTo("DELIVERED");
            terminal.end();
        }
    }

    @Test
    void staleAndMissingLocationsAndCancelledSnapshot() throws Exception {
        UUID order = ready();
        ok(accept(dispatch(order)));
        try (var stream = connect(order)) {
            assertThat(stream.next().get("location_freshness").asString()).isEqualTo("FRESH");
            jdbc.sql("UPDATE tomato.rider_locations SET received_at=clock_timestamp()-interval '61 seconds'")
                    .update();
            var stale = stream.until(n -> n.get("location_freshness").asString().equals("STALE"));
            assertThat(stale.get("eta_seconds").isNull()).isTrue();
            assertThat(stale.get("eta_reason").asString()).isEqualTo("LOCATION_STALE");
            jdbc.sql("DELETE FROM tomato.rider_locations").update();
            var missing = stream.until(n -> n.get("location_freshness").asString().equals("MISSING"));
            assertThat(missing.get("rider_location").isNull()).isTrue();
            assertThat(missing.get("eta_reason").asString()).isEqualTo("LOCATION_MISSING");
            ok(change(customer, order, "CANCELLED"));
            var cancelled = stream.until(n -> n.get("status").asString().equals("CANCELLED"));
            assertThat(cancelled.get("rider_id").isNull()).isTrue();
            assertThat(cancelled.get("eta_seconds").isNull()).isTrue();
            assertThat(cancelled.get("eta_reason").asString()).isEqualTo("ORDER_CANCELLED");
            stream.end();
        }
    }

    @Test
    void simultaneousSubscribersAreIsolatedAndCapacityIsBounded() throws Exception {
        UUID first = ready();
        var firstCustomer = customer;
        customer = actor(Role.CUSTOMER);
        UUID second = ready();
        try (var a = connect(first, tokens.issue(firstCustomer));
             var b = connect(second);
             var c = connect(second)) {
            assertThat(a.next().get("order_id").asString()).isEqualTo(first.toString());
            assertThat(b.next().get("order_id").asString()).isEqualTo(second.toString());
            assertThat(c.next().get("order_id").asString()).isEqualTo(second.toString());
            expectStatus(second, tokens.issue(firstCustomer), 403);
            expectStatus(second, tokens.issue(customer), 503);
            ok(change(customer, second, "CANCELLED"));
            assertThat(b.next().get("status").asString()).isEqualTo("CANCELLED");
            assertThat(c.next().get("status").asString()).isEqualTo("CANCELLED");
            b.end();
            c.end();
            assertThat(a.line()).startsWith(":");
            assertThat(eta.forCustomer(customer, first)).isEmpty();
        }
    }

    @Test
    void rolledBackLocationIsNeverStreamed() throws Exception {
        UUID order = ready();
        ok(accept(dispatch(order)));
        try (var stream = connect(order)) {
            var initial = stream.next();
            transaction.executeWithoutResult(tx -> {
                jdbc.sql("UPDATE tomato.rider_locations SET position=tomato.geo_point(77.015,23), received_at=clock_timestamp()")
                        .update();
                try {
                    assertThat(stream.line()).startsWith(":");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                tx.setRollbackOnly();
            });
            assertThat(eta.forCustomer(customer, order).orElseThrow().riderLocation().lng())
                    .isEqualTo(initial.at("/rider_location/lng").asDouble());
        }
    }

    @Test
    void revocationAndJwtExpiryCloseActiveStreams() throws Exception {
        UUID order = ready();
        try (var stream = connect(order)) {
            stream.next();
            jdbc.sql("UPDATE tomato.actors SET enabled=false WHERE id=?").param(customer.id()).update();
            stream.end();
        }
        jdbc.sql("UPDATE tomato.actors SET enabled=true WHERE id=?").param(customer.id()).update();
        try (var stream = connect(order, new ActorTokens(key, 3).issue(customer))) {
            stream.next();
            stream.end();
        }
    }

    private class Stream implements AutoCloseable {
        private final InputStream input;
        private final ArrayBlockingQueue<String> lines = new ArrayBlockingQueue<>(128);
        private final Thread reader;

        Stream(InputStream input) {
            this.input = input;
            reader = Thread.ofVirtual().start(() -> {
                try (var text = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = text.readLine()) != null) {
                        if (!line.isEmpty()) {
                            lines.put(line);
                        }
                    }
                } catch (IOException ignored) {
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    lines.offer("EOF");
                }
            });
        }

        String line() throws InterruptedException {
            String line = lines.poll(7, TimeUnit.SECONDS);
            assertThat(line).as("SSE line").isNotNull();
            return line;
        }

        JsonNode next() throws InterruptedException {
            return until(n -> true);
        }

        JsonNode until(Predicate<JsonNode> condition) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
            while (System.nanoTime() < deadline) {
                String line = line();
                assertThat(line).isNotEqualTo("EOF");
                if (line.startsWith("data:")) {
                    var value = json.readTree(line.substring(5));
                    if (condition.test(value)) {
                        return value;
                    }
                }
            }
            throw new AssertionError("Expected snapshot did not arrive");
        }

        void end() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
            while (System.nanoTime() < deadline) {
                if (line().equals("EOF")) {
                    return;
                }
            }
            throw new AssertionError("Stream did not close");
        }

        @Override
        public void close() throws IOException {
            input.close();
            reader.interrupt();
        }
    }
}
