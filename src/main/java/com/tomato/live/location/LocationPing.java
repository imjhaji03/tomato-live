package com.tomato.live.location;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public record LocationPing(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "-90", maximum = "90") BigDecimal lat,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "-180", maximum = "180") BigDecimal lng,
        @Schema(format = "date-time", description = "Optional ISO-8601 device time with UTC offset") String timestamp) {

    OffsetDateTime validatedDeviceTime() {
        if (lat == null || lng == null || lat.abs().compareTo(BigDecimal.valueOf(90)) > 0
                || lng.abs().compareTo(BigDecimal.valueOf(180)) > 0) {
            throw invalid();
        }
        if (timestamp == null) {
            return null;
        }

        Instant instant;
        try {
            instant = Instant.parse(timestamp);
        } catch (DateTimeParseException ex) {
            throw invalid();
        }
        // Prevent a badly skewed device from poisoning its ordering watermark.
        if (instant.isBefore(Instant.EPOCH) || instant.isAfter(Instant.now().plusSeconds(60))) {
            throw invalid();
        }
        return instant.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }
}
