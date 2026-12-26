package com.tomato.live.order;

public enum OrderStatus {
    PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED;

    boolean allows(OrderStatus target) {
        return switch (this) {
            case PLACED -> target == ACCEPTED || target == CANCELLED;
            case ACCEPTED -> target == READY || target == CANCELLED;
            case READY -> target == PICKED_UP || target == CANCELLED;
            case PICKED_UP -> target == DELIVERED;
            case DELIVERED, CANCELLED -> false;
        };
    }
}
