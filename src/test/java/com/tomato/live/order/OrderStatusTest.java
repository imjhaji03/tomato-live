package com.tomato.live.order;

import java.util.EnumSet;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static com.tomato.live.order.OrderStatus.*;
import static org.assertj.core.api.Assertions.assertThat;

class OrderStatusTest {
    @Test
    void allStatePairsFollowOnlyTheSpecifiedEdges() {
        var allowed = Map.of(
                PLACED, EnumSet.of(ACCEPTED, CANCELLED),
                ACCEPTED, EnumSet.of(READY, CANCELLED),
                READY, EnumSet.of(PICKED_UP, CANCELLED),
                PICKED_UP, EnumSet.of(DELIVERED),
                DELIVERED, EnumSet.noneOf(OrderStatus.class),
                CANCELLED, EnumSet.noneOf(OrderStatus.class));
        for (OrderStatus from : OrderStatus.values()) {
            for (OrderStatus to : OrderStatus.values()) {
                assertThat(from.allows(to)).as("%s -> %s", from, to).isEqualTo(allowed.get(from).contains(to));
            }
        }
    }
}
