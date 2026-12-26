package com.tomato.live.payment;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public record PaymentEvent(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String id,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = "payment.succeeded") String type,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Data data) {

    public record Data(
            @JsonProperty("order_id") @Schema(requiredMode = Schema.RequiredMode.REQUIRED, format = "uuid") String orderId,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) BigDecimal amount) {}

    UUID validatedOrderId() {
        if (id == null || id.isBlank() || id.getBytes(StandardCharsets.UTF_8).length > 256
                || id.chars().anyMatch(Character::isISOControl)
                || !"payment.succeeded".equals(type) || data == null || data.orderId() == null
                || data.amount() == null || data.amount().signum() <= 0
                || data.amount().compareTo(new BigDecimal("1000000000000000000")) >= 0
                || data.amount().stripTrailingZeros().scale() > 6) {
            throw invalid();
        }
        UUID orderId;
        try {
            orderId = UUID.fromString(data.orderId());
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
        if (!orderId.toString().equalsIgnoreCase(data.orderId())) {
            throw invalid();
        }
        return orderId;
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }
}
