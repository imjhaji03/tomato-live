package com.tomato.live.support;

import java.util.Arrays;

enum SupportTool {
    ORDER_STATUS("get_order_status", "Get the current order status and estimated remaining travel time."),
    DELAY_REASON("get_delay_reason", "Get the observed waiting condition and whether the order is past its promised time.");

    final String name;
    final String description;

    SupportTool(String name, String description) {
        this.name = name;
        this.description = description;
    }

    static SupportTool fromName(String name) {
        return Arrays.stream(values()).filter(tool -> tool.name.equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown support tool"));
    }
}
