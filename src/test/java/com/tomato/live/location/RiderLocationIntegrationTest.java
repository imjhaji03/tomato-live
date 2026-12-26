package com.tomato.live.location;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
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
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS)
@ActiveProfiles("test")
@Testcontainers
class RiderLocationIntegrationTest {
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
        String paymentKey = HexFormat.of().formatHex(new SecureRandom().generateSeed(32));
        properties.add("JWT_SIGNING_KEY", () -> key);
        properties.add("PAYMENT_WEBHOOK_SECRET", () -> paymentKey);
    }

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired ActorTokens tokens;
    @Autowired NearestRiders nearest;
    @Autowired ObjectMapper json;
    private final HttpClient http = HttpClient.newHttpClient();

    private record Position(double lat, double lng, Instant receivedAt, Instant deviceAt) {}

    @BeforeEach
    void fixtures() {
        jdbc.sql("TRUNCATE tomato.actors, tomato.outbox CASCADE").update();
    }

    private AuthenticatedActor actor(Role role) {
        UUID id = jdbc.sql("INSERT INTO tomato.actors(role) VALUES (?) RETURNING id")
                .param(role.name()).query(UUID.class).single();
        return new AuthenticatedActor(id, role);
    }

    private AuthenticatedActor rider(int capacity) {
        var actor = actor(Role.RIDER);
        jdbc.sql("INSERT INTO tomato.riders(actor_id,capacity,available) VALUES (?,?,true)")
                .params(actor.id(), capacity).update();
        return actor;
    }

    private HttpRequest request(UUID id, AuthenticatedActor actor, String body) {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/riders/" + id + "/location"))
                .timeout(Duration.ofSeconds(30)).header("X-Correlation-ID", "location-test")
                .header("Content-Type", "application/json");
        if (actor != null) {
            builder.header("Authorization", "Bearer " + tokens.issue(actor));
        }
        return builder.POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private HttpResponse<String> send(UUID id, AuthenticatedActor actor, String body) throws Exception {
        return http.send(request(id, actor, body), HttpResponse.BodyHandlers.ofString());
    }

    private String body(double lat, double lng, Instant deviceTime) {
        return "{\"lat\":" + lat + ",\"lng\":" + lng
                + (deviceTime == null ? "" : ",\"timestamp\":\"" + deviceTime + "\"") + "}";
    }

    private Instant acknowledged(HttpResponse<String> response, String state) {
        assertThat(response.statusCode()).isEqualTo(200);
        var body = json.readTree(response.body());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("status", "received_at");
        assertThat(body.get("status").asString()).isEqualTo(state);
        return Instant.parse(body.get("received_at").asString());
    }

    private Instant update(AuthenticatedActor actor, double lat, double lng, Instant time) throws Exception {
        return acknowledged(send(actor.id(), actor, body(lat, lng, time)), "accepted");
    }

    private void error(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        var body = json.readTree(response.body());
        assertThat(body.path("status").asInt()).isEqualTo(status);
        assertThat(body.path("correlationId").asString()).isEqualTo("location-test");
        assertThat(body.has("trace") || body.has("exception")).isFalse();
    }

    private Position position(UUID rider) {
        return jdbc.sql("""
                SELECT ST_Y(position::geometry) AS lat,ST_X(position::geometry) AS lng,received_at,device_at
                FROM tomato.rider_locations WHERE rider_id=?
                """).param(rider).query((rs, row) -> {
                    var device = rs.getObject("device_at", OffsetDateTime.class);
                    return new Position(rs.getDouble("lat"), rs.getDouble("lng"),
                            rs.getObject("received_at", OffsetDateTime.class).toInstant(),
                            device == null ? null : device.toInstant());
                }).single();
    }

    private int count(String table) {
        return jdbc.sql("SELECT count(*) FROM tomato." + table).query(Integer.class).single();
    }

    private List<UUID> candidates(Set<UUID> excluded, int limit) {
        return nearest.findNearest(23, 77, excluded, limit).stream()
                .map(NearestRiders.Candidate::riderId).toList();
    }

    @Test
    void authenticatedUpdatesReplaceOneRowWithoutCreatingEvents() throws Exception {
        var rider = rider(1);
        Instant first = update(rider, 23.2599, 77.4126, null);
        assertThat(position(rider.id())).isEqualTo(new Position(23.2599, 77.4126, first, null));
        Instant second = update(rider, -45.5, 150.25, null);
        assertThat(second).isAfterOrEqualTo(first);
        assertThat(position(rider.id())).isEqualTo(new Position(-45.5, 150.25, second, null));
        assertThat(count("rider_locations")).isOne();
        assertThat(count("outbox")).isZero();
    }

    @Test
    void riderOwnershipEnabledActorAndProfileAreRequired() throws Exception {
        var rider = rider(1);
        var other = rider(1);
        String body = body(23, 77, null);
        error(send(rider.id(), null, body), 401);
        error(send(rider.id(), other, body), 403);
        error(send(rider.id(), actor(Role.CUSTOMER), body), 403);
        error(send(rider.id(), actor(Role.ADMIN), body), 403);
        var noProfile = actor(Role.RIDER);
        error(send(noProfile.id(), noProfile, body), 403);
        jdbc.sql("UPDATE tomato.actors SET enabled=false WHERE id=?").param(rider.id()).update();
        error(send(rider.id(), rider, body), 401);
        assertThat(count("rider_locations")).isZero();
    }

    @Test
    void rejectsInvalidCoordinatesTimestampsAndOversizedRequests() throws Exception {
        var rider = rider(1);
        for (String invalid : List.of("{}", "null", "{\"lat\":23}", "{\"lat\":null,\"lng\":77}",
                "{\"lat\":91,\"lng\":77}", "{\"lat\":-91,\"lng\":77}",
                "{\"lat\":23,\"lng\":181}", "{\"lat\":23,\"lng\":-181}",
                "{\"lat\":23,\"lng\":NaN}", "{\"lat\":\"23\",\"lng\":77}",
                "{\"lat\":1e400,\"lng\":77}", "{\"lat\":23,\"lat\":24,\"lng\":77}",
                "{\"lat\":23,\"lng\":77,\"other\":true}", "{\"lat\":23,\"lng\":77,\"timestamp\":\"bad\"}",
                "{\"lat\":23,\"lng\":77,\"timestamp\":123}", "{\"lat\":23,\"lng\":77,\"timestamp\":\"2026-01-01T00:00:00\"}",
                body(23,77,Instant.now().plusSeconds(600)), body(23,77,Instant.EPOCH.minusSeconds(1)))) {
            error(send(rider.id(), rider, invalid), 400);
        }
        error(send(rider.id(), rider, body(23,77,null) + " ".repeat(4096)), 413);
        assertThat(count("rider_locations")).isZero();
        update(rider, 90, 180, null);
        update(rider, -90, -180, null);
        assertThat(count("rider_locations")).isOne();
    }

    @Test
    void mixedTimestampedAndUntimestampedPingsKeepWatermark() throws Exception {
        var rider = rider(1);
        Instant initial = Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.MICROS);
        Instant newer = initial.plusSeconds(1);
        update(rider, 23, 77, null);
        Instant accepted = update(rider, 23.1, 77.1, newer);
        Position before = position(rider.id());
        assertThat(acknowledged(send(rider.id(), rider, body(22, 76, initial)), "ignored")).isEqualTo(accepted);
        assertThat(acknowledged(send(rider.id(), rider, body(22, 76, newer)), "ignored")).isEqualTo(accepted);
        assertThat(position(rider.id())).isEqualTo(before);
        Instant untimestamped = update(rider, 23.2, 77.2, null);
        assertThat(position(rider.id())).isEqualTo(new Position(23.2, 77.2, untimestamped, newer));
        assertThat(acknowledged(send(rider.id(), rider, body(22, 76, newer)), "ignored")).isEqualTo(untimestamped);
        Instant last = update(rider, 23.3, 77.3, newer.plusSeconds(1));
        assertThat(position(rider.id())).isEqualTo(new Position(23.3, 77.3, last, newer.plusSeconds(1)));
        assertThat(count("rider_locations")).isOne();
    }

    @Test
    void simultaneousTimestampedPingsRetainTheNewestDevicePosition() throws Exception {
        var rider = rider(1);
        Instant old = Instant.now().minusSeconds(20).truncatedTo(ChronoUnit.MICROS);
        Instant latest = old.plusSeconds(10);
        var first = http.sendAsync(request(rider.id(), rider, body(23.1, 77.1, old)), HttpResponse.BodyHandlers.ofString());
        var second = http.sendAsync(request(rider.id(), rider, body(23.2, 77.2, latest)), HttpResponse.BodyHandlers.ofString());
        CompletableFuture.allOf(first,second).get(30, TimeUnit.SECONDS);
        assertThat(first.join().statusCode()).isEqualTo(200);
        Instant received = acknowledged(second.join(), "accepted");
        assertThat(position(rider.id())).isEqualTo(new Position(23.2, 77.2, received, latest));
        assertThat(count("rider_locations")).isOne();
    }

    @Test
    void offlineAtSixtySecondsAndAcceptedPingRestoresFreshness() throws Exception {
        var rider = rider(1);
        var fresh = rider(1);
        Instant device = Instant.now().minusSeconds(120).truncatedTo(ChronoUnit.MICROS);
        update(rider, 23, 77, device);
        update(fresh, 23, 77.001, null);
        jdbc.sql("UPDATE tomato.rider_locations SET received_at=statement_timestamp()-interval '60 seconds' WHERE rider_id=?")
                .param(rider.id()).update();
        jdbc.sql("UPDATE tomato.rider_locations SET received_at=statement_timestamp()-interval '55 seconds' WHERE rider_id=?")
                .param(fresh.id()).update();

        Position offline = position(rider.id());
        assertThat(candidates(Set.of(),10)).containsExactly(fresh.id());
        assertThat(acknowledged(send(rider.id(), rider, body(22,76,device)), "ignored")).isEqualTo(offline.receivedAt());
        assertThat(position(rider.id())).isEqualTo(offline);
        assertThat(candidates(Set.of(),10)).doesNotContain(rider.id());
        Instant restored = update(rider, 23,77,null);
        assertThat(restored).isAfter(offline.receivedAt());
        assertThat(candidates(Set.of(),10)).containsExactly(rider.id(), fresh.id());
    }

    private AuthenticatedActor located(double lat, double lng, int capacity) throws Exception {
        var rider = rider(capacity);
        update(rider, lat, lng, null);
        return rider;
    }

    private void occupy(AuthenticatedActor rider, boolean accepted) {
        UUID customer = actor(Role.CUSTOMER).id();
        UUID restaurant = actor(Role.RESTAURANT).id();
        jdbc.sql("INSERT INTO tomato.restaurants(actor_id,location) VALUES (?,tomato.geo_point(77,23))")
                .param(restaurant).update();
        UUID order = jdbc.sql("""
                INSERT INTO tomato.orders(customer_id,restaurant_id,pickup,destination,total,status,idempotency_key,request_hash)
                VALUES (?,?,tomato.geo_point(77,23),tomato.geo_point(77.01,23),500,'READY','fixture',sha256('fixture'))
                RETURNING id
                """).params(customer,restaurant).query(UUID.class).single();
        UUID offer = jdbc.sql("""
                INSERT INTO tomato.delivery_offers(order_id,rider_id,slot_no,attempt)
                VALUES (?,?,1,1) RETURNING id
                """).params(order,rider.id()).query(UUID.class).single();
        if (accepted) {
            jdbc.sql("UPDATE tomato.delivery_offers SET status='ACCEPTED',accepted_at=clock_timestamp() WHERE id=?")
                    .param(offer).update();
        }
    }

    @Test
    void nearestUsesMetersRadiusOrderingAndAllEligibilityFilters() throws Exception {
        var near = located(23,77.001,1);
        var tied = located(23,77.001,1);
        var farther = located(23,77.02,2);
        occupy(farther, false);
        located(23,77.1,1);
        var disabled = located(23,77,1);
        var unavailable = located(23,77,1);
        var offline = located(23,77,1);
        var pendingFull = located(23,77,1);
        var assignedFull = located(23,77,1);
        rider(1);
        jdbc.sql("UPDATE tomato.actors SET enabled=false WHERE id=?").param(disabled.id()).update();
        jdbc.sql("UPDATE tomato.riders SET available=false WHERE actor_id=?").param(unavailable.id()).update();
        jdbc.sql("UPDATE tomato.rider_locations SET received_at=statement_timestamp()-interval '61 seconds' WHERE rider_id=?")
                .param(offline.id()).update();
        occupy(pendingFull,false);
        occupy(assignedFull,true);

        // Unavailable riders may report their location. Authentication and availability remain separate.
        update(unavailable,23,77,null);
        assertThat(jdbc.sql("SELECT available FROM tomato.riders WHERE actor_id=?")
                .param(unavailable.id()).query(Boolean.class).single()).isFalse();
        error(send(disabled.id(),disabled,body(23,77,null)), 401);
        assertThat(jdbc.sql("SELECT enabled FROM tomato.actors WHERE id=?")
                .param(disabled.id()).query(Boolean.class).single()).isFalse();

        UUID first = near.id().toString().compareTo(tied.id().toString()) < 0 ? near.id() : tied.id();
        UUID second = first.equals(near.id()) ? tied.id() : near.id();
        var ranked = nearest.findNearest(23,77,Set.of(),10);
        assertThat(ranked.stream().map(NearestRiders.Candidate::riderId).toList())
                .containsExactly(first,second,farther.id());
        assertThat(ranked.getFirst().distanceMeters()).isBetween(102.0,103.0);
        assertThat(ranked.get(2).distanceMeters()).isBetween(2000.0,2100.0);
        assertThat(candidates(Set.of(first),1)).containsExactly(second);
        assertThat(candidates(Set.of(first,second),10)).containsExactly(farther.id());
        assertThat(candidates(Set.of(first,second,farther.id()),10)).isEmpty();
    }

    @Test
    void radiusAndTimeoutCanBeConfigured() throws Exception {
        var near = located(23,77.0001,1);
        var far = located(23,77.005,1);
        var stale = located(23,77.0002,1);
        jdbc.sql("UPDATE tomato.rider_locations SET received_at=statement_timestamp()-interval '12 seconds' WHERE rider_id=?")
                .param(stale.id()).update();

        var custom = new NearestRiders(jdbc,100,10);
        assertThat(custom.findNearest(23,77,Set.of(),10).stream().map(NearestRiders.Candidate::riderId).toList())
                .containsExactly(near.id());
        assertThat(nearest.findNearest(23,77,Set.of(),10).stream().map(NearestRiders.Candidate::riderId).toList())
                .containsExactly(near.id(),stale.id(),far.id());
        assertThatThrownBy(() -> new NearestRiders(jdbc,0,10)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NearestRiders(jdbc,100,0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void oneHundredRidersCanSendTwoConcurrentRoundsWithoutHistoryGrowth() throws Exception {
        var riders = new ArrayList<AuthenticatedActor>();
        for (int i=0; i<100; i++) {
            riders.add(rider(1));
        }
        Instant time = Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.MICROS);
        var first = riders.stream().map(rider -> http.sendAsync(request(rider.id(), rider, body(23,77,time)),
                HttpResponse.BodyHandlers.ofString())).toList();
        CompletableFuture.allOf(first.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
        first.forEach(future -> acknowledged(future.join(), "accepted"));
        var second = riders.stream().map(rider -> http.sendAsync(request(rider.id(), rider, body(23.001,77.001,null)),
                HttpResponse.BodyHandlers.ofString())).toList();
        CompletableFuture.allOf(second.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
        second.forEach(future -> acknowledged(future.join(), "accepted"));

        assertThat(count("rider_locations")).isEqualTo(100);
        assertThat(count("rider_locations WHERE ST_X(position::geometry)=77.001 AND ST_Y(position::geometry)=23.001"))
                .isEqualTo(100);
        assertThat(nearest.findNearest(23,77,Set.of(),100)).hasSize(100);
        assertThat(count("outbox")).isZero();
    }
}
