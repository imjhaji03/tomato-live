package com.tomato.live.payment;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class WebhookSignatureTest {
    @Test
    void missingOrBlankSecretsFailClosed() {
        for (String missing : new String[]{null, "", "   "}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new WebhookSignature(missing))
                    .withMessageContaining("PAYMENT_WEBHOOK_SECRET");
        }
    }
}
