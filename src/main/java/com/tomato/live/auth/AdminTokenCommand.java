package com.tomato.live.auth;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Run via docker compose exec. Only the requesting process receives stdout. */
public final class AdminTokenCommand {
    private AdminTokenCommand() {}

    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            throw new IllegalArgumentException("Supply the existing ADMIN actor UUID");
        }
        String signingKey = System.getenv("JWT_SIGNING_KEY");
        var tokens = new ActorTokens(signingKey, Long.parseLong(System.getenv("JWT_EXPIRATION_SECONDS")));
        var jdbc = JdbcClient.create(new DriverManagerDataSource(System.getenv("DB_URL"),
                System.getenv("DB_USER"), System.getenv("DB_PASSWORD")));
        String secret = System.getenv("ADMIN_TOKEN_SECRET");
        if (secret != null && secret.equalsIgnoreCase(signingKey)) {
            throw new IllegalStateException("Operator and signing keys must be distinct");
        }
        String supplied = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII)).readLine();
        String token = issue(jdbc, tokens, UUID.fromString(args[0]), secret, supplied);
        System.out.println(token);
    }

    static String issue(JdbcClient jdbc, ActorTokens tokens, UUID id, String configured, String supplied) {
        if (supplied == null || !ActorTokens.strongKey(configured) || !MessageDigest.isEqual(
                configured.getBytes(StandardCharsets.US_ASCII), supplied.getBytes(StandardCharsets.US_ASCII))
                || !jdbc.sql("""
                    SELECT EXISTS (SELECT FROM tomato.actors
                    WHERE id = ? AND role = 'ADMIN' AND enabled AND NOT evaluation)
                    """).param(id).query(Boolean.class).single()) {
            throw new SecurityException("Operator authorization failed");
        }
        return tokens.issue(new AuthenticatedActor(id, AuthenticatedActor.Role.ADMIN));
    }
}
