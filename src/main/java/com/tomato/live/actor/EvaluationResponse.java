package com.tomato.live.actor;

import java.util.List;
import java.util.UUID;

public record EvaluationResponse(List<Rider> riders, List<Actor> restaurants, List<Actor> customers) {
    public record Actor(UUID id, String token) {
        @Override public String toString() { return "Actor[" + id + "]"; }
    }

    public record Rider(UUID id, String token, int capacity) {
        @Override public String toString() { return "Rider[" + id + "]"; }
    }
}
