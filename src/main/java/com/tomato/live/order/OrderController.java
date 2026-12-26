package com.tomato.live.order;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import com.tomato.live.auth.AuthenticatedActor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/orders")
@SecurityRequirement(name = "actorJwt")
public class OrderController {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();

    private final Orders orders;

    public OrderController(Orders orders) {
        this.orders = orders;
    }

    @Operation(summary = "Create an order",
            description = "Customer only. Same key and normalized payload replay the original PLACED response. "
                    + "Pickup defaults to restaurant location. Dropoff, delivery and destination are equivalent.",
            requestBody = @RequestBody(required = true,
                    content = @Content(schema = @Schema(implementation = CreateOrderRequest.class))))
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public OrderResponse create(@AuthenticationPrincipal AuthenticatedActor actor,
                                @RequestHeader("Idempotency-Key") String key, HttpServletRequest request)
            throws IOException {
        if (key.isBlank() || key.getBytes(StandardCharsets.UTF_8).length > 256
                || duplicateKey(request)) {
            throw CreateOrderRequest.invalid();
        }
        CreateOrderRequest body = read(request, JSON.readerFor(CreateOrderRequest.class));
        return orders.create(actor, key, body.normalized());
    }

    private static boolean duplicateKey(HttpServletRequest request) {
        var values = request.getHeaders("Idempotency-Key");
        values.nextElement();
        return values.hasMoreElements();
    }

    @Operation(summary = "Retrieve an authorized order",
            description = "Includes rider_id and offer_id while an accepted assignment is active.")
    @GetMapping("/{id}")
    public Orders.Details get(@AuthenticationPrincipal AuthenticatedActor actor, @PathVariable UUID id) {
        return orders.get(actor, id);
    }

    public record StatusRequest(
            @Schema(implementation = OrderStatus.class, requiredMode = Schema.RequiredMode.REQUIRED) String status,
            @Schema(maxLength = 512) String reason) {}

    @Operation(summary = "Advance or cancel an order",
            description = "Role, ownership, current status, payment and assignment are checked transactionally.",
            requestBody = @RequestBody(required = true,
                    content = @Content(schema = @Schema(implementation = StatusRequest.class))))
    @PostMapping(value = "/{id}/status", consumes = MediaType.APPLICATION_JSON_VALUE)
    public OrderResponse status(@AuthenticationPrincipal AuthenticatedActor actor, @PathVariable UUID id,
                                HttpServletRequest request) throws IOException {
        StatusRequest body = read(request, JSON.readerFor(StatusRequest.class));
        if (body.status() == null || (body.reason() != null &&
                (body.reason().isBlank() || body.reason().length() > 512 || body.reason().indexOf(0) >= 0))) {
            throw CreateOrderRequest.invalid();
        }
        OrderStatus target;
        try {
            target = OrderStatus.valueOf(body.status());
        } catch (IllegalArgumentException e) {
            throw CreateOrderRequest.invalid();
        }
        return orders.change(actor, id, target, body.reason());
    }

    private static <T> T read(HttpServletRequest request, ObjectReader reader) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(4097);
        if (bytes.length > 4096) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        }
        try {
            T body = reader.readValue(bytes);
            if (body == null) {
                throw CreateOrderRequest.invalid();
            }
            return body;
        } catch (JacksonException e) {
            throw CreateOrderRequest.invalid();
        }
    }
}
