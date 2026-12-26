package com.tomato.live.tracking;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.order.OrderStatus;

public record TrackingSnapshot(
        @JsonProperty("order_id") UUID orderId,
        OrderStatus status,
        @JsonProperty("rider_id") UUID riderId,
        @JsonProperty("rider_location") Position riderLocation,
        @JsonProperty("eta_seconds") Long etaSeconds,
        @JsonProperty("eta_minutes") Long etaMinutes,
        @JsonProperty("eta_reason") String etaReason,
        @JsonProperty("location_freshness") String locationFreshness,
        @JsonProperty("location_received_at") String locationReceivedAt,
        @JsonProperty("updated_at") String updatedAt) {

    public record Position(double lat, double lng) {}

    public boolean terminal() {
        return status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
    }
}
