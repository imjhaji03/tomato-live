package com.tomato.live.configuration;

import com.tomato.live.dispatch.OfferFixture;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = {"tomato.rate-limit.enabled=false", "tomato.rate-limit.location=1,1"})
class RateLimitDisabledIntegrationTest extends OfferFixture {
    @Test
    void configuredQuotaDoesNotApplyWhenDisabled() {
        String path = "riders/" + rider.id() + "/location";
        for (int i = 0; i < 3; i++) {
            ok(send(rider, path, "{\"lat\":23,\"lng\":77}"));
        }
    }
}
