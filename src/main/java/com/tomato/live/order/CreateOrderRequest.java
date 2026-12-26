package com.tomato.live.order;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** All accepted coordinate spellings resolve to the same validated point. */
public record CreateOrderRequest(
        @JsonProperty("restaurant_id") @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID restaurantId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) BigDecimal total,
        PointInput pickup,
        PointInput dropoff,
        PointInput delivery,
        PointInput destination,
        @JsonProperty("pickup_lat") BigDecimal pickupLat,
        @JsonProperty("pickup_lng") BigDecimal pickupLng,
        @JsonProperty("dropoff_lat") BigDecimal dropoffLat,
        @JsonProperty("dropoff_lng") BigDecimal dropoffLng,
        @JsonProperty("delivery_lat") BigDecimal deliveryLat,
        @JsonProperty("delivery_lng") BigDecimal deliveryLng,
        @JsonProperty("destination_lat") BigDecimal destinationLat,
        @JsonProperty("destination_lng") BigDecimal destinationLng,
        @JsonProperty("pickup_latitude") BigDecimal pickupLatitude,
        @JsonProperty("pickup_longitude") BigDecimal pickupLongitude,
        @JsonProperty("dropoff_latitude") BigDecimal dropoffLatitude,
        @JsonProperty("dropoff_longitude") BigDecimal dropoffLongitude,
        @JsonProperty("delivery_latitude") BigDecimal deliveryLatitude,
        @JsonProperty("delivery_longitude") BigDecimal deliveryLongitude,
        @JsonProperty("destination_latitude") BigDecimal destinationLatitude,
        @JsonProperty("destination_longitude") BigDecimal destinationLongitude) {

    public record PointInput(BigDecimal lat, BigDecimal lng, BigDecimal latitude, BigDecimal longitude) {
        Point normalized() {
            return requiredPoint(mergeCoordinate(lat, latitude), mergeCoordinate(lng, longitude));
        }
    }

    record Point(BigDecimal lat, BigDecimal lng) {
        String canonical() {
            return lat.toString() + "," + lng.toString();
        }
    }

    record Canonical(UUID restaurantId, BigDecimal total, Point pickup, Point destination) {
        byte[] fingerprint() {
            // Omitted pickup is a stable instruction, independent of the restaurant's current location.
            String input = "order-v1|" + restaurantId + "|" + total.toPlainString() + "|"
                    + (pickup == null ? "restaurant" : pickup.canonical()) + "|" + destination.canonical();
            try {
                return MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    Canonical normalized() {
        if (restaurantId == null || total == null || total.signum() <= 0
                || total.compareTo(new BigDecimal("1000000000000000000")) >= 0
                || total.stripTrailingZeros().scale() > 6) {
            throw invalid();
        }
        Point origin = merge(point(pickup), flat(pickupLat, pickupLng, pickupLatitude, pickupLongitude));
        Point target = merge(point(dropoff), point(delivery), point(destination),
                flat(dropoffLat, dropoffLng, dropoffLatitude, dropoffLongitude),
                flat(deliveryLat, deliveryLng, deliveryLatitude, deliveryLongitude),
                flat(destinationLat, destinationLng, destinationLatitude, destinationLongitude));
        if (target == null) {
            throw invalid();
        }
        return new Canonical(restaurantId, total.stripTrailingZeros(), origin, target);
    }

    private static Point point(PointInput input) {
        return input == null ? null : input.normalized();
    }

    private static Point flat(BigDecimal lat, BigDecimal lng, BigDecimal latitude, BigDecimal longitude) {
        BigDecimal y = mergeCoordinate(lat, latitude);
        BigDecimal x = mergeCoordinate(lng, longitude);
        return y == null && x == null ? null : requiredPoint(y, x);
    }

    private static BigDecimal mergeCoordinate(BigDecimal first, BigDecimal second) {
        if (first != null && second != null && first.compareTo(second) != 0) {
            throw invalid();
        }
        return first == null ? second : first;
    }

    private static Point requiredPoint(BigDecimal lat, BigDecimal lng) {
        if (lat == null || lng == null || lat.abs().compareTo(BigDecimal.valueOf(90)) > 0
                || lng.abs().compareTo(BigDecimal.valueOf(180)) > 0) {
            throw invalid();
        }
        return new Point(lat.stripTrailingZeros(), lng.stripTrailingZeros());
    }

    private static Point merge(Point... points) {
        Point result = null;
        for (Point candidate : points) {
            if (candidate != null) {
                if (result != null && !result.equals(candidate)) {
                    throw invalid();
                }
                result = candidate;
            }
        }
        return result;
    }

    static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }
}
