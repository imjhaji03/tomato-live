package com.tomato.live.configuration;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.tomato.live.dispatch.OfferFixture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = {
        "tomato.rate-limit.enabled=true", "tomato.rate-limit.location=2,1",
        "tomato.rate-limit.evaluation=1,1", "tomato.rate-limit.payments=1,1",
        "tomato.rate-limit.tracking=2,1", "tomato.tracking.heartbeat-ms=200",
        "tomato.tracking.refresh-ms=100", "tomato.evaluation-enabled=true"
})
class RateLimitIntegrationTest extends OfferFixture {
    private static final String LOCATION = "{\"lat\":23,\"lng\":77}";
    private final HttpClient client = HttpClient.newHttpClient();
    @Value("${tomato.payment.webhook-secret}") String paymentSecret;

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/" + path))
                .timeout(Duration.ofSeconds(10));
    }

    private HttpResponse<String> post(String path, String body, String... headers) throws Exception {
        return client.send(request(path).headers(headers).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private void limited(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(429);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow())
                .startsWith("application/problem+json");
        assertThat(Long.parseLong(response.headers().firstValue("Retry-After").orElseThrow())).isPositive();
        var body = json.readTree(response.body());
        assertThat(body.get("status").asInt()).isEqualTo(429);
        assertThat(body.get("correlationId").asString())
                .isEqualTo(response.headers().firstValue("X-Correlation-ID").orElseThrow());
    }

    @Test
    void actorAndCategoryQuotasIgnorePathAndHeaderSpoofing() throws Exception {
        String path = "riders/" + rider.id() + "/location";
        var other = rider(77.01, 1);
        assertThat(post(path, LOCATION, "X-Actor-Id", rider.id().toString()).statusCode()).isEqualTo(401);
        assertThat(send(other, path, LOCATION).join().statusCode()).isEqualTo(403);
        ok(send(rider, path, LOCATION));
        ok(send(rider, path, LOCATION));
        limited(post(path, LOCATION, "Authorization", "Bearer " + tokens.issue(rider),
                "X-Actor-Id", other.id().toString(), "X-Forwarded-For", "203.0.113.9"));
        ok(send(other, "riders/" + other.id() + "/location", LOCATION));
        assertThat(ok(send(rider, "riders/" + rider.id() + "/offers", null)).get("offers").size()).isZero();
    }

    @Test
    void evaluationAndSignedPaymentUseIndependentSocketPeerQuotas() throws Exception {
        String evaluation = """
                {"riders":1,"restaurants":1,"customers":1,"near":{"lat":23,"lng":77},"rider_capacity":2}
                """;
        assertThat(post("eval/actors", evaluation, "X-Forwarded-For", "203.0.113.1").statusCode()).isEqualTo(200);
        limited(post("eval/actors", evaluation, "X-Forwarded-For", "203.0.113.2",
                "Forwarded", "for=203.0.113.2"));

        String body = """
                {"id":"rate-test","type":"payment.succeeded","data":{"order_id":"%s","amount":500}}
                """.formatted(ready());
        long t = Instant.now().getEpochSecond();
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(paymentSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String hmac = HexFormat.of().formatHex(mac.doFinal((t + "." + body).getBytes(StandardCharsets.UTF_8)));
        assertThat(post("payments/webhook", body, "X-Signature", "t=" + t + ",v1=" + hmac).statusCode())
                .isEqualTo(200);
        limited(post("payments/webhook", body, "X-Signature", "t=" + t + ",v1=" + hmac,
                "X-Forwarded-For", "203.0.113.3"));
    }

    @Test
    void streamingHeartbeatAndCompletionDoNotChargeAnotherConnection() throws Exception {
        var order = ready();
        var request = request("orders/" + order + "/track").header("Authorization", "Bearer " + tokens.issue(customer))
                .header("Accept", "text/event-stream").GET().build();
        var first = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(first.statusCode()).isEqualTo(200);
        try (var lines = new BufferedReader(new InputStreamReader(first.body(), StandardCharsets.UTF_8))) {
            assertThat(lines.lines().anyMatch(line -> line.startsWith(":"))).isTrue();
            ok(change(customer, order, "CANCELLED"));
            assertThat(lines.lines().anyMatch(line -> line.contains("CANCELLED"))).isTrue();
        }
        var second = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var body = second.body()) {
            assertThat(second.statusCode()).isEqualTo(200);
            assertThat(new String(body.readAllBytes(), StandardCharsets.UTF_8)).contains("CANCELLED");
        }
        limited(client.send(request, HttpResponse.BodyHandlers.ofString()));
    }
}
