package com.tomato.live.configuration;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ProductionConfigurationTest {
    @ParameterizedTest
    @ValueSource(strings = {"DB_URL", "DB_USER", "DB_PASSWORD"})
    void rejectsMissingOrBlankRequiredSettings(String key) {
        var env = new MockEnvironment();
        for (String setting : new String[]{"DB_URL", "DB_USER", "DB_PASSWORD"}) {
            if (!setting.equals(key)) {
                env.setProperty(setting, "provided");
            }
        }
        assertThatIllegalArgumentException().isThrownBy(() -> new ProductionConfiguration(env))
                .withMessageContaining(key);
        env.setProperty(key, " ");
        assertThatIllegalArgumentException().isThrownBy(() -> new ProductionConfiguration(env))
                .withMessageContaining(key);
    }
}
