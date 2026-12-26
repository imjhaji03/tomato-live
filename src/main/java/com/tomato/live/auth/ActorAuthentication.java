package com.tomato.live.auth;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import org.springframework.stereotype.Component;

@Component
public class ActorAuthentication {
    private final JdbcClient jdbc;

    public ActorAuthentication(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public AbstractAuthenticationToken authenticate(Jwt jwt) {
        var subject = jwt.getSubject();
        if (subject == null || !subject.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
            throw new InvalidBearerTokenException("Invalid actor");
        }
        var id = UUID.fromString(subject);
        var actor = jdbc.sql("SELECT role FROM tomato.actors WHERE id = ? AND enabled")
                .param(id).query((rs, row) -> new AuthenticatedActor(id,
                        AuthenticatedActor.Role.valueOf(rs.getString("role"))))
                .optional().filter(a -> a.role().name().equals(jwt.getClaims().get("role")))
                .orElseThrow(() -> new InvalidBearerTokenException("Invalid actor"));
        var authentication = new PreAuthenticatedAuthenticationToken(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role())));
        authentication.setDetails(jwt.getExpiresAt());
        return authentication;
    }
}
