package com.tomato.live.payment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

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
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS)
@ActiveProfiles("test")
@Testcontainers
class PaymentWebhookIntegrationTest {
    @Container
    static final PostgreSQLContainer db = new PostgreSQLContainer(DockerImageName.parse(
            "postgis/postgis:17-3.6@sha256:1ac10b2551ba84ae05db8e7da477afcd0a3fede99bcb7705da2ee157390cb095")
            .asCompatibleSubstituteFor("postgres"));

    private static final String JWT_KEY = randomKey();
    private static final String SECRET = randomKey();

    private static String randomKey() {
        return HexFormat.of().formatHex(new SecureRandom().generateSeed(32));
    }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("DB_URL", db::getJdbcUrl);
        properties.add("DB_USER", db::getUsername);
        properties.add("DB_PASSWORD", db::getPassword);
        properties.add("JWT_SIGNING_KEY", () -> JWT_KEY);
        properties.add("PAYMENT_WEBHOOK_SECRET", () -> SECRET);
    }

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired ActorTokens tokens;
    @Autowired ObjectMapper json;
    private final HttpClient http = HttpClient.newHttpClient();
    private AuthenticatedActor restaurant;
    private AuthenticatedActor customer;
    private UUID order;

    @BeforeEach
    void fixtures() throws Exception {
        jdbc.sql("TRUNCATE tomato.actors, tomato.outbox CASCADE").update();
        restaurant = actor(Role.RESTAURANT);
        customer = actor(Role.CUSTOMER);
        jdbc.sql("INSERT INTO tomato.restaurants(actor_id,location) VALUES (?,tomato.geo_point(77,23))")
                .param(restaurant.id()).update();
        order = create();
    }

    private AuthenticatedActor actor(Role role) {
        UUID id = jdbc.sql("INSERT INTO tomato.actors(role) VALUES (?) RETURNING id")
                .param(role.name()).query(UUID.class).single();
        return new AuthenticatedActor(id, role);
    }

    private UUID create() throws Exception {
        var request = HttpRequest.newBuilder(uri("/api/orders"))
                .header("Authorization", "Bearer " + tokens.issue(customer))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"restaurant_id":"%s","total":500,"dropoff":{"lat":23.2,"lng":77.4}}
                        """.formatted(restaurant.id()))).build();
        var response = send(request);
        assertThat(response.statusCode()).isEqualTo(201);
        return UUID.fromString(json.readTree(response.body()).get("id").asString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private String event(String id, UUID orderId, String amount) {
        return """
                {"id":"%s","type":"payment.succeeded","data":{"order_id":"%s","amount":%s}}
                """.formatted(id, orderId, amount);
    }

    private static String sign(String body, long timestamp, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(digest);
    }

    private static String sign(String body) throws Exception {
        return sign(body, Instant.now().getEpochSecond(), SECRET);
    }

    private HttpRequest request(String body, String... signatures) {
        var builder = HttpRequest.newBuilder(uri("/api/payments/webhook")).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json").header("X-Correlation-ID", "payment-test");
        for (String signature : signatures) {
            builder.header("X-Signature", signature);
        }
        return builder.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> signed(String body) throws Exception {
        return send(request(body, sign(body)));
    }

    private HttpResponse<String> status(AuthenticatedActor actor, String state) throws Exception {
        return send(HttpRequest.newBuilder(uri("/api/orders/" + order + "/status"))
                .header("Authorization", "Bearer " + tokens.issue(actor))
                .header("Content-Type", "application/json").header("X-Correlation-ID", "payment-test")
                .POST(HttpRequest.BodyPublishers.ofString("{\"status\":\"" + state + "\"}")).build());
    }

    private void error(HttpResponse<String> response, int code) {
        assertThat(response.statusCode()).isEqualTo(code);
        var body = json.readTree(response.body());
        assertThat(body.path("status").asInt()).isEqualTo(code);
        assertThat(body.path("correlationId").asString()).isEqualTo("payment-test");
        assertThat(body.has("trace") || body.has("exception")).isFalse();
        assertThat(response.body()).doesNotContain(SECRET);
    }

    private String acknowledgement(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body()).get("status").asString();
    }

    private int count(String table) {
        return jdbc.sql("SELECT count(*) FROM tomato." + table).query(Integer.class).single();
    }

    private String orderState() {
        return jdbc.sql("SELECT status FROM tomato.orders WHERE id=?").param(order).query(String.class).single();
    }

    private void assertEffects(int applied) {
        assertThat(count("payment_events WHERE outcome='APPLIED'")).isEqualTo(applied);
        assertThat(count("outbox WHERE aggregate_type='PAYMENT' AND event_type='PaymentApplied'"))
                .isEqualTo(applied);
    }

    @Test
    void signedPaymentKeepsPlacedOrderAndEnablesRestaurantAcceptance() throws Exception {
        error(status(restaurant, "ACCEPTED"), 409);
        String body = event("success", order, "500.000");
        assertThat(acknowledgement(signed(body))).isEqualTo("applied");
        assertThat(orderState()).isEqualTo("PLACED");
        assertThat(count("order_history")).isOne();
        assertThat(count("outbox WHERE aggregate_type='ORDER' AND aggregate_version=1")).isOne();
        assertThat(jdbc.sql("""
                SELECT payload_hash=sha256(?::bytea) FROM tomato.payment_events WHERE provider_event_id='success'
                """).param(body.getBytes(StandardCharsets.UTF_8)).query(Boolean.class).single()).isTrue();
        assertThat(count("outbox WHERE aggregate_type='PAYMENT' AND aggregate_version=1")).isOne();
        assertThat(status(restaurant, "ACCEPTED").statusCode()).isEqualTo(200);
        assertThat(orderState()).isEqualTo("ACCEPTED");
        assertThat(count("outbox WHERE aggregate_type='ORDER'")).isEqualTo(2);
        assertEffects(1);
    }

    @Test
    void missingMalformedAndForgedSignaturesFailBeforeParsing() throws Exception {
        String body = event("invalid-signature", order, "500");
        long now = Instant.now().getEpochSecond();
        error(send(request(body)), 401);
        for (String header : List.of("v1=abc", "t=abc,v1=abc", "t=" + now + ",v1=" + "z".repeat(64),
                "t=9999999999999999999,v1=" + "0".repeat(64),
                sign(body, now, randomKey()), sign(body) + ",t=" + now)) {
            error(send(request(body, header)), 401);
        }
        error(send(request(body, sign(body), sign(body))), 401);
        error(send(request("{bad json", sign(body))), 401);
        error(signed("{bad json"), 400);
        assertThat(count("payment_events")).isZero();
        assertEffects(0);
    }

    @Test
    void validatesExactRawBytesIncludingWhitespaceAndUnicode() throws Exception {
        String body = event("paiement-é", order, "500");
        String signature = sign(body);
        error(send(request(body.strip(), signature)), 401);
        error(send(request(body.replace("500", "501"), signature)), 401);
        assertThat(acknowledgement(send(request(body, signature)))).isEqualTo("applied");
        assertEffects(1);
    }

    @Test
    void staleAndFutureSignaturesAreRejectedEvenForDuplicateEvents() throws Exception {
        String body = event("timestamp", order, "500");
        long now = Instant.now().getEpochSecond();
        for (long timestamp : List.of(now - 301, now + 600)) {
            error(send(request(body, sign(body, timestamp, SECRET))), 401);
        }
        assertThat(acknowledgement(signed(body))).isEqualTo("applied");
        error(send(request(body, sign(body, now - 600, SECRET))), 401);
        assertEffects(1);
    }

    @Test
    void validRetryIsDuplicateAndChangedBytesOrOrderConflict() throws Exception {
        String body = event("same", order, "500");
        assertThat(acknowledgement(signed(body))).isEqualTo("applied");
        assertThat(acknowledgement(signed(body))).isEqualTo("duplicate");
        error(signed(body.strip()), 409);
        error(signed(event("same", UUID.randomUUID(), "500")), 409);
        error(signed(event("same", order, "500.0")), 409);
        assertThat(count("payment_events")).isOne();
        assertEffects(1);
    }

    private List<HttpResponse<String>> race(String first, String second) throws Exception {
        var a = http.sendAsync(request(first, sign(first)), HttpResponse.BodyHandlers.ofString());
        var b = http.sendAsync(request(second, sign(second)), HttpResponse.BodyHandlers.ofString());
        CompletableFuture.allOf(a, b).get(30, TimeUnit.SECONDS);
        return List.of(a.join(), b.join());
    }

    @Test
    void concurrentDuplicateDeliveryCommitsOnce() throws Exception {
        String body = event("race", order, "500");
        var responses = race(body, body);
        assertThat(responses.stream().map(this::acknowledgement).toList())
                .containsExactlyInAnyOrder("applied", "duplicate");
        assertThat(count("payment_events")).isOne();
        assertEffects(1);
    }

    @Test
    void concurrentDistinctEventsHaveOnePaymentEffect() throws Exception {
        var responses = race(event("race-first", order, "500"), event("race-second", order, "500"));
        assertThat(responses.stream().map(this::acknowledgement).toList())
                .containsExactlyInAnyOrder("applied", "duplicate");
        assertThat(count("payment_events WHERE outcome='IGNORED' AND reason_code='ALREADY_PAID'")).isOne();
        assertEffects(1);
    }

    @Test
    void concurrentEventIdReuseAcrossOrdersRejectsOne() throws Exception {
        UUID secondOrder = create();
        var responses = race(event("global-race", order, "500"), event("global-race", secondOrder, "500"));
        assertThat(responses.stream().map(HttpResponse::statusCode).toList()).containsExactlyInAnyOrder(200,409);
        responses.stream().filter(r -> r.statusCode() == 409).forEach(r -> error(r, 409));
        assertThat(count("payment_events")).isOne();
        assertEffects(1);
    }

    @Test
    void incorrectAmountIsRejectedAndAuditedWithoutPayment() throws Exception {
        String body = event("wrong-amount", order, "500.000001");
        error(signed(body), 400);
        error(signed(body), 400);
        error(signed(event("wrong-amount", order, "500")), 409);
        assertThat(count("payment_events WHERE outcome='REJECTED' AND reason_code='AMOUNT_MISMATCH'")).isOne();
        error(status(restaurant, "ACCEPTED"), 409);
        assertEffects(0);
        assertThat(acknowledgement(signed(event("new-correct", order, "500")))).isEqualTo("applied");
        assertEffects(1);
    }

    @Test
    void unknownAndCancelledOrdersCannotBePaid() throws Exception {
        error(signed(event("unknown", UUID.randomUUID(), "500")), 404);
        assertThat(status(customer, "CANCELLED").statusCode()).isEqualTo(200);
        String body = event("cancelled", order, "500");
        error(signed(body), 409);
        error(signed(body), 409);
        assertThat(count("payment_events WHERE outcome='REJECTED' AND reason_code='CANCELLED'")).isOne();
        assertEffects(0);
    }

    @Test
    void successfulRetryAfterCancellationDoesNotReapplyPayment() throws Exception {
        String body = event("before-cancel", order, "500");
        assertThat(acknowledgement(signed(body))).isEqualTo("applied");
        assertThat(status(customer, "CANCELLED").statusCode()).isEqualTo(200);
        assertThat(acknowledgement(signed(body))).isEqualTo("duplicate");
        error(signed(event("after-cancel", order, "500")), 409);
        assertEffects(1);
    }

    @Test
    void concurrentCancellationAndPaymentSerializeOnOrder() throws Exception {
        String body = event("cancel-race", order, "500");
        var payment = http.sendAsync(request(body, sign(body)), HttpResponse.BodyHandlers.ofString());
        var cancellation = http.sendAsync(HttpRequest.newBuilder(uri("/api/orders/" + order + "/status"))
                .header("Authorization", "Bearer " + tokens.issue(customer))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"status\":\"CANCELLED\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        CompletableFuture.allOf(payment, cancellation).get(30, TimeUnit.SECONDS);
        assertThat(cancellation.join().statusCode()).isEqualTo(200);
        assertThat(orderState()).isEqualTo("CANCELLED");
        if (payment.join().statusCode() == 200) {
            assertEffects(1);
        } else {
            error(payment.join(), 409);
            assertEffects(0);
            assertThat(count("payment_events WHERE outcome='REJECTED' AND reason_code='CANCELLED'")).isOne();
        }
        assertThat(count("payment_events")).isOne();
    }

    @Test
    void rejectsInvalidPayloadAndOversizedBody() throws Exception {
        String body = event("invalid", order, "500");
        for (String invalid : List.of("null", "{}", body + body, body.replace("payment.succeeded", "payment.failed"),
                body.replace("500", "-1"), body.replace("500", "0"), body.replace("500", "1.0000001"),
                body.replace("500", "1000000000000000000"), body.replace("500", "\"500\""),
                body.replace(order.toString(), "not-a-uuid"), body.replace("invalid", ""),
                body.replace("invalid", "x".repeat(257)), body.replace("\"id\"", "\"id\":\"another\",\"id\""))) {
            error(signed(invalid), 400);
        }
        error(signed(body + " ".repeat(4096)), 413);
        assertThat(count("payment_events")).isZero();
        assertEffects(0);
    }

    @Test
    void outboxFailureRollsBackPaymentAndLeavesUnpaidGuardIntact() throws Exception {
        jdbc.sql("""
                ALTER TABLE tomato.outbox ADD CONSTRAINT fail_payment_test CHECK (aggregate_type <> 'PAYMENT')
                """).update();
        String body = event("rollback", order, "500");
        try {
            error(signed(body), 500);
            assertThat(count("payment_events")).isZero();
            assertEffects(0);
            assertThat(orderState()).isEqualTo("PLACED");
            error(status(restaurant, "ACCEPTED"), 409);
        } finally {
            jdbc.sql("ALTER TABLE tomato.outbox DROP CONSTRAINT fail_payment_test").update();
        }
        assertThat(acknowledgement(signed(body))).isEqualTo("applied");
        assertEffects(1);
    }

    @Test
    void webhookExceptionToJwtIsLimitedToPost() throws Exception {
        error(send(HttpRequest.newBuilder(uri("/api/payments/webhook"))
                .header("X-Correlation-ID", "payment-test").GET().build()), 401);
        error(send(HttpRequest.newBuilder(uri("/api/orders/" + order))
                .header("X-Correlation-ID", "payment-test").GET().build()), 401);
    }
}
