package com.tomato.live.dispatch;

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

import com.tomato.live.auth.ActorTokens;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.auth.AuthenticatedActor.Role;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = "spring.datasource.hikari.maximum-pool-size=8")
@ActiveProfiles("test")
@Testcontainers
public abstract class OfferFixture {
    @Container
    static final PostgreSQLContainer db = new PostgreSQLContainer(DockerImageName.parse(
            "postgis/postgis:17-3.6@sha256:1ac10b2551ba84ae05db8e7da477afcd0a3fede99bcb7705da2ee157390cb095")
            .asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("DB_URL", db::getJdbcUrl);
        properties.add("DB_USER", db::getUsername);
        properties.add("DB_PASSWORD", db::getPassword);
        for (String name : List.of("JWT_SIGNING_KEY", "PAYMENT_WEBHOOK_SECRET")) {
            String secret = HexFormat.of().formatHex(new SecureRandom().generateSeed(32));
            properties.add(name, () -> secret);
        }
    }

    @LocalServerPort protected int port;
    @Autowired protected JdbcClient jdbc;
    @Autowired protected ActorTokens tokens;
    @Autowired protected ObjectMapper json;
    @Autowired DispatchQueue queue;
    @Autowired Reservations reservations;
    @Autowired TransactionTemplate tx;
    private final HttpClient http = HttpClient.newHttpClient();
    protected AuthenticatedActor customer, restaurant, rider;

    @BeforeEach
    void fixtures() {
        jdbc.sql("TRUNCATE tomato.actors, tomato.outbox CASCADE").update();
        customer = actor(Role.CUSTOMER);
        restaurant = actor(Role.RESTAURANT);
        jdbc.sql("INSERT INTO tomato.restaurants(actor_id,location) VALUES (?,tomato.geo_point(77,23))")
                .param(restaurant.id()).update();
        rider = rider(77.001, 1);
    }

    protected AuthenticatedActor actor(Role role) {
        return new AuthenticatedActor(jdbc.sql("INSERT INTO tomato.actors(role) VALUES (?) RETURNING id")
                .param(role.name()).query(UUID.class).single(), role);
    }

    protected AuthenticatedActor rider(double lng, int capacity) {
        var who = actor(Role.RIDER);
        jdbc.sql("INSERT INTO tomato.riders(actor_id,capacity,available) VALUES (?,?,true)")
                .params(who.id(), capacity).update();
        jdbc.sql("INSERT INTO tomato.rider_locations(rider_id,position) VALUES (?,tomato.geo_point(?,23))")
                .params(who.id(), lng).update();
        return who;
    }

    protected CompletableFuture<HttpResponse<String>> send(AuthenticatedActor who, String path, String body) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/" + path))
                .timeout(Duration.ofSeconds(12)).header("Authorization", "Bearer " + tokens.issue(who));
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected JsonNode ok(CompletableFuture<HttpResponse<String>> future) {
        var response = future.join();
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    protected CompletableFuture<HttpResponse<String>> change(AuthenticatedActor who, UUID order, String status) {
        return send(who, "orders/" + order + "/status", "{\"status\":\"" + status + "\"}");
    }

    protected UUID ready() {
        return ready(customer, 77, 78);
    }

    protected UUID ready(AuthenticatedActor owner, double pickup, double destination) {
        UUID id = jdbc.sql("""
                INSERT INTO tomato.orders(customer_id,restaurant_id,pickup,destination,total,status,idempotency_key,request_hash)
                VALUES (?,?,tomato.geo_point(?,23),tomato.geo_point(?,23),500,'ACCEPTED',?,sha256('test'))
                RETURNING id
                """).params(owner.id(), restaurant.id(), pickup, destination, UUID.randomUUID().toString()).query(UUID.class).single();
        jdbc.sql("""
                INSERT INTO tomato.payment_events(provider_event_id,event_type,order_id,amount,payload_hash,outcome)
                VALUES (?,'payment.succeeded',?,500,sha256('test'),'APPLIED')
                """).params(UUID.randomUUID().toString(), id).update();
        ok(change(restaurant, id, "READY"));
        return id;
    }

    int count(String from) {
        return jdbc.sql("SELECT count(*) FROM tomato." + from).query(Integer.class).single();
    }

    String path(AuthenticatedActor owner) {
        return "riders/" + owner.id() + "/offers";
    }

    protected CompletableFuture<HttpResponse<String>> accept(UUID offer) {
        return send(rider, path(rider) + "/" + offer + "/accept", "");
    }

    protected UUID dispatch(UUID order) {
        queue.process(queue.claim("worker").orElseThrow(), reservations);
        return jdbc.sql("SELECT id FROM tomato.delivery_offers WHERE order_id=?").param(order).query(UUID.class).single();
    }

}
