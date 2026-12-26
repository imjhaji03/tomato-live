package com.tomato.live.payment;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class WebhookSignature {
    private static final long WINDOW_SECONDS = 300;
    private static final Pattern HEADER = Pattern.compile("t=(0|[1-9][0-9]{0,18}),v1=([0-9a-fA-F]{64})");
    private final SecretKeySpec key;

    public WebhookSignature(@Value("${tomato.payment.webhook-secret}") String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("PAYMENT_WEBHOOK_SECRET must be configured");
        }
        key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    public byte[] verify(String signature, byte[] body) {
        if (signature == null) {
            throw unauthorized();
        }
        var match = HEADER.matcher(signature);
        if (!match.matches()) {
            throw unauthorized();
        }
        long timestamp;
        try {
            timestamp = Long.parseLong(match.group(1));
        } catch (NumberFormatException e) {
            throw unauthorized();
        }
        long now = Instant.now().getEpochSecond();
        if (timestamp < now - WINDOW_SECONDS || timestamp > now + WINDOW_SECONDS) {
            throw unauthorized();
        }

        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            mac.update((match.group(1) + ".").getBytes(StandardCharsets.US_ASCII));
            byte[] expected = mac.doFinal(body);
            byte[] supplied = HexFormat.of().parseHex(match.group(2));
            if (!MessageDigest.isEqual(expected, supplied)) {
                throw unauthorized();
            }
            return MessageDigest.getInstance("SHA-256").digest(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Payment cryptography unavailable", e);
        }
    }

    private static ResponseStatusException unauthorized() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }
}
