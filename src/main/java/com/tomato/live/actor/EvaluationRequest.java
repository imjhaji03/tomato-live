package com.tomato.live.actor;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

public record EvaluationRequest(
        @NotNull @Min(0) @Max(1000) Integer riders,
        @NotNull @Min(0) @Max(1000) Integer restaurants,
        @NotNull @Min(0) @Max(1000) Integer customers,
        @Valid @NotNull Near near,
        @JsonProperty("rider_capacity") @NotNull @Min(1) @Max(20) Integer riderCapacity) {

    public record Near(
            @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}
}
