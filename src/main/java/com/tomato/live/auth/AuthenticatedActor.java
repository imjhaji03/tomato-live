package com.tomato.live.auth;

import java.util.UUID;

/** Inject with @AuthenticationPrincipal. Never bind this identity from a request body. */
public record AuthenticatedActor(UUID id, Role role) {
    public enum Role { CUSTOMER, RESTAURANT, RIDER, ADMIN }

    public boolean owns(UUID ownerId) {
        return id.equals(ownerId);
    }
}
