package com.tomato.live.auth;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;

import com.tomato.live.auth.AuthenticatedActor.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {"EVALUATION_MODE=true", "management.endpoints.web.exposure.include=health,prometheus"})
@ActiveProfiles("test")
@Testcontainers
class ActorSecurityIntegrationTest {
    private static final String IMAGE =
            "postgis/postgis:17-3.6@sha256:1ac10b2551ba84ae05db8e7da477afcd0a3fede99bcb7705da2ee157390cb095";
    private static final String EVALUATION = "/api/eval/actors";
    private static final String KEY = randomKey();
    private static final String METRICS = randomKey();
    private static final String PAYMENT_KEY = randomKey();
    private static final String SMALL = """
            {"riders":1,"restaurants":1,"customers":1,"near":{"lat":23.2599,"lng":77.4126},"rider_capacity":2}
            """;

    @Container
    static final PostgreSQLContainer db = new PostgreSQLContainer(
            DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("DB_URL", db::getJdbcUrl);
        properties.add("DB_USER", db::getUsername);
        properties.add("DB_PASSWORD", db::getPassword);
        properties.add("JWT_SIGNING_KEY", () -> KEY);
        properties.add("JWT_EXPIRATION_SECONDS", () -> "600");
        properties.add("METRICS_TOKEN", () -> METRICS);
        properties.add("PAYMENT_WEBHOOK_SECRET", () -> PAYMENT_KEY);
    }

    private static String randomKey() {
        return HexFormat.of().formatHex(new SecureRandom().generateSeed(32));
    }

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;
    @Autowired ActorTokens tokens;
    @Autowired ActorAuthentication authentication;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void isolate() {
        jdbc.sql("TRUNCATE tomato.actors CASCADE").update();
    }

    private HttpResponse<String> send(String path, String body, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30)).header("X-Correlation-ID", "actor-test");
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void error(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Set-Cookie")).isEmpty();
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/problem+json");
        JsonNode body = json.readTree(response.body());
        assertThat(body.path("status").asInt()).isEqualTo(status);
        assertThat(body.path("correlationId").asString()).isEqualTo("actor-test");
        assertThat(body.has("trace") || body.has("exception") || body.has("detail")).isFalse();
    }

    private JsonNode generate(String body) throws Exception {
        var response = send(EVALUATION, body, null);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        return json.readTree(response.body());
    }

    private UUID actor(Role role) {
        return jdbc.sql("INSERT INTO tomato.actors(role) VALUES (?) RETURNING id")
                .param(role.name()).query(UUID.class).single();
    }

    private int count(String from) {
        return jdbc.sql("SELECT count(*) FROM tomato." + from).query(Integer.class).single();
    }

    @Test
    void exactWorkloadAndDatabaseBackedCredentials() throws Exception {
        JsonNode result = generate("""
                {"riders":100,"restaurants":10,"customers":300,"near":{"lat":23.2599,"lng":77.4126},"rider_capacity":2}
                """);
        assertThat(result.propertyNames()).containsExactlyInAnyOrder("riders", "restaurants", "customers");
        var ids = new HashSet<UUID>();
        verifyActors(result.get("riders"), Role.RIDER, 100, ids);
        verifyActors(result.get("restaurants"), Role.RESTAURANT, 10, ids);
        verifyActors(result.get("customers"), Role.CUSTOMER, 300, ids);
        assertThat(ids).hasSize(410);
        assertThat(count("actors WHERE enabled AND evaluation AND role <> 'ADMIN'")).isEqualTo(410);
        assertThat(count("riders WHERE available AND capacity=2")).isEqualTo(100);
        assertThat(count("rider_slots")).isEqualTo(200);
        assertThat(count("rider_locations WHERE received_at > now()-interval '60 seconds' "
                + "AND ST_DWithin(position,tomato.geo_point(77.4126,23.2599),500.01)")).isEqualTo(100);
        assertThat(count("restaurants WHERE ST_DWithin(location,tomato.geo_point(77.4126,23.2599),500.01)"))
                .isEqualTo(10);
    }

    private void verifyActors(JsonNode array, Role role, int size, HashSet<UUID> ids) {
        assertThat(array.isArray()).isTrue();
        assertThat(array.size()).isEqualTo(size);
        for (JsonNode entry : array) {
            if (role == Role.RIDER) {
                assertThat(entry.propertyNames()).containsExactlyInAnyOrder("id", "token", "capacity");
                assertThat(entry.get("capacity").asInt()).isEqualTo(2);
            } else {
                assertThat(entry.propertyNames()).containsExactlyInAnyOrder("id", "token");
            }
            UUID id = UUID.fromString(entry.get("id").asString());
            assertThat(ids.add(id)).isTrue();
            var jwt = tokens.decoder().decode(entry.get("token").asString());
            assertThat(jwt.getSubject()).isEqualTo(id.toString());
            assertThat(Duration.between(jwt.getIssuedAt(), jwt.getExpiresAt())).isEqualTo(Duration.ofSeconds(600));
            assertThat(authentication.authenticate(jwt).getPrincipal()).isEqualTo(new AuthenticatedActor(id, role));
        }
    }

    @Test
    void scopedAccessUsesPersistedOwnershipAndPreservesExistingData() throws Exception {
        var first = generate(SMALL);
        var customer = first.at("/customers/0");
        var restaurant = first.at("/restaurants/0");
        UUID order = jdbc.sql("""
                INSERT INTO tomato.orders(customer_id,restaurant_id,pickup,destination,total,idempotency_key,request_hash)
                SELECT ?, actor_id, location, tomato.geo_point(77,23), 100, 'one', sha256('body')
                FROM tomato.restaurants WHERE actor_id=? RETURNING id
                """).params(UUID.fromString(customer.get("id").asString()), UUID.fromString(restaurant.get("id").asString()))
                .query(UUID.class).single();
        var second = generate(SMALL);
        assertThat(count("actors")).isEqualTo(6);
        assertThat(count("orders")).isOne();
        String path = "/api/orders/" + order;
        assertThat(send(path, null, customer.get("token").asString()).statusCode()).isEqualTo(200);
        assertThat(send(path, null, restaurant.get("token").asString()).statusCode()).isEqualTo(200);
        error(send(path, null, second.at("/customers/0/token").asString()), 403);
        error(send(path + "/track", null, restaurant.get("token").asString()), 403);
        error(send(path, null, first.at("/riders/0/token").asString()), 403);
        String offers = "/api/riders/" + first.at("/riders/0/id").asString() + "/offers";
        assertThat(send(offers, null, first.at("/riders/0/token").asString()).statusCode()).isEqualTo(200);
        error(send(offers, null, second.at("/riders/0/token").asString()), 403);
        error(send("/api/orders", "{}", first.at("/riders/0/token").asString()), 403);
        error(send("/api/undeclared", null, customer.get("token").asString()), 403);
        error(send(offers, null, null), 401);
    }

    @Test
    void zeroCategoriesAndBoundaryCoordinates() throws Exception {
        var result = generate("""
                {"riders":0,"restaurants":1,"customers":0,"near":{"lat":90,"lng":180},"rider_capacity":1}
                """);
        assertThat(result.get("riders").size()).isZero();
        assertThat(result.get("customers").size()).isZero();
        assertThat(count("restaurants")).isOne();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "null", "[", "[]", "{\"role\":\"ADMIN\"}"})
    void incompleteRequestsFailClosed(String body) throws Exception {
        error(send(EVALUATION, body, null), 400);
        assertThat(count("actors")).isZero();
    }

    @Test
    void rejectsInvalidCountsCoordinatesCapacityAndCoercion() throws Exception {
        for (String body : List.of(SMALL.replace("\"riders\":1", "\"riders\":-1"),
                SMALL.replace("\"customers\":1", "\"customers\":1001"),
                SMALL.replace(":1,", ":600,"), SMALL.replace(":1,", ":0,"),
                SMALL.replace("23.2599", "91"), SMALL.replace("77.4126", "-181"),
                SMALL.replace("23.2599", "null"), SMALL.replace("23.2599", "\"23\""),
                SMALL.replace(":2}", ":0}"), SMALL.replace(":2}", ":21}"),
                SMALL.replace(":2}", ":1.5}"), SMALL.replace(":2}", ":\"2\"}"),
                SMALL.replace(":2}", ":2,\"role\":\"ADMIN\"}"), SMALL + SMALL)) {
            error(send(EVALUATION, body, null), 400);
        }
        error(send(EVALUATION, " ".repeat(4096) + SMALL, null), 413);
        assertThat(count("actors")).isZero();
    }

    @Test
    void failureAtLastInsertRollsBackEveryProfileAndSlot() throws Exception {
        jdbc.sql("ALTER TABLE tomato.rider_locations ADD CONSTRAINT fail_test_insert CHECK (false)").update();
        try {
            error(send(EVALUATION, SMALL, null), 500);
            for (String table : List.of("actors", "riders", "restaurants", "rider_slots", "rider_locations")) {
                assertThat(count(table)).isZero();
            }
        } finally {
            jdbc.sql("ALTER TABLE tomato.rider_locations DROP CONSTRAINT fail_test_insert").update();
        }
    }

    @Test
    void validSignatureCannotOverrideLiveIdentity() throws Exception {
        UUID id = actor(Role.CUSTOMER);
        String token = tokens.issue(new AuthenticatedActor(id, Role.CUSTOMER));
        error(send("/api/orders", "{}", token), 400);
        error(send("/api/orders", "{}", tokens.issue(new AuthenticatedActor(id, Role.ADMIN))), 401);
        error(send("/api/orders", "{}", tokens.issue(new AuthenticatedActor(UUID.randomUUID(), Role.CUSTOMER))), 401);
        jdbc.sql("UPDATE tomato.actors SET enabled=false WHERE id=?").param(id).update();
        error(send("/api/orders", "{}", token), 401);
    }

    @Test
    void verifiesSignatureIssuerAudienceAndRequiredExpiration() throws Exception {
        UUID id = actor(Role.CUSTOMER);
        var secret = new SecretKeySpec(HexFormat.of().parseHex(KEY), "HmacSHA256");
        var encoder = NimbusJwtEncoder.withSecretKey(secret).algorithm(MacAlgorithm.HS256).build();
        String forged = new ActorTokens(randomKey(), 60).issue(new AuthenticatedActor(id, Role.CUSTOMER));
        error(send("/api/orders", "{}", forged), 401);
        error(send("/api/orders", "{}", "not-a-token"), 401);
        for (String invalid : List.of("iss", "aud", "expired", "missing-exp", "missing-aud", "sub")) {
            var claims = JwtClaimsSet.builder().subject(invalid.equals("sub") ? "invalid" : id.toString())
                    .claim("role", "CUSTOMER").issuedAt(Instant.now().minusSeconds(120))
                    .issuer(invalid.equals("iss") ? "https://other.invalid" : ActorTokens.ISSUER);
            if (!invalid.equals("missing-aud")) {
                claims.audience(List.of(invalid.equals("aud") ? "wrong" : ActorTokens.AUDIENCE));
            }
            if (!invalid.equals("missing-exp")) {
                claims.expiresAt(Instant.now().plusSeconds(invalid.equals("expired") ? -10 : 120));
            }
            String bad = encoder.encode(JwtEncoderParameters.from(
                    JwsHeader.with(MacAlgorithm.HS256).build(), claims.build())).getTokenValue();
            error(send("/api/orders", "{}", bad), 401);
        }
    }

    @Test
    void independentMetricsSecretCannotAuthenticateActorsOrViceVersa() throws Exception {
        var token = tokens.issue(new AuthenticatedActor(actor(Role.ADMIN), Role.ADMIN));
        error(send("/actuator/prometheus", null, token), 403);
        error(send("/api/orders", "{}", METRICS), 401);
        assertThat(send("/actuator/prometheus", null, METRICS).statusCode()).isEqualTo(200);
    }

    @Test
    void operatorSecretRequiresAnEnabledNonEvaluationAdministrator() {
        var admin = actor(Role.ADMIN);
        var customer = actor(Role.CUSTOMER);
        String secret = randomKey();
        var jwt = tokens.decoder().decode(AdminTokenCommand.issue(jdbc, tokens, admin, secret, secret));
        assertThat(authentication.authenticate(jwt).getPrincipal()).isEqualTo(new AuthenticatedActor(admin, Role.ADMIN));
        assertThatThrownBy(() -> AdminTokenCommand.issue(jdbc, tokens, admin, secret, randomKey()))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> AdminTokenCommand.issue(jdbc, tokens, customer, secret, secret))
                .isInstanceOf(SecurityException.class);
        jdbc.sql("UPDATE tomato.actors SET enabled=false WHERE id=?").param(admin).update();
        assertThatThrownBy(() -> AdminTokenCommand.issue(jdbc, tokens, admin, secret, secret))
                .isInstanceOf(SecurityException.class);
    }
}
