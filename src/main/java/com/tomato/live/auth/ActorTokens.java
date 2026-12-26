package com.tomato.live.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Component;

@Component
public final class ActorTokens {
    static final String ISSUER = "https://tomato-live.local";
    static final String AUDIENCE = "tomato-live-api";

    private final JwtEncoder encoder;
    private final JwtDecoder decoder;
    private final long lifetime;

    public ActorTokens(@Value("${tomato.jwt.signing-key}") String signingKey,
                       @Value("${tomato.jwt.expiration-seconds}") long lifetime) {
        if (!strongKey(signingKey)) {
            throw new IllegalArgumentException("JWT_SIGNING_KEY requires 32 random bytes in hexadecimal");
        }
        if (lifetime < 1 || lifetime > 86400) {
            throw new IllegalArgumentException("JWT_EXPIRATION_SECONDS must be between 1 and 86400");
        }
        this.lifetime = lifetime;
        var key = new SecretKeySpec(HexFormat.of().parseHex(signingKey), "HmacSHA256");
        encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
        var verifier = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        var timestamps = new JwtTimestampValidator(Duration.ZERO);
        timestamps.setAllowEmptyExpiryClaim(false);
        verifier.setJwtValidator(new DelegatingOAuth2TokenValidator<>(timestamps,
                new JwtIssuerValidator(ISSUER),
                new JwtClaimValidator<List<String>>("aud", aud -> aud != null && aud.contains(AUDIENCE))));
        decoder = verifier;
    }

    static boolean strongKey(String key) {
        if (key == null || !key.matches("[0-9a-fA-F]{64}")) {
            return false;
        }
        // Catch obvious placeholders. Operators must still use a secure random generator.
        var distinct = new HashSet<Byte>();
        for (byte value : HexFormat.of().parseHex(key)) {
            distinct.add(value);
        }
        return distinct.size() > 16;
    }

    public JwtDecoder decoder() {
        return decoder;
    }

    public String issue(AuthenticatedActor actor) {
        var now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer(ISSUER).audience(List.of(AUDIENCE))
                .issuedAt(now).expiresAt(now.plusSeconds(lifetime)).id(UUID.randomUUID().toString())
                .subject(actor.id().toString()).claim("role", actor.role().name()).build();
        return encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }
}
