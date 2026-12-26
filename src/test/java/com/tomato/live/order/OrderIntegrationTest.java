package com.tomato.live.order;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.tomato.live.auth.ActorTokens;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.auth.AuthenticatedActor.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS)
@ActiveProfiles("test")
@Testcontainers
class OrderIntegrationTest {
    @Container
    static final PostgreSQLContainer db = new PostgreSQLContainer(DockerImageName.parse(
            "postgis/postgis:17-3.6@sha256:1ac10b2551ba84ae05db8e7da477afcd0a3fede99bcb7705da2ee157390cb095")
            .asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("DB_URL", db::getJdbcUrl);
        properties.add("DB_USER", db::getUsername);
        properties.add("DB_PASSWORD", db::getPassword);
        String key = HexFormat.of().formatHex(new SecureRandom().generateSeed(32));
        properties.add("JWT_SIGNING_KEY", () -> key);
        String paymentKey = HexFormat.of().formatHex(new SecureRandom().generateSeed(32));
        properties.add("PAYMENT_WEBHOOK_SECRET", () -> paymentKey);
    }

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired ActorTokens tokens;
    @Autowired ObjectMapper json;
    private final HttpClient http = HttpClient.newHttpClient();
    private AuthenticatedActor customer, other, restaurant, anotherRestaurant, rider, otherRider, admin;

    @BeforeEach
    void fixtures() {
        jdbc.sql("TRUNCATE tomato.actors, tomato.outbox CASCADE").update();
        customer = actor(Role.CUSTOMER);
        other = actor(Role.CUSTOMER);
        restaurant = actor(Role.RESTAURANT);
        anotherRestaurant = actor(Role.RESTAURANT);
        rider = actor(Role.RIDER);
        otherRider = actor(Role.RIDER);
        admin = actor(Role.ADMIN);
        for (var owner : List.of(restaurant, anotherRestaurant)) {
            jdbc.sql("INSERT INTO tomato.restaurants(actor_id,location) VALUES (?, tomato.geo_point(77.4,23.2))")
                    .param(owner.id()).update();
        }
        for (var owner : List.of(rider, otherRider)) {
            jdbc.sql("INSERT INTO tomato.riders(actor_id,capacity,available) VALUES (?,1,true)")
                    .param(owner.id()).update();
        }
    }

    private AuthenticatedActor actor(Role role) {
        UUID id = jdbc.sql("INSERT INTO tomato.actors(role) VALUES (?) RETURNING id")
                .param(role.name()).query(UUID.class).single();
        return new AuthenticatedActor(id, role);
    }

    private String body() {
        return """
                {"restaurant_id":"%s","total":500.125,"dropoff":{"lat":23.25,"lng":77.42}}
                """.formatted(restaurant.id());
    }

    private HttpRequest request(String path, AuthenticatedActor actor, String key, String body) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/orders" + path))
                .timeout(Duration.ofSeconds(30)).header("X-Correlation-ID", "order-test");
        if (actor != null) {
            request.header("Authorization", "Bearer " + tokens.issue(actor));
        }
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return body == null ? request.GET().build() : request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private HttpResponse<String> send(String path, AuthenticatedActor actor, String key, String body) throws Exception {
        return http.send(request(path, actor, key, body), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode ok(HttpResponse<String> response, int status, OrderStatus state) {
        assertThat(response.statusCode()).isEqualTo(status);
        JsonNode result = json.readTree(response.body());
        assertThat(result.propertyNames()).contains("id", "status", "total");
        assertThat(result.path("status").asString()).isEqualTo(state.name());
        assertThat(result.get("total").decimalValue()).isEqualByComparingTo("500.125");
        return result;
    }

    private void error(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        var body = json.readTree(response.body());
        assertThat(body.path("status").asInt()).isEqualTo(status);
        assertThat(body.path("correlationId").asString()).isEqualTo("order-test");
        assertThat(body.has("trace") || body.has("exception")).isFalse();
    }

    private UUID create(String key) throws Exception {
        return UUID.fromString(ok(send("", customer, key, body()), 201, OrderStatus.PLACED).get("id").asString());
    }

    private HttpResponse<String> status(UUID id, AuthenticatedActor actor, OrderStatus next) throws Exception {
        return send("/" + id + "/status", actor, null, "{\"status\":\"" + next + "\"}");
    }

    private int count(String table) {
        return jdbc.sql("SELECT count(*) FROM tomato." + table).query(Integer.class).single();
    }

    private void pay(UUID id) {
        jdbc.sql("""
                INSERT INTO tomato.payment_events(provider_event_id,event_type,order_id,amount,payload_hash,outcome)
                VALUES (?,'payment.succeeded',?,500.125,sha256('test-payment'),'APPLIED')
                """).params(UUID.randomUUID().toString(), id).update();
    }

    private UUID ready(String key) throws Exception {
        UUID id = create(key);
        pay(id);
        ok(status(id, restaurant, OrderStatus.ACCEPTED), 200, OrderStatus.ACCEPTED);
        ok(status(id, restaurant, OrderStatus.READY), 200, OrderStatus.READY);
        return id;
    }

    private UUID offer(UUID order, boolean accepted) {
        UUID id = jdbc.sql("""
                INSERT INTO tomato.delivery_offers(order_id,rider_id,slot_no,attempt)
                VALUES (?,?,1,1) RETURNING id
                """).params(order, rider.id()).query(UUID.class).single();
        if (accepted) {
            jdbc.sql("UPDATE tomato.delivery_offers SET status='ACCEPTED',accepted_at=clock_timestamp() WHERE id=?")
                    .param(id).update();
        }
        return id;
    }

    @Test
    void createRetrieveAndCanonicalReplayAfterRestaurantMovesAndOrderAdvances() throws Exception {
        UUID id = create("one");
        assertThat(jdbc.sql("""
                SELECT customer_id=? AND ST_X(pickup::geometry)=77.4 AND ST_Y(pickup::geometry)=23.2
                FROM tomato.orders WHERE id=?
                """).params(customer.id(), id).query(Boolean.class).single()).isTrue();
        pay(id);
        ok(status(id, restaurant, OrderStatus.ACCEPTED), 200, OrderStatus.ACCEPTED);
        jdbc.sql("UPDATE tomato.restaurants SET location=tomato.geo_point(78,24) WHERE actor_id=?")
                .param(restaurant.id()).update();
        var equivalent = """
                {"restaurant_id":"%s","total":500.1250,"delivery_latitude":23.250,"delivery_longitude":77.420}
                """.formatted(restaurant.id());
        assertThat(ok(send("", customer, "one", equivalent), 201, OrderStatus.PLACED).get("id").asString())
                .isEqualTo(id.toString());
        for (var owner : List.of(customer, restaurant, admin)) {
            ok(send("/" + id, owner, null, null), 200, OrderStatus.ACCEPTED);
        }
        error(send("", customer, "one", body().replace("500.125", "501")), 409);
        error(send("", customer, "one", body().replace("23.25", "23.26")), 409);
        error(send("", customer, "one", body().replace(restaurant.id().toString(), anotherRestaurant.id().toString())), 409);
        assertThat(count("orders")).isOne();
        assertThat(count("order_history")).isEqualTo(2);
        assertThat(count("outbox")).isEqualTo(2);
        assertThat(ok(send("", other, "one", body()), 201, OrderStatus.PLACED).get("id").asString())
                .isNotEqualTo(id.toString());
    }

    @Test
    void explicitPickupIsNormalizedAndStored() throws Exception {
        var first = body().replace("\"dropoff\"", "\"pickup\":{\"latitude\":23.3,\"longitude\":77.5},\"dropoff\"");
        var second = body().replace("\"dropoff\"", "\"pickup_lat\":23.30,\"pickup_lng\":77.50,\"destination\"");
        String id = ok(send("", customer, "pickup", first), 201, OrderStatus.PLACED).get("id").asString();
        assertThat(ok(send("", customer, "pickup", second), 201, OrderStatus.PLACED).get("id").asString()).isEqualTo(id);
        assertThat(jdbc.sql("SELECT ST_X(pickup::geometry)=77.5 AND ST_Y(pickup::geometry)=23.3 FROM tomato.orders")
                .query(Boolean.class).single()).isTrue();
        error(send("", customer, "pickup", body()), 409);
    }

    @Test
    void validatesKeyAmountCoordinatesAndIdentity() throws Exception {
        error(send("", customer, null, body()), 400);
        error(send("", customer, "a".repeat(257), body()), 400);
        error(send("", customer, "", body()), 400);
        error(send("", null, "valid", body()), 401);
        error(send("", restaurant, "valid", body()), 403);
        for (String invalid : List.of("{}", "null", body().replace("500.125", "-1"),
                body().replace("500.125", "1000000000000000000"),
                body().replace("500.125", "1.0000001"), body().replace("500.125", "\"500.125\""),
                body().replace("23.25", "91"), body().replace("77.42", "-181"),
                body().replace(",\"lng\":77.42", ""),
                body().replace("\"dropoff\"", "\"delivery_lat\":22,\"delivery_lng\":77.42,\"dropoff\""),
                body().replace("\"dropoff\"", "\"customer_id\":\"" + other.id() + "\",\"dropoff\""),
                body().replace(restaurant.id().toString(), rider.id().toString()),
                body().replace(restaurant.id().toString(), UUID.randomUUID().toString()),
                body() + body())) {
            error(send("", customer, "valid", invalid), 400);
        }
        assertThat(count("orders")).isZero();
        assertThat(count("order_history")).isZero();
        assertThat(count("outbox")).isZero();
    }

    @Test
    void entireLifecycleRequiresPaymentOwnershipAndAssignment() throws Exception {
        UUID id = create("cycle");
        error(status(id, restaurant, OrderStatus.ACCEPTED), 409);
        jdbc.sql("""
                INSERT INTO tomato.payment_events(provider_event_id,event_type,order_id,amount,payload_hash,outcome)
                VALUES ('rejected-payment','payment.succeeded',?,500,sha256('invalid'),'REJECTED')
                """).param(id).update();
        error(status(id, restaurant, OrderStatus.ACCEPTED), 409);
        error(status(id, customer, OrderStatus.ACCEPTED), 403);
        error(status(id, anotherRestaurant, OrderStatus.ACCEPTED), 403);
        error(send("/" + id, other, null, null), 403);
        error(status(id, restaurant, OrderStatus.READY), 409);
        pay(id);
        ok(status(id, restaurant, OrderStatus.ACCEPTED), 200, OrderStatus.ACCEPTED);
        error(status(id, restaurant, OrderStatus.ACCEPTED), 409);
        ok(status(id, restaurant, OrderStatus.READY), 200, OrderStatus.READY);
        error(status(id, restaurant, OrderStatus.READY), 409);
        assertThat(count("dispatch_jobs")).isOne();
        error(status(id, rider, OrderStatus.PICKED_UP), 403);
        UUID offer = offer(id, false);
        error(status(id, rider, OrderStatus.PICKED_UP), 403);
        jdbc.sql("UPDATE tomato.delivery_offers SET status='ACCEPTED',accepted_at=clock_timestamp() WHERE id=?")
                .param(offer).update();
        ok(send("/" + id, rider, null, null), 200, OrderStatus.READY);
        error(status(id, otherRider, OrderStatus.PICKED_UP), 403);
        error(status(id, rider, OrderStatus.DELIVERED), 409);
        error(status(id, restaurant, OrderStatus.PICKED_UP), 403);
        ok(status(id, rider, OrderStatus.PICKED_UP), 200, OrderStatus.PICKED_UP);
        error(status(id, customer, OrderStatus.CANCELLED), 409);
        error(status(id, admin, OrderStatus.CANCELLED), 409);
        ok(status(id, rider, OrderStatus.DELIVERED), 200, OrderStatus.DELIVERED);
        error(send("/" + id, rider, null, null), 403);
        error(status(id, restaurant, OrderStatus.CANCELLED), 409);
        assertThat(count("order_history")).isEqualTo(5);
        assertThat(count("outbox")).isEqualTo(5);
        assertThat(count("delivery_offers WHERE picked_up_at IS NOT NULL AND release_reason='DELIVERED' AND released_at IS NOT NULL")).isOne();
        offer(ready("reuse"), false);
    }

    @Test
    void cancellationReleasesPendingAndAcceptedOffersAndFencesLease() throws Exception {
        UUID pending = ready("pending");
        offer(pending, false);
        jdbc.sql("""
                UPDATE tomato.dispatch_jobs SET status='LEASED',worker_id='worker',lease_token=gen_random_uuid(),
                lease_until=clock_timestamp()+interval '20 seconds' WHERE order_id=?
                """).param(pending).update();
        error(status(pending, other, OrderStatus.CANCELLED), 403);
        ok(status(pending, customer, OrderStatus.CANCELLED), 200, OrderStatus.CANCELLED);
        assertThat(count("delivery_offers WHERE status='CANCELLED' AND released_at IS NOT NULL")).isOne();
        assertThat(count("dispatch_jobs WHERE status='CANCELLED' AND lease_token IS NULL AND worker_id IS NULL")).isOne();

        UUID accepted = ready("accepted");
        offer(accepted, true);
        error(status(accepted, rider, OrderStatus.CANCELLED), 403);
        ok(status(accepted, admin, OrderStatus.CANCELLED), 200, OrderStatus.CANCELLED);
        assertThat(count("delivery_offers WHERE status='ACCEPTED' AND release_reason='CANCELLED' AND released_at IS NOT NULL")).isOne();
        error(status(accepted, admin, OrderStatus.CANCELLED), 409);
        assertThat(count("orders WHERE cancelled_by IS NOT NULL AND cancellation_reason IS NOT NULL")).isEqualTo(2);
        UUID placed = create("placed");
        ok(status(placed, restaurant, OrderStatus.CANCELLED), 200, OrderStatus.CANCELLED);
        UUID paid = create("paid");
        pay(paid);
        ok(status(paid, restaurant, OrderStatus.ACCEPTED), 200, OrderStatus.ACCEPTED);
        ok(status(paid, customer, OrderStatus.CANCELLED), 200, OrderStatus.CANCELLED);
    }

    private List<HttpResponse<String>> race(HttpRequest first, HttpRequest second) throws Exception {
        var a = http.sendAsync(first, HttpResponse.BodyHandlers.ofString());
        var b = http.sendAsync(second, HttpResponse.BodyHandlers.ofString());
        CompletableFuture.allOf(a,b).get(30, TimeUnit.SECONDS);
        return List.of(a.join(), b.join());
    }

    @Test
    void concurrentCreationCommitsOneOrderAndOneEvent() throws Exception {
        var responses = race(request("", customer, "race", body()), request("", customer, "race", body()));
        var first = ok(responses.get(0), 201, OrderStatus.PLACED);
        var second = ok(responses.get(1), 201, OrderStatus.PLACED);
        assertThat(first.get("id")).isEqualTo(second.get("id"));
        assertThat(count("orders")).isOne();
        assertThat(count("order_history")).isOne();
        assertThat(count("outbox")).isOne();
    }

    @Test
    void concurrentReadyCommitsOneJobAndTransition() throws Exception {
        UUID id = create("race");
        pay(id);
        ok(status(id, restaurant, OrderStatus.ACCEPTED), 200, OrderStatus.ACCEPTED);
        String path = "/" + id + "/status";
        String ready = "{\"status\":\"READY\"}";
        var responses = race(request(path, restaurant, null, ready), request(path, restaurant, null, ready));
        assertThat(responses.stream().map(HttpResponse::statusCode).toList()).containsExactlyInAnyOrder(200,409);
        assertThat(count("dispatch_jobs")).isOne();
        assertThat(count("order_history")).isEqualTo(3);
        assertThat(count("outbox")).isEqualTo(3);
    }

    @Test
    void concurrentCancelAndPickupCannotBothWin() throws Exception {
        UUID id = ready("race");
        offer(id, true);
        String path = "/" + id + "/status";
        var responses = race(request(path, customer, null, "{\"status\":\"CANCELLED\"}"),
                request(path, rider, null, "{\"status\":\"PICKED_UP\"}"));
        assertThat(responses.stream().filter(r -> r.statusCode() == 200).count()).isOne();
        assertThat(responses.stream().filter(r -> r.statusCode() != 200).map(HttpResponse::statusCode).toList())
                .allMatch(code -> code == 403 || code == 409);
        String state = jdbc.sql("SELECT status FROM tomato.orders WHERE id=?").param(id).query(String.class).single();
        if (state.equals("CANCELLED")) {
            assertThat(count("delivery_offers WHERE release_reason='CANCELLED' AND picked_up_at IS NULL")).isOne();
            assertThat(count("dispatch_jobs WHERE status='CANCELLED'")).isOne();
        } else {
            assertThat(state).isEqualTo("PICKED_UP");
            assertThat(count("delivery_offers WHERE released_at IS NULL AND picked_up_at IS NOT NULL")).isOne();
        }
        assertThat(count("order_history")).isEqualTo(4);
        assertThat(count("outbox")).isEqualTo(4);
    }

    @Test
    void invalidStatusPayloadsAreRejected() throws Exception {
        UUID id = create("invalid");
        for (String body : List.of("{}", "{\"status\":null}", "{\"status\":\"UNKNOWN\"}",
                "{\"status\":1}", "{\"status\":\"CANCELLED\",\"reason\":\"\"}",
                "{\"status\":\"ACCEPTED\",\"actor_id\":\"" + restaurant.id() + "\"}")) {
            error(send("/" + id + "/status", restaurant, null, body), 400);
        }
        assertThat(count("order_history")).isOne();
    }

    @Test
    void failedOutboxInsertRollsBackOrderAndReadyJob() throws Exception {
        jdbc.sql("ALTER TABLE tomato.outbox ADD CONSTRAINT reject_event CHECK (false) NOT VALID").update();
        try {
            error(send("", customer, "rollback", body()), 500);
            assertThat(count("orders")).isZero();
            assertThat(count("order_history")).isZero();
        } finally {
            jdbc.sql("ALTER TABLE tomato.outbox DROP CONSTRAINT reject_event").update();
        }
        UUID id = create("rollback");
        pay(id);
        ok(status(id, restaurant, OrderStatus.ACCEPTED), 200, OrderStatus.ACCEPTED);
        jdbc.sql("ALTER TABLE tomato.outbox ADD CONSTRAINT reject_event CHECK (false) NOT VALID").update();
        try {
            error(status(id, restaurant, OrderStatus.READY), 500);
            ok(send("/" + id, customer, null, null), 200, OrderStatus.ACCEPTED);
            assertThat(count("dispatch_jobs")).isZero();
            assertThat(count("order_history")).isEqualTo(2);
            assertThat(count("outbox")).isEqualTo(2);
        } finally {
            jdbc.sql("ALTER TABLE tomato.outbox DROP CONSTRAINT reject_event").update();
        }
        ok(status(id, restaurant, OrderStatus.READY), 200, OrderStatus.READY);
    }
}
