package com.tomato.live;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import com.tomato.live.auth.ActorTokens;
import com.tomato.live.auth.AuthenticatedActor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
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
class FoundationIntegrationTest {
    private static final String IMAGE =
            "postgis/postgis:17-3.6@sha256:1ac10b2551ba84ae05db8e7da477afcd0a3fede99bcb7705da2ee157390cb095";

    @Container
    static final PostgreSQLContainer db = new PostgreSQLContainer(
            DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        String key = java.util.HexFormat.of().formatHex(new java.security.SecureRandom().generateSeed(32));
        properties.add("JWT_SIGNING_KEY", () -> key);
        String paymentKey = java.util.HexFormat.of().formatHex(new java.security.SecureRandom().generateSeed(32));
        properties.add("PAYMENT_WEBHOOK_SECRET", () -> paymentKey);
        properties.add("DB_URL", db::getJdbcUrl);
        properties.add("DB_USER", db::getUsername);
        properties.add("DB_PASSWORD", db::getPassword);
    }

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;
    @Autowired Environment environment;
    @Autowired ActorTokens tokens;

    private final HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL).build();

    @Test
    void contextStartsWithRealPostgresAndUtcSessions() {
        assertThat(jdbc.sql("SHOW server_version").query(String.class).single()).startsWith("17.");
        assertThat(jdbc.sql("SHOW TIME ZONE").query(String.class).single()).isEqualTo("UTC");
    }

    @Test
    void migrationRanAndSpatialFunctionsWork() {
        assertThat(jdbc.sql("""
                SELECT version FROM tomato.flyway_schema_history
                WHERE success AND version IS NOT NULL ORDER BY installed_rank
                """).query(String.class).list()).containsExactly("1", "2", "3", "4", "5", "6", "7", "8");
        assertThat(jdbc.sql("""
                SELECT success FROM tomato.flyway_schema_history
                WHERE version = '1' AND script = 'V1__enable_postgis.sql'
                """).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("SELECT public.postgis_version()").query(String.class).single()).startsWith("3.6");
        assertThat(jdbc.sql("SELECT ST_X(ST_Point(12, 34))").query(Double.class).single()).isEqualTo(12);
    }

    @Test
    void publicHealthShowsOnlyStatusAndReturnsCorrelationId() throws Exception {
        var response = get("/actuator/health", "X-Correlation-ID", "smoke-01");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(json.readTree(response.body())).isEqualTo(json.readTree("{\"status\":\"UP\"}"));
        assertThat(response.headers().firstValue("X-Correlation-ID")).contains("smoke-01");
    }

    @Test
    void swaggerLoadsTheApplicationSpecification() throws Exception {
        var docs = get("/docs");
        assertThat(docs.statusCode()).isEqualTo(200);
        assertThat(docs.body()).contains("swagger-ui-bundle.js");
        assertThat(get("/swagger-ui/swagger-ui-bundle.js").statusCode()).isEqualTo(200);
        var config = get("/v3/api-docs/swagger-config");
        assertThat(json.readTree(config.body()).path("url").asString()).isEqualTo("/v3/api-docs");
        var spec = get("/v3/api-docs");
        assertThat(spec.statusCode()).isEqualTo(200);
        var body = json.readTree(spec.body());
        assertThat(body.path("openapi").asString()).startsWith("3.");
        assertThat(body.path("info").path("title").asString()).isEqualTo("Tomato Live");
        assertThat(body.path("paths").size()).isEqualTo(11);
        assertThat(body.at("/servers/0/url").asString()).isEqualTo("/");
        assertThat(body.at("/paths/~1api~1orders/post/responses/201/content/application~1json").isObject()).isTrue();
        assertThat(body.at("/paths/~1api~1orders~1{id}~1status/post/responses/409").isObject()).isTrue();
        assertThat(body.at("/paths/~1api~1orders~1{id}~1track/get/responses/403/content/application~1problem+json/schema/$ref")
                .asString()).isEqualTo("#/components/schemas/ApiProblem");
        assertThat(body.at("/paths/~1api~1orders~1{id}~1track/get/responses/200/content/text~1event-stream")
                .isObject()).isTrue();
        assertThat(body.at("/paths/~1api~1riders~1{id}~1route/get").isObject()).isTrue();
        assertThat(body.at("/paths/~1api~1support~1ask/post").isObject()).isTrue();
        assertThat(body.at("/paths/~1api~1orders~1{id}~1track/get").isObject()).isTrue();
        assertThat(body.at("/paths/~1api~1riders~1{id}~1offers/get").isObject()).isTrue();
        assertThat(body.at("/paths/~1api~1riders~1{id}~1offers~1{offerId}~1accept/post").isObject()).isTrue();
        assertThat(body.at("/paths/~1api~1riders~1{id}~1location/post/requestBody/required").asBoolean())
                .isTrue();
        assertThat(body.at("/paths/~1api~1payments~1webhook/post/parameters/0/name").asString())
                .isEqualTo("X-Signature");
        assertThat(body.at("/paths/~1api~1eval~1actors/post/requestBody/required").asBoolean()).isTrue();
        assertThat(body.at("/components/securitySchemes/actorJwt/scheme").asString()).isEqualTo("bearer");
    }

    @Test
    void deniedWritesAreStatelessAndCorrelated() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/docs"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .header("X-Correlation-ID", "denied-01").build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.headers().firstValue("Set-Cookie")).isEmpty();
        assertThat(json.readTree(response.body()).path("correlationId").asString()).isEqualTo("denied-01");
    }

    @Test
    void disabledEvaluationDeniesEvenAnAuthenticatedAdmin() throws Exception {
        UUID admin = jdbc.sql("INSERT INTO tomato.actors(role) VALUES ('ADMIN') RETURNING id")
                .query(UUID.class).single();
        String token = tokens.issue(new AuthenticatedActor(admin, AuthenticatedActor.Role.ADMIN));
        var url = URI.create("http://127.0.0.1:" + port + "/api/eval/actors");
        var request = HttpRequest.newBuilder(url).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"riders":1,"restaurants":1,"customers":1,"near":{"lat":23,"lng":77},"rider_capacity":2}
                        """));
        assertThat(client.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
        request.header("Authorization", "Bearer " + token);
        assertThat(client.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
        assertThat(jdbc.sql("SELECT count(*) FROM tomato.actors WHERE evaluation").query(Integer.class).single())
                .isZero();
    }

    @Test
    void defaultPolicyDeniesPrivateResourcesAndDisablesEvaluation() throws Exception {
        assertThat(environment.getRequiredProperty("tomato.evaluation-enabled", Boolean.class)).isFalse();
        for (String path : new String[]{"/actuator", "/actuator/env", "/actuator/prometheus",
                "/actuator/health/db", "/api/orders", "/error"}) {
            var denied = get(path, "X-Correlation-ID", "unsafe id");
            assertThat(denied.statusCode()).isEqualTo(path.startsWith("/api/") ? 401 : 403);
            var id = denied.headers().firstValue("X-Correlation-ID").orElseThrow();
            assertThat(UUID.fromString(id).toString()).isEqualTo(id);
            assertThat(json.readTree(denied.body()).path("correlationId").asString()).isEqualTo(id);
            assertThat(denied.body()).doesNotContain("trace", "exception", "password");
        }
    }

    private HttpResponse<String> get(String path, String... headers) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
