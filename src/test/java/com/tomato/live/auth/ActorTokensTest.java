package com.tomato.live.auth;

import java.security.SecureRandom;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ActorTokensTest {
    @Test
    void invalidConfigurationFailsClosed() {
        for (String key : new String[]{"", "short", "0".repeat(64), "0".repeat(63) + "1",
                "z".repeat(64), "01234567".repeat(8)}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new ActorTokens(key, 60));
        }
        String key = HexFormat.of().formatHex(new SecureRandom().generateSeed(32));
        for (int lifetime : new int[]{-1, 0, 86401}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new ActorTokens(key, lifetime));
        }
    }
}
